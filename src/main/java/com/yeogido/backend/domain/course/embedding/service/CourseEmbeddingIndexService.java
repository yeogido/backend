package com.yeogido.backend.domain.course.embedding.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Slf4j
public class CourseEmbeddingIndexService {

    private final CourseEmbeddingDocumentRepository documents;
    private final CourseEmbeddingRepository embeddings;
    private final CourseEmbeddingVectorRepository vectors;
    private final CourseEmbeddingClient client;
    private final ObjectMapper mapper;
    private final TransactionTemplate readTransaction;
    private final TransactionTemplate writeTransaction;
    private final int batchSize;
    private final int scanSize;
    private final Object vectorRefresh = new Object();
    private volatile VectorSnapshot vectorSnapshot = new VectorSnapshot(List.of(), Map.of(), List.of());
    private long lastScannedId;

    public CourseEmbeddingIndexService(CourseEmbeddingDocumentRepository documents,
            CourseEmbeddingRepository embeddings, CourseEmbeddingVectorRepository vectors,
            CourseEmbeddingClient client, ObjectMapper mapper,
            PlatformTransactionManager transactionManager,
            @Value("${app.course-search.embedding.index-batch-size:20}") int batchSize,
            @Value("${app.course-search.embedding.index-scan-size:100}") int scanSize) {
        if (batchSize < 1 || batchSize > 100 || scanSize < batchSize || scanSize > 1000) {
            throw new IllegalArgumentException("Invalid course embedding indexing batch size");
        }
        this.documents = documents;
        this.embeddings = embeddings;
        this.vectors = vectors;
        this.client = client;
        this.mapper = mapper;
        this.batchSize = batchSize;
        this.scanSize = scanSize;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTransaction.setReadOnly(true);
        this.writeTransaction = new TransactionTemplate(transactionManager);
        this.writeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // 쓰기 경로 결합 없이 장소와 콘텐츠 변경을 재확인하는 순환 스캔
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public synchronized int reindexNextBatch() {
        if (!client.isEnabled()) return 0;
        List<CourseDocument> pending = readTransaction.execute(status -> nextChangedDocuments());
        if (pending.isEmpty()) return 0;

        // 외부 임베딩 호출 중 데이터베이스 트랜잭션 미유지
        List<List<Double>> vectors = client.embedDocuments(pending.stream().map(CourseDocument::text).toList());
        if (vectors.size() != pending.size()) {
            throw new IllegalStateException("Embedding provider returned an unexpected batch size");
        }
        return writeTransaction.execute(status -> {
            Map<Long, CourseDocument> current = documents.findDocuments(pending.stream().map(CourseDocument::courseId).toList());
            int saved = 0;
            for (int index = 0; index < pending.size(); index++) {
                CourseDocument original = pending.get(index);
                CourseDocument latest = current.get(original.courseId());
                // 외부 요청 중 수정 또는 삭제된 항목의 이전 결과 제외
                if (latest == null || !latest.sourceHash().equals(original.sourceHash())) continue;
                try {
                    List<Double> vector = vectors.get(index);
                    if (!validVector(vector)) throw new IllegalStateException("Invalid embedding vector");
                    embeddings.save(new CourseEmbedding(original.courseId(), client.getModel(), client.getDimensions(),
                            original.sourceHash(), serialize(vector), LocalDateTime.now()));
                } catch (RuntimeException failure) {
                    log.atWarn().addKeyValue("event", "course.embedding.item.failed")
                            .addKeyValue("courseId", original.courseId())
                            .addKeyValue("failureType", "item_processing_error")
                            .addKeyValue("exceptionType", failure.getClass().getName())
                            .log("Course embedding item processing failed.");
                    throw failure;
                }
                saved++;
            }
            return saved;
        });
    }

    public List<IndexedVector> findIndexedVectors() {
        if (!client.isEnabled()) return List.of();
        VectorSnapshot current = vectorSnapshot;
        List<VectorVersion> versions = vectors.findActiveVectorVersions(client.getModel(), client.getDimensions());
        if (current.matches(versions)) return current.vectors();

        // 커넥션 반환 후 잠금 획득으로 동시 갱신 요청 직렬화
        synchronized (vectorRefresh) {
            VectorSnapshot previous = vectorSnapshot;
            // 동일한 DB 스냅샷에서 지문 재확인 및 캐시 누락 벡터 조회
            VectorChanges changes = vectors.loadVectorChanges(client.getModel(), client.getDimensions(),
                    previous.decoded()::containsKey);
            if (previous.matches(changes.versions())) return previous.vectors();
            vectorSnapshot = decodeVectorChanges(previous, changes);
            return vectorSnapshot.vectors();
        }
    }

    private VectorSnapshot decodeVectorChanges(VectorSnapshot previous, VectorChanges changes) {
        Map<VectorVersion, Optional<IndexedVector>> decoded = new HashMap<>();
        List<IndexedVector> vectors = new ArrayList<>();
        for (VectorVersion version : changes.versions()) {
            Optional<IndexedVector> entry = previous.decoded().get(version);
            if (entry == null) {
                String json = Objects.requireNonNull(changes.payloads().get(version.courseId()), "Missing vector payload");
                List<Double> vector = parseVector(json);
                if (vector == null) {
                    log.warn("Invalid stored course embedding. courseId={}", version.courseId());
                }
                entry = vector == null ? Optional.empty() : Optional.of(new IndexedVector(version.courseId(), vector));
            }
            // 지문이 없는 벡터는 캐시 대상에서 제외
            if (version.digest() != null) decoded.put(version, entry);
            entry.ifPresent(vectors::add);
        }
        return new VectorSnapshot(List.copyOf(changes.versions()), Map.copyOf(decoded), List.copyOf(vectors));
    }

    private List<CourseDocument> nextChangedDocuments() {
        List<Long> ids = documents.findCourseIdsAfter(lastScannedId, scanSize);
        if (ids.isEmpty() && lastScannedId != 0) {
            lastScannedId = 0;
            ids = documents.findCourseIdsAfter(0, scanSize);
        }
        Map<Long, CourseDocument> source = documents.findDocuments(ids);
        Map<Long, CourseEmbedding> indexed = embeddings.findAllById(ids).stream()
                .collect(Collectors.toMap(CourseEmbedding::getCourseId, Function.identity()));
        List<CourseDocument> pending = new ArrayList<>();
        for (Long id : ids) {
            // 반복 실패 배치로 인한 후속 항목 기아 방지를 위한 호출 전 커서 갱신
            lastScannedId = id;
            CourseDocument document = source.get(id);
            if (document == null) continue;
            CourseEmbedding existing = indexed.get(id);
            if (existing == null || !existing.matches(client.getModel(), client.getDimensions(), document.sourceHash())
                    || parseVector(existing.getVectorJson()) == null) {
                pending.add(document);
                if (pending.size() == batchSize) break;
            }
        }
        return pending;
    }

    private List<Double> parseVector(String json) {
        try {
            JsonNode node = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
            if (node == null || !node.isArray() || node.size() != client.getDimensions()) return null;
            List<Double> values = new ArrayList<>();
            for (JsonNode element : node) {
                if (!element.isNumber()) return null;
                values.add(element.doubleValue());
            }
            return validVector(values) ? List.copyOf(values) : null;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            return null;
        }
    }

    private boolean validVector(List<Double> vector) {
        if (vector == null || vector.size() != client.getDimensions()) return false;
        double norm = 0;
        for (Double value : vector) {
            if (value == null || !Double.isFinite(value)) return false;
            norm = Math.hypot(norm, value);
        }
        return norm > 0 && Double.isFinite(norm);
    }

    private String serialize(List<Double> vector) {
        try {
            return mapper.writeValueAsString(vector);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize course embedding");
        }
    }

    private record VectorSnapshot(List<VectorVersion> versions, Map<VectorVersion, Optional<IndexedVector>> decoded,
                                  List<IndexedVector> vectors) {
        private boolean matches(List<VectorVersion> current) {
            return decoded.size() == current.size() && versions.equals(current);
        }
    }

    public record IndexedVector(Long courseId, List<Double> vector) {
        public IndexedVector {
            vector = List.copyOf(vector);
        }
    }
}
