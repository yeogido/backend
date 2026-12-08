package com.yeogido.backend.global.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("app.deployment.slot")
class DeploymentSchedulingConfig {

    @Bean
    ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder,
            @Value("${app.deployment.slot}") String slot) {
        return builder.awaitTermination(true)
                .awaitTerminationPeriod(Duration.ofSeconds(25))
                .configure(new ActiveSlotScheduler(slot, Path.of("/run/yeogido-deploy/active-slot")));
    }

    static final class ActiveSlotScheduler extends ThreadPoolTaskScheduler {
        private final String slot;
        private final Path activeSlot;

        ActiveSlotScheduler(String slot, Path activeSlot) {
            this.slot = slot;
            this.activeSlot = activeSlot;
        }

        // 대기 슬롯에서 실행을 건너뛰어도 다음 예약 유지
        private Runnable whenActive(Runnable task) {
            return () -> {
                String active;
                try {
                    active = Files.readString(activeSlot).strip();
                } catch (IOException ignored) {
                    return;
                }
                if (slot.equals(active)) {
                    task.run();
                }
            };
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            return super.schedule(whenActive(task), trigger);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            return super.schedule(whenActive(task), startTime);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return super.scheduleAtFixedRate(whenActive(task), startTime, period);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return super.scheduleAtFixedRate(whenActive(task), period);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return super.scheduleWithFixedDelay(whenActive(task), startTime, delay);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return super.scheduleWithFixedDelay(whenActive(task), delay);
        }
    }
}
