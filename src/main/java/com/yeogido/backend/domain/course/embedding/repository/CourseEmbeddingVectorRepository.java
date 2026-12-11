package com.yeogido.backend.domain.course.embedding.repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class CourseEmbeddingVectorRepository {

    private static final int PAYLOAD_BATCH_SIZE = 500;
    private static final String ACTIVE_VECTORS = """
            from course_embedding e
            join course c on c.id = e.course_id
            where c.deleted_at is null and e.model = :model and e.dimensions = :dimensions
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate read;
    private final TransactionTemplate refresh;

    public CourseEmbeddingVectorRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
        // 요청 범위의 JPA 세션과 벡터 조회 커넥션의 수명 분리를 위한 독립 JDBC 트랜잭션 사용
        var manager = new JdbcTransactionManager(Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource()));
        this.read = new TransactionTemplate(manager);
        this.read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.read.setReadOnly(true);
        this.refresh = new TransactionTemplate(manager, read);
        this.refresh.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public List<VectorVersion> findActiveVectorVersions(String model, int dimensions) {
        return read.execute(status -> queryVersions(model, dimensions));
    }

    public VectorChanges loadVectorChanges(String model, int dimensions, Predicate<VectorVersion> cached) {
        return refresh.execute(status -> {
            List<VectorVersion> versions = queryVersions(model, dimensions);
            List<Long> missingIds = versions.stream().filter(cached.negate()).map(VectorVersion::courseId).toList();
            Map<Long, String> payloads = new HashMap<>();
            for (int offset = 0; offset < missingIds.size(); offset += PAYLOAD_BATCH_SIZE) {
                List<Long> batch = missingIds.subList(offset, Math.min(offset + PAYLOAD_BATCH_SIZE, missingIds.size()));
                queryPayloads(model, dimensions, batch, payloads);
            }
            return new VectorChanges(versions, payloads);
        });
    }

    private List<VectorVersion> queryVersions(String model, int dimensions) {
        return jdbc.query("select e.course_id, e.vector_digest\n" + ACTIVE_VECTORS + "order by e.course_id",
                Map.of("model", model, "dimensions", dimensions),
                (row, index) -> new VectorVersion(row.getLong(1), row.getString(2)));
    }

    private void queryPayloads(String model, int dimensions, List<Long> ids, Map<Long, String> payloads) {
        jdbc.query("select e.course_id, e.vector_json\n" + ACTIVE_VECTORS + "and e.course_id in (:ids)",
                Map.of("model", model, "dimensions", dimensions, "ids", ids), row -> {
                    payloads.put(row.getLong(1), row.getString(2));
                });
    }

    public record VectorVersion(Long courseId, String digest) { }

    public record VectorChanges(List<VectorVersion> versions, Map<Long, String> payloads) { }
}
