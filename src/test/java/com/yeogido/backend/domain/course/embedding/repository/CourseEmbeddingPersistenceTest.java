package com.yeogido.backend.domain.course.embedding.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.yeogido.backend.domain.content.entity.Content;
import com.yeogido.backend.domain.content.enums.ContentSource;
import com.yeogido.backend.domain.course.embedding.entity.CourseEmbedding;
import com.yeogido.backend.domain.course.embedding.repository.CourseEmbeddingVectorRepository.VectorVersion;
import com.yeogido.backend.domain.course.entity.Course;
import com.yeogido.backend.domain.course.entity.CourseItem;
import com.yeogido.backend.domain.course.enums.CourseItemType;
import com.yeogido.backend.domain.course.enums.CourseType;
import com.yeogido.backend.domain.place.entity.Place;
import com.yeogido.backend.domain.place.enums.PlaceSource;
import com.yeogido.backend.domain.region.entity.Region;
import com.yeogido.backend.domain.region.enums.RegionType;
import com.yeogido.backend.global.config.JpaConfig;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@DataJpaTest
@Import({JpaConfig.class, CourseEmbeddingDocumentRepository.class, CourseEmbeddingVectorRepository.class})
@ActiveProfiles("test")
class CourseEmbeddingPersistenceTest {
    @Autowired TestEntityManager entityManager;
    @Autowired CourseEmbeddingDocumentRepository documents;
    @Autowired CourseEmbeddingRepository embeddings;
    @Autowired CourseEmbeddingVectorRepository vectors;

    @Test
    void buildsFromPlaceAndContentAndDetectsSharedOverviewChanges() {
        Region region = entityManager.persist(Region.builder().name("부산").fullName("부산광역시").type(RegionType.REGION).build());
        Course course = entityManager.persist(Course.builder().region(region).title("빗소리 여행").description("둘이 즐기는 실내 코스")
                .courseType(CourseType.OFFICIAL).build());
        Place place = entityManager.persist(Place.builder().region(region).name("서점").overview("차분한 독서 공간")
                .externalPlaceId("embedding-place").source(PlaceSource.KAKAO)
                .latitude(BigDecimal.ZERO).longitude(BigDecimal.ZERO).build());
        Content content = entityManager.persist(Content.builder().place(place).source(ContentSource.ADMIN)
                .title("낭독회").description("작가와 만나는 시간").build());
        entityManager.persist(CourseItem.builder().course(course).place(place).itemType(CourseItemType.PLACE).orderNo(1).build());
        entityManager.persist(CourseItem.builder().course(course).content(content).itemType(CourseItemType.CONTENT).orderNo(2).build());
        entityManager.flush();
        var before = documents.findDocuments(List.of(course.getId())).get(course.getId());
        assertThat(before.text()).contains("빗소리 여행", "둘이 즐기는 실내 코스", "부산", "서점", "차분한 독서 공간", "낭독회", "작가와 만나는 시간");
        ReflectionTestUtils.setField(place, "overview", "비 오는 날 쉬기 좋은 공간");
        entityManager.flush();
        assertThat(documents.findDocuments(List.of(course.getId())).get(course.getId()).sourceHash()).isNotEqualTo(before.sourceHash());

        ReflectionTestUtils.setField(course, "deletedAt", LocalDateTime.now());
        entityManager.flush();
        assertThat(documents.findCourseIdsAfter(0L, 10)).isEmpty();
        assertThat(documents.findDocuments(List.of(course.getId()))).isEmpty();
    }

    @Test
    @DirtiesContext
    void selectsActiveVectorVersionsAndOnlyRequestedPayloads() {
        // MySQL 생성 컬럼에 대응하는 H2 테스트용 일반 컬럼 준비
        entityManager.getEntityManager().createNativeQuery("alter table course_embedding add vector_digest varchar(64)")
                .executeUpdate();
        Region region = entityManager.persist(Region.builder().name("부산").fullName("부산광역시").type(RegionType.REGION).build());
        Course first = entityManager.persist(Course.builder().region(region).title("첫 번째 코스")
                .courseType(CourseType.OFFICIAL).build());
        Course second = entityManager.persist(Course.builder().region(region).title("두 번째 코스")
                .courseType(CourseType.OFFICIAL).build());
        embeddings.saveAndFlush(new CourseEmbedding(first.getId(), "model", 2, "source", "[1,0]", LocalDateTime.now()));
        embeddings.saveAndFlush(new CourseEmbedding(second.getId(), "model", 2, "source", "[0,1]", LocalDateTime.now()));

        entityManager.getEntityManager().createNativeQuery("update course_embedding set vector_digest = :digest where course_id = :id")
                .setParameter("digest", "first-digest").setParameter("id", first.getId()).executeUpdate();
        TestTransaction.flagForCommit();
        TestTransaction.end();

        var firstVersion = new VectorVersion(first.getId(), "first-digest");
        var secondVersion = new VectorVersion(second.getId(), null);
        assertThat(vectors.findActiveVectorVersions("model", 2)).containsExactly(firstVersion, secondVersion);
        var changes = vectors.loadVectorChanges("model", 2, version -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
            assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            return firstVersion.equals(version);
        });
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(changes.versions()).containsExactly(firstVersion, secondVersion);
        assertThat(changes.payloads()).isEqualTo(Map.of(second.getId(), "[0,1]"));
        assertThat(vectors.findActiveVectorVersions("other-model", 2)).isEmpty();
        assertThat(vectors.findActiveVectorVersions("model", 3)).isEmpty();

        TestTransaction.start();
        entityManager.find(Course.class, first.getId()).delete();
        TestTransaction.flagForCommit();
        TestTransaction.end();

        assertThat(vectors.findActiveVectorVersions("model", 2)).containsExactly(secondVersion);
        assertThat(vectors.loadVectorChanges("model", 2, version -> false).payloads())
                .isEqualTo(Map.of(second.getId(), "[0,1]"));
    }
}
