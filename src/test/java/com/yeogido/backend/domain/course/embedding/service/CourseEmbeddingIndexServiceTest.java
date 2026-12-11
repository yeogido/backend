package com.yeogido.backend.domain.course.embedding.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogido.backend.domain.course.client.CourseEmbeddingClient;
import com.yeogido.backend.domain.course.embedding.entity.CourseEmbedding;
import com.yeogido.backend.domain.course.embedding.repository.CourseEmbeddingDocumentRepository;
import com.yeogido.backend.domain.course.embedding.repository.CourseEmbeddingDocumentRepository.CourseDocument;
import com.yeogido.backend.domain.course.embedding.repository.CourseEmbeddingRepository;
import com.yeogido.backend.domain.course.embedding.repository.CourseEmbeddingVectorRepository;
import com.yeogido.backend.domain.course.embedding.repository.CourseEmbeddingVectorRepository.VectorChanges;
import com.yeogido.backend.domain.course.embedding.repository.CourseEmbeddingVectorRepository.VectorVersion;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CourseEmbeddingIndexServiceTest {

    private final CourseEmbeddingDocumentRepository documents = mock(CourseEmbeddingDocumentRepository.class);
    private final CourseEmbeddingRepository embeddings = mock(CourseEmbeddingRepository.class);
    private final CourseEmbeddingVectorRepository vectorRepository = mock(CourseEmbeddingVectorRepository.class);
    private final CourseEmbeddingClient client = mock(CourseEmbeddingClient.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private CourseEmbeddingIndexService service;

    @BeforeEach
    void setUp() {
        when(client.isEnabled()).thenReturn(true);
        when(client.getModel()).thenReturn("model");
        when(client.getDimensions()).thenReturn(2);
        when(embeddings.findAllById(anyList())).thenReturn(List.of());
        service = indexService(20);
    }

    @Test
    void embedsOnlyNewOrChangedSourcesAndDoesNotHoldTransactionDuringProviderCall() {
        var first = document(1, "unchanged");
        var second = document(2, "changed");
        var third = document(3, "new");
        when(documents.findCourseIdsAfter(0, 100)).thenReturn(List.of(1L, 2L, 3L));
        when(documents.findDocuments(List.of(1L, 2L, 3L))).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
            return Map.of(1L, first, 2L, second, 3L, third);
        });
        when(documents.findDocuments(List.of(2L, 3L))).thenReturn(Map.of(2L, second, 3L, third));
        when(embeddings.findAllById(List.of(1L, 2L, 3L))).thenReturn(List.of(
                row(1, "unchanged", "[0.6,0.8]"), row(2, "old", "[0.6,0.8]")));
        when(client.embedDocuments(List.of("text-changed", "text-new"))).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return List.of(List.of(0.6, 0.8), List.of(1.0, 0.0));
        });
        when(embeddings.save(any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isFalse();
            return invocation.getArgument(0);
        });

        assertThat(service.reindexNextBatch()).isEqualTo(2);
        var saved = ArgumentCaptor.forClass(CourseEmbedding.class);
        verify(embeddings, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(CourseEmbedding::getCourseId).containsExactly(2L, 3L);
        assertThat(saved.getValue().getSourceHash()).isEqualTo("new");
    }

    @Test
    void ignoresResponsesSupersededByEditOrDeleteWhileEmbedding() {
        when(documents.findCourseIdsAfter(0, 100)).thenReturn(List.of(1L, 2L));
        when(documents.findDocuments(List.of(1L, 2L))).thenReturn(
                Map.of(1L, document(1, "old"), 2L, document(2, "deleted")),
                Map.of(1L, document(1, "edited")));
        when(client.embedDocuments(anyList())).thenReturn(List.of(List.of(1.0, 0.0), List.of(0.0, 1.0)));

        assertThat(service.reindexNextBatch()).isZero();
        verify(embeddings, org.mockito.Mockito.never()).save(any());
    }

    @Test
    void providerFailureDoesNotStarveHigherCourseIdsAndScanWraps() {
        service = indexService(1);
        when(documents.findCourseIdsAfter(0, 100)).thenReturn(List.of(1L, 2L));
        when(documents.findCourseIdsAfter(1, 100)).thenReturn(List.of(2L));
        when(documents.findCourseIdsAfter(2, 100)).thenReturn(List.of());
        when(documents.findDocuments(List.of(1L, 2L))).thenReturn(Map.of(1L, document(1, "one"), 2L, document(2, "two")));
        when(documents.findDocuments(List.of(2L))).thenReturn(Map.of(2L, document(2, "two")));
        when(client.embedDocuments(List.of("text-one"))).thenThrow(new IllegalStateException("unavailable"));
        when(client.embedDocuments(List.of("text-two"))).thenReturn(List.of(List.of(1.0, 0.0)));

        assertThatThrownBy(service::reindexNextBatch).isInstanceOf(IllegalStateException.class);
        assertThat(service.reindexNextBatch()).isEqualTo(1);
        assertThatThrownBy(service::reindexNextBatch).isInstanceOf(IllegalStateException.class);
        verify(documents, org.mockito.Mockito.times(2)).findCourseIdsAfter(0, 100);
    }

    @Test
    void corruptVectorIsReindexedEvenWhenSourceHashMatches() {
        when(documents.findCourseIdsAfter(0, 100)).thenReturn(List.of(1L));
        when(documents.findDocuments(List.of(1L))).thenReturn(Map.of(1L, document(1, "same")));
        when(embeddings.findAllById(List.of(1L))).thenReturn(List.of(row(1, "same", "[\"bad\",0]")));
        when(client.embedDocuments(anyList())).thenReturn(List.of(List.of(1.0, 0.0)));

        assertThat(service.reindexNextBatch()).isEqualTo(1);
        verify(client).embedDocuments(List.of("text-same"));
    }

    @Test
    void readsOnlyCurrentModelDimensionsAndSkipsMalformedVectors() {
        var versions = List.of(
                new VectorVersion(1L, "one"), new VectorVersion(2L, "two"), new VectorVersion(3L, "three"),
                new VectorVersion(4L, "four"), new VectorVersion(5L, "five"));
        mockVectorChanges(versions, Map.of(1L, "[0.6,0.8]", 2L, "[]", 3L, "[0,0]", 4L, "[1e999,0]", 5L, "[true,0]"));

        var result = service.findIndexedVectors();
        assertThat(result).extracting(CourseEmbeddingIndexService.IndexedVector::courseId).containsExactly(1L);
        assertThat(result.getFirst().vector()).containsExactly(0.6, 0.8);
        assertThatThrownBy(() -> result.getFirst().vector().add(2.0)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void readsOnlyVersionsOnCacheHitAndDecodesOutsideTransaction() throws Exception {
        var factory = spy(new JsonFactory());
        service = new CourseEmbeddingIndexService(documents, embeddings, vectorRepository, client, new ObjectMapper(factory),
                new TestTransactionManager(), 20, 100);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return invocation.callRealMethod();
        }).when(factory).createParser("[0.6,0.8]");
        var versions = List.of(new VectorVersion(1L, "one"));
        when(vectorRepository.findActiveVectorVersions("model", 2)).thenReturn(versions);
        when(vectorRepository.loadVectorChanges(eq("model"), eq(2), any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new VectorChanges(versions, Map.of(1L, "[0.6,0.8]"));
        });

        var cold = service.findIndexedVectors();
        assertThat(cold).containsExactly(new CourseEmbeddingIndexService.IndexedVector(1L, List.of(0.6, 0.8)));
        verify(factory).createParser("[0.6,0.8]");
        clearInvocations(vectorRepository, factory);

        assertThat(service.findIndexedVectors()).isEqualTo(cold);
        verify(vectorRepository).findActiveVectorVersions("model", 2);
        verifyNoMoreInteractions(vectorRepository);
        verifyNoInteractions(embeddings, factory);
    }

    @Test
    void reloadsChangedPayloadAndEvictsMissingCourse() {
        var unchanged = new VectorVersion(1L, "one");
        var oldVersion = new VectorVersion(2L, "two");
        var removed = new VectorVersion(3L, "three");
        mockVectorChanges(List.of(unchanged, oldVersion, removed), Map.of(1L, "[0.6,0.8]", 2L, "[0,1]", 3L, "[1,0]"));

        assertThat(service.findIndexedVectors()).extracting(CourseEmbeddingIndexService.IndexedVector::courseId)
                .containsExactly(1L, 2L, 3L);

        var changed = new VectorVersion(2L, "updated");
        var current = List.of(unchanged, changed);
        when(vectorRepository.findActiveVectorVersions("model", 2)).thenReturn(current);
        when(vectorRepository.loadVectorChanges(eq("model"), eq(2), any())).thenAnswer(invocation -> {
            Predicate<VectorVersion> cached = invocation.getArgument(2);
            assertThat(cached.test(unchanged)).isTrue();
            assertThat(cached.test(changed)).isFalse();
            return new VectorChanges(current, Map.of(2L, "[0.8,0.6]"));
        });
        clearInvocations(vectorRepository);

        assertThat(service.findIndexedVectors()).containsExactly(
                new CourseEmbeddingIndexService.IndexedVector(1L, List.of(0.6, 0.8)),
                new CourseEmbeddingIndexService.IndexedVector(2L, List.of(0.8, 0.6)));
        verify(vectorRepository).loadVectorChanges(eq("model"), eq(2), any());
    }

    @Test
    void remembersInvalidPayloadUntilItsDigestChanges() {
        mockVectorChanges(List.of(new VectorVersion(1L, "invalid")), Map.of(1L, "[true,0]"));

        assertThat(service.findIndexedVectors()).isEmpty();
        clearInvocations(vectorRepository);
        assertThat(service.findIndexedVectors()).isEmpty();
        verify(vectorRepository).findActiveVectorVersions("model", 2);
        verifyNoMoreInteractions(vectorRepository);

        mockVectorChanges(List.of(new VectorVersion(1L, "fixed")), Map.of(1L, "[1,0]"));

        assertThat(service.findIndexedVectors()).containsExactly(
                new CourseEmbeddingIndexService.IndexedVector(1L, List.of(1.0, 0.0)));
    }

    @Test
    void rereadsPayloadWhenDigestIsUnavailable() {
        var unversioned = new VectorVersion(1L, null);
        mockVectorChanges(List.of(unversioned), Map.of(1L, "[1,0]"));

        assertThat(service.findIndexedVectors()).containsExactly(
                new CourseEmbeddingIndexService.IndexedVector(1L, List.of(1.0, 0.0)));
        when(vectorRepository.loadVectorChanges(eq("model"), eq(2), any())).thenAnswer(invocation -> {
            Predicate<VectorVersion> cached = invocation.getArgument(2);
            assertThat(cached.test(unversioned)).isFalse();
            return new VectorChanges(List.of(unversioned), Map.of(1L, "[0,1]"));
        });
        assertThat(service.findIndexedVectors()).containsExactly(
                new CourseEmbeddingIndexService.IndexedVector(1L, List.of(0.0, 1.0)));
    }

    @Test
    void itemFailureKeepsCourseIdentityAndOriginalExceptionWithoutLeakingContent() {
        when(documents.findCourseIdsAfter(0, 100)).thenReturn(List.of(1L));
        when(documents.findDocuments(List.of(1L))).thenReturn(Map.of(1L, document(1, "fake-private-source")));
        when(client.embedDocuments(anyList())).thenReturn(List.of(List.of(1.0, 0.0)));
        var failure = new IllegalStateException("fake-private-database-credentials");
        when(embeddings.save(any())).thenThrow(failure);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(CourseEmbeddingIndexService.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        logs.start();
        logger.addAppender(logs);
        try (var execution = com.yeogido.backend.global.logging.ScheduledExecution.start("embeddingTest")) {
            String id = org.slf4j.MDC.get("executionId");
            assertThatThrownBy(service::reindexNextBatch).isSameAs(failure);
            assertThat(logs.list).singleElement().satisfies(event -> {
                assertThat(event.getMDCPropertyMap()).containsEntry("executionId", id);
                assertThat(event.getKeyValuePairs()).anySatisfy(pair -> {
                    assertThat(pair.key).isEqualTo("courseId");
                    assertThat(pair.value).isEqualTo(1L);
                });
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage() + event.getKeyValuePairs()).doesNotContain("fake-private");
            });
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void disabledFeatureDoesNotReadOrCallProvider() {
        when(client.isEnabled()).thenReturn(false);
        assertThat(service.reindexNextBatch()).isZero();
        assertThat(service.findIndexedVectors()).isEmpty();
        verifyNoInteractions(documents, embeddings, vectorRepository);
    }

    private CourseEmbeddingIndexService indexService(int batch) {
        return new CourseEmbeddingIndexService(documents, embeddings, vectorRepository, client, mapper,
                new TestTransactionManager(), batch, 100);
    }

    private CourseDocument document(long id, String hash) {
        return new CourseDocument(id, "text-" + hash, hash);
    }

    private CourseEmbedding row(long id, String hash, String vector) {
        return new CourseEmbedding(id, "model", 2, hash, vector, LocalDateTime.now());
    }

    private void mockVectorChanges(List<VectorVersion> versions, Map<Long, String> payloads) {
        when(vectorRepository.findActiveVectorVersions("model", 2)).thenReturn(versions);
        when(vectorRepository.loadVectorChanges(eq("model"), eq(2), any()))
                .thenReturn(new VectorChanges(versions, payloads));
    }

    private static class TestTransactionManager extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }
}
