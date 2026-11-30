package com.yeogido.backend.domain.terms;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.yeogido.backend.domain.terms.dto.TermsReqDTO;
import com.yeogido.backend.domain.terms.entity.TermsDocument;
import com.yeogido.backend.domain.terms.enums.TermsType;
import com.yeogido.backend.domain.terms.repository.TermsDocumentRepository;
import com.yeogido.backend.domain.terms.repository.UserTermsAgreementRepository;
import com.yeogido.backend.domain.terms.service.TermsServiceImpl;
import com.yeogido.backend.domain.user.repository.UserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentMatchers;

@Tag("mysql-migration")
class InitialTermsMigrationTest {
    private Connection server;
    private Connection database;
    private String schema;
    private String url;
    private String username;
    private String password;

    @BeforeEach
    void setUp() throws Exception {
        String serverUrl = System.getenv("MYSQL_MIGRATION_TEST_URL");
        assertThat(serverUrl).as("Use a disposable local MySQL server").isNotBlank();
        username = System.getenv().getOrDefault("MYSQL_MIGRATION_TEST_USER", "root");
        password = System.getenv().getOrDefault("MYSQL_MIGRATION_TEST_PASSWORD", "");
        schema = "initial_terms_test_" + UUID.randomUUID().toString().replace("-", "");
        server = DriverManager.getConnection(serverUrl, username, password);
        execute(server, "CREATE DATABASE " + schema + " CHARACTER SET utf8mb4");
        int query = serverUrl.indexOf('?');
        String base = query < 0 ? serverUrl : serverUrl.substring(0, query);
        String options = query < 0 ? "" : serverUrl.substring(query);
        String host = base.substring("jdbc:mysql://".length()).split("/", 2)[0];
        url = "jdbc:mysql://" + host + "/" + schema + options;
        flyway("54").migrate();
        database = DriverManager.getConnection(url, username, password);
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (database != null) database.close();
        if (server != null) {
            try (Connection connection = server) {
                execute(connection, "DROP DATABASE IF EXISTS " + schema);
            }
        }
    }

    @Test
    void storesApprovedTextsExactlyAndMakesBothDocumentsAvailableWithoutCreatingConsent() throws Exception {
        assertThat(flyway("55").migrate().migrationsExecuted).isEqualTo(1);
        TermsDocument service = document("SERVICE");
        TermsDocument privacy = document("PRIVACY");
        assertThat(service.getTitle()).isEqualTo("여기도 서비스 이용약관");
        assertThat(privacy.getTitle()).isEqualTo("개인정보 수집·이용 동의");
        assertThat(service.getEffectiveAt()).isEqualTo(LocalDateTime.of(2026, 11, 14, 0, 0));
        assertThat(privacy.getEffectiveAt()).isEqualTo(LocalDateTime.of(2026, 11, 30, 0, 0));
        // SHA-256 of the approved UTF-8 attachments, including their original line breaks.
        assertThat(sha256(service.getContent())).isEqualTo("b74f2faa1ce8311dc058a597ef7572af43636cbf710aa904fc943d7e7d1021a7");
        assertThat(sha256(privacy.getContent())).isEqualTo("faac9235316d14648729e288002fd916a6b5afbc94f2c39409bacb5dfe6fc452");
        assertThat(count("terms_document")).isEqualTo(2);
        assertThat(count("user_terms_agreement")).isZero();

        var documents = mock(TermsDocumentRepository.class);
        var agreements = mock(UserTermsAgreementRepository.class);
        for (var doc : List.of(service, privacy)) {
            when(documents.findFirstByTypeAndEffectiveAtLessThanEqualOrderByEffectiveAtDesc(
                    eq(doc.getType()), ArgumentMatchers.any(LocalDateTime.class))).thenReturn(Optional.of(doc));
        }
        var terms = new TermsServiceImpl(documents, agreements, mock(UserRepository.class));
        assertThat(terms.currentDocuments()).hasSize(2).allSatisfy(doc -> {
            assertThat(doc.version()).isEqualTo("1.0");
            assertThat(doc.content()).contains("\n");
        });
        assertThat(terms.validate(List.of(new TermsReqDTO.Agreement(TermsType.SERVICE, "1.0", true),
                new TermsReqDTO.Agreement(TermsType.PRIVACY, "1.0", true)))).hasSize(2);
        assertThat(terms.isAgreementRequired(1L)).isTrue();
        assertThat(flyway("55").migrate().migrationsExecuted).isZero();
        assertThat(count("terms_document")).isEqualTo(2);
    }

    @Test
    void conflictingPublishedVersionIsNotOverwrittenAndInsertIsAtomic() throws Exception {
        execute(database, "INSERT INTO terms_document(type, version, title, content, effective_at) "
                + "VALUES ('PRIVACY', '1.0', 'Existing', 'Keep this published text', '2026-11-29 00:00:00')");

        assertThatThrownBy(() -> flyway("55").migrate()).isInstanceOf(RuntimeException.class);

        assertThat(count("terms_document")).isEqualTo(1);
        assertThat(document("PRIVACY").getContent()).isEqualTo("Keep this published text");
        assertThat(count("user_terms_agreement")).isZero();
    }

    private TermsDocument document(String type) throws Exception {
        try (var statement = database.prepareStatement("SELECT * FROM terms_document WHERE type = ?")) {
            statement.setString(1, type);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return TermsDocument.builder().id(result.getLong("id")).type(TermsType.valueOf(type))
                        .version(result.getString("version")).title(result.getString("title"))
                        .content(result.getString("content"))
                        .effectiveAt(result.getObject("effective_at", LocalDateTime.class)).build();
            }
        }
    }

    private long count(String table) throws Exception {
        try (var statement = database.createStatement(); var result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            result.next();
            return result.getLong(1);
        }
    }

    private Flyway flyway(String version) {
        return Flyway.configure().dataSource(url, username, password).target(version).load();
    }

    private static void execute(Connection connection, String sql) throws Exception {
        try (var statement = connection.createStatement()) { statement.execute(sql); }
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
