package perf;

import static perf.PerfAgent.STAGES;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yeogido.backend.BackendApplication;
import com.yeogido.backend.domain.course.embedding.CourseSemanticSearchService;
import com.yeogido.backend.domain.course.embedding.service.CourseEmbeddingIndexService;
import com.yeogido.backend.domain.course.repository.CourseQueryRepository.CourseLocation;
import com.yeogido.backend.domain.course.repository.CourseRepository;
import com.yeogido.backend.domain.course.repository.CourseRelatedSearchSessionRepository.Session;
import com.yeogido.backend.domain.course.service.CourseSearchService;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.UnaryOperator;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ReflectionUtils;

@Configuration(proxyBeanMethods = false)
public class PerfHarness {
    private static final ThreadLocal<Timing> TIMING = new ThreadLocal<>();
    private static final ThreadLocal<UnaryOperator<Session>> REPLAY = new ThreadLocal<>();
    private static final TimingTotals SAMPLES = new TimingTotals();
    private static final int DB_HOLD = STAGES.indexOf("db_hold");
    private static final int VECTOR_PARSE = STAGES.indexOf("vector_parse");
    private static final int PARSE_WITH_DB_HOLD = STAGES.indexOf("vector_parse_with_db_hold");

    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[]{BackendApplication.class, PerfHarness.class}, args);
    }

    public static void start(int stage) {
        Timing sample = TIMING.get();
        if (sample == null) return;
        sample.start[stage] = System.nanoTime();
        if (stage == VECTOR_PARSE && !sample.borrowed.isEmpty()) {
            sample.calls[PARSE_WITH_DB_HOLD]++;
        }
    }

    public static void finish(int stage) {
        Timing sample = TIMING.get();
        if (sample == null) return;
        sample.elapsed[stage] += System.nanoTime() - sample.start[stage];
        sample.calls[stage]++;
    }

    public static void startDbHold(Object connection) {
        Timing sample = TIMING.get();
        if (sample != null) sample.borrowed.put(connection, System.nanoTime());
    }

    public static void finishDbHold(Object connection) {
        Timing sample = TIMING.get();
        if (sample == null) return;
        Long borrowedAt = sample.borrowed.remove(connection);
        if (borrowedAt == null) return;
        sample.elapsed[DB_HOLD] += System.nanoTime() - borrowedAt;
        sample.calls[DB_HOLD]++;
    }

    public static Session replay(Session session) {
        var function = REPLAY.get();
        return function == null ? session : function.apply(session);
    }

    private static final class Timing {
        private final long[] start = new long[STAGES.size()];
        private final long[] elapsed = new long[STAGES.size()];
        private final int[] calls = new int[STAGES.size()];
        private final Map<Object, Long> borrowed = new IdentityHashMap<>();

        Map<String, Object> snapshot() {
            Map<String, Object> stages = new LinkedHashMap<>();
            for (int i = 0; i < STAGES.size(); i++) {
                if (calls[i] > 0) stages.put(STAGES.get(i), List.of(calls[i], elapsed[i] / 1_000_000.0));
            }
            return stages;
        }
    }

    private static final class TimingTotals {
        private final LongAdder requests = new LongAdder();
        private final List<LongAdder> calls = STAGES.stream().map(stage -> new LongAdder()).toList();
        private final List<LongAdder> nanos = STAGES.stream().map(stage -> new LongAdder()).toList();

        void add(Timing timing) {
            for (int i = 0; i < STAGES.size(); i++) {
                if (timing.calls[i] == 0) continue;
                calls.get(i).add(timing.calls[i]);
                nanos.get(i).add(timing.elapsed[i]);
            }
            requests.increment();
        }

        Map<String, Object> drain() {
            Map<String, Object> stages = new LinkedHashMap<>();
            for (int i = 0; i < STAGES.size(); i++) {
                long count = calls.get(i).sumThenReset();
                long elapsed = nanos.get(i).sumThenReset();
                if (count > 0) stages.put(STAGES.get(i), List.of(count, elapsed / 1_000_000.0));
            }
            return Map.of("requests", requests.sumThenReset(), "stages", stages);
        }
    }

    @Bean
    FilterRegistrationBean<jakarta.servlet.Filter> perfFilter(ObjectMapper mapper, CourseSearchService interpretation,
            CourseSemanticSearchService semantic, CourseRepository courses, CourseEmbeddingIndexService index,
            PlatformTransactionManager manager, HikariDataSource dataSource) {
        var read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var filter = new FilterRegistrationBean<jakarta.servlet.Filter>();
        filter.setOrder(Integer.MIN_VALUE);
        filter.setFilter((rawRequest, rawResponse, chain) -> {
            var request = (HttpServletRequest) rawRequest;
            var response = (HttpServletResponse) rawResponse;
            if (request.getRequestURI().equals("/__perf/stages")) {
                json(mapper, response, SAMPLES.drain());
                return;
            }
            if (request.getRequestURI().equals("/__perf/resources")) {
                json(mapper, response, resources(dataSource));
                return;
            }
            if (request.getRequestURI().equals("/__perf/index")) {
                var timing = new Timing();
                TIMING.set(timing);
                try {
                    int saved = indexPass(index, new JdbcTemplate(dataSource));
                    json(mapper, response, Map.of("saved", saved, "stages", timing.snapshot()));
                } finally {
                    TIMING.remove();
                }
                return;
            }
            if (!request.getRequestURI().equals("/api/v1/courses")) {
                chain.doFilter(request, response);
                return;
            }

            boolean measure = "true".equals(request.getHeader("X-Perf-Measure"));
            if (measure) TIMING.set(new Timing());
            if ("true".equals(request.getHeader("X-Perf-Recompute"))) {
                REPLAY.set(session -> {
                    var original = session.original();
                    // 익명 최신순 검색 조건에 따른 위치와 인기도 점수 생략
                    var parsed = interpretation.interpret(original);
                    var candidates = semantic.search(parsed);
                    var membership = read.execute(status -> courses.findSearchMembership(original, parsed.request(),
                            parsed.terms(), parsed.totalDays(), candidates.courseIds(), new CourseLocation(null, null), Map.of()));
                    return new Session(session.userId(), original, parsed, membership);
                });
            }
            try {
                chain.doFilter(request, response);
            } finally {
                if (measure) SAMPLES.add(TIMING.get());
                TIMING.remove();
                REPLAY.remove();
            }
        });
        return filter;
    }

    private static int indexPass(CourseEmbeddingIndexService index, JdbcTemplate jdbc) {
        Object target = index;
        for (Object next; (next = AopProxyUtils.getSingletonTarget(target)) != null;) target = next;
        var cursor = ReflectionUtils.findField(CourseEmbeddingIndexService.class, "lastScannedId");
        ReflectionUtils.makeAccessible(cursor);
        long maxId = jdbc.queryForObject("select max(id) from course where deleted_at is null", Long.class);
        ReflectionUtils.setField(cursor, target, 0L);
        int saved = 0;
        while ((long) ReflectionUtils.getField(cursor, target) < maxId) {
            long before = (long) ReflectionUtils.getField(cursor, target);
            saved += index.reindexNextBatch();
            if ((long) ReflectionUtils.getField(cursor, target) <= before) {
                throw new IllegalStateException("Index cursor did not advance");
            }
        }
        return saved;
    }

    private static Map<String, Object> resources(HikariDataSource dataSource) {
        var os = ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        var threads = ManagementFactory.getThreadMXBean();
        var hikari = dataSource.getHikariPoolMXBean();
        Map<String, Long> states = new LinkedHashMap<>();
        Map<String, Long> httpStates = new LinkedHashMap<>();
        for (var thread : threads.getThreadInfo(threads.getAllThreadIds())) {
            if (thread == null) continue;
            String state = thread.getThreadState().name();
            states.merge(state, 1L, Long::sum);
            if (thread.getThreadName().startsWith("http-nio")) httpStates.merge(state, 1L, Long::sum);
        }
        return Map.of("cpuNanos", os.getProcessCpuTime(), "heapUsed", heap.getUsed(), "heapCommitted", heap.getCommitted(),
                "gcCount", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(gc -> gc.getCollectionCount()).sum(),
                "gcMs", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(gc -> gc.getCollectionTime()).sum(),
                "threads", states, "httpThreads", httpStates, "hikari", Map.of("active", hikari.getActiveConnections(),
                        "idle", hikari.getIdleConnections(), "waiting", hikari.getThreadsAwaitingConnection(),
                        "total", hikari.getTotalConnections()));
    }

    private static void json(ObjectMapper mapper, HttpServletResponse response, Object value) throws IOException {
        response.setContentType("application/json");
        mapper.writeValue(response.getOutputStream(), value);
    }
}
