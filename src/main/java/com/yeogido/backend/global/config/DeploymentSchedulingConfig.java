package com.yeogido.backend.global.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@Profile("prod")
class DeploymentSchedulingConfig {

    @Bean
    @DependsOn("lockProvider")
    ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder,
            @Value("${app.deployment.slot:}") String slot) {
        var shutdownAwareBuilder = builder.awaitTermination(true).awaitTerminationPeriod(Duration.ofSeconds(25));
        if (slot.isBlank()) {
            return shutdownAwareBuilder.build();
        }
        return shutdownAwareBuilder.configure(new SharedLockScheduler(Path.of("/run/yeogido-deploy/scheduling-shared")));
    }

    static final class SharedLockScheduler extends ThreadPoolTaskScheduler {
        private final Path sharedScheduling;

        SharedLockScheduler(Path sharedScheduling) {
            this.sharedScheduling = sharedScheduling;
        }

        // 첫 전환의 구버전 종료 전에는 작업을 건너뛰되 다음 예약 유지
        private Runnable whenSharedSchedulingEnabled(Runnable task) {
            return () -> {
                if (Files.isRegularFile(sharedScheduling)) {
                    task.run();
                }
            };
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            return super.schedule(whenSharedSchedulingEnabled(task), trigger);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            return super.schedule(whenSharedSchedulingEnabled(task), startTime);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return super.scheduleAtFixedRate(whenSharedSchedulingEnabled(task), startTime, period);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return super.scheduleAtFixedRate(whenSharedSchedulingEnabled(task), period);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return super.scheduleWithFixedDelay(whenSharedSchedulingEnabled(task), startTime, delay);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return super.scheduleWithFixedDelay(whenSharedSchedulingEnabled(task), delay);
        }
    }
}
