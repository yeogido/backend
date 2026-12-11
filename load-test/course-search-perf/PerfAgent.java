package perf;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.ClassWriter;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;

public final class PerfAgent {
    private PerfAgent() {
    }

    private static final String COURSE = "com/yeogido/backend/domain/course/";
    private static final String SESSION = COURSE + "repository/CourseRelatedSearchSessionRepository$Session";
    private static final String HARNESS = "perf/PerfHarness";
    private static final String HIKARI_POOL = "com/zaxxer/hikari/pool/HikariPool";
    private static final String HIKARI_CONNECTION = "com/zaxxer/hikari/pool/ProxyConnection";
    private static final String EMBEDDING_REPOSITORY = COURSE + "embedding/repository/CourseEmbeddingRepository";
    private static final Map<String, Map<String, String>> METHODS = Map.ofEntries(
            Map.entry(COURSE + "service/CourseSearchServiceImpl", Map.of("interpret", "interpretation")),
            Map.entry("com/yeogido/backend/domain/placeenrichment/client/GeminiSearchClient",
                    Map.of("searchContent", "generate_client")),
            Map.entry(COURSE + "client/CourseEmbeddingClient", Map.of("post", "embedding_http", "embedQuery", "embed_query",
                    "embedDocuments", "embed_documents")),
            Map.entry(COURSE + "embedding/CourseSemanticSearchService", Map.of("cosine", "cosine", "search", "semantic")),
            Map.entry(COURSE + "embedding/repository/CourseEmbeddingVectorRepository",
                    Map.of("queryVersions", "vector_metadata_query", "queryPayloads", "vector_payload_query")),
            Map.entry(COURSE + "embedding/service/CourseEmbeddingIndexService", Map.of("findIndexedVectors", "vector_read",
                    "parseVector", "vector_parse", "reindexNextBatch", "index_batch")),
            Map.entry(COURSE + "repository/CourseRelatedSearchSessionRepository", Map.of("find", "redis_membership_read",
                    "save", "redis_membership_write")),
            Map.entry(COURSE + "repository/CourseSemanticSearchSessionRepository", Map.of("save", "redis_candidates_write")),
            Map.entry(COURSE + "repository/CourseQueryRepositoryImpl", Map.of("findSearchMembership", "membership_query",
                    "findPinnedSearchRows", "page_rows", "findCoursesByCursor", "keyword_query")),
            Map.entry(HIKARI_POOL, Map.of("getConnection", "db_checkout")),
            Map.entry(HIKARI_CONNECTION, Map.of("close", "db_hold"))
    );
    static final List<String> STAGES = Stream.concat(Stream.of("vector_query", "vector_parse_with_db_hold"), METHODS.values().stream()
            .flatMap(methods -> methods.values().stream())).sorted().toList();

    public static void premain(String args, Instrumentation instrumentation) {
        // 변환기 등록 전 JVM의 premain 클래스 로딩을 고려해 시그니처에서 애플리케이션 타입 제외
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> original,
                    ProtectionDomain domain, byte[] bytes) {
                if (name == null) return null;
                Map<String, String> stages = METHODS.get(name);
                if (stages == null) return null;
                ClassReader reader = new ClassReader(bytes);
                ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
                reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public MethodVisitor visitMethod(int access, String method, String descriptor, String signature,
                            String[] exceptions) {
                        MethodVisitor visitor = super.visitMethod(access, method, descriptor, signature, exceptions);
                        String stage = stages.get(method);
                        if (stage == null && !name.startsWith(COURSE + "embedding/")) return visitor;
                        // 실제 쿼리를 실행하는 QueryDSL 내부 오버로드만 계측
                        if ("keyword_query".equals(stage) && !descriptor.contains("Ljava/lang/Integer;)")) return visitor;
                        // 인자 없는 Hikari 메서드가 위임하는 타임아웃 오버로드만 계측
                        if ("db_checkout".equals(stage) && !descriptor.startsWith("(J)")) return visitor;
                        int index = stage == null ? -1 : STAGES.indexOf(stage);
                        return new MethodVisitor(Opcodes.ASM9, visitor) {
                            @Override
                            public void visitCode() {
                                super.visitCode();
                                if (index >= 0 && !"db_hold".equals(stage)) timer(this.mv, "start", index);
                            }

                            @Override
                            public void visitMethodInsn(int opcode, String owner, String name, String desc,
                                    boolean isInterface) {
                                boolean baselineQuery = EMBEDDING_REPOSITORY.equals(owner) && "findActiveVectors".equals(name);
                                if (baselineQuery) timer(this.mv, "start", STAGES.indexOf("vector_query"));
                                super.visitMethodInsn(opcode, owner, name, desc, isInterface);
                                if (baselineQuery) timer(this.mv, "finish", STAGES.indexOf("vector_query"));
                            }

                            @Override
                            public void visitInsn(int opcode) {
                                if (index >= 0 && opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                                    if ("db_hold".equals(stage)) {
                                        super.visitVarInsn(Opcodes.ALOAD, 0);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC, HARNESS,
                                                "finishDbHold", "(Ljava/lang/Object;)V", false);
                                    } else {
                                        timer(this.mv, "finish", index);
                                    }
                                    if (opcode == Opcodes.ARETURN && "db_checkout".equals(stage)) {
                                        super.visitInsn(Opcodes.DUP);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC, HARNESS,
                                                "startDbHold", "(Ljava/lang/Object;)V", false);
                                    }
                                    if (opcode == Opcodes.ARETURN && stage.equals("redis_membership_read")) {
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC, HARNESS, "replay",
                                                "(L" + SESSION + ";)L" + SESSION + ";", false);
                                    }
                                }
                                super.visitInsn(opcode);
                            }

                        };
                    }
                }, 0);
                return writer.toByteArray();
            }
        });
    }

    private static void timer(MethodVisitor visitor, String method, int stage) {
        visitor.visitLdcInsn(stage);
        visitor.visitMethodInsn(Opcodes.INVOKESTATIC, HARNESS, method, "(I)V", false);
    }

}
