package com.yeogido.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeploymentSchedulingConfigTest {

    @Test
    void migrationSkipsTasksUntilSharedSchedulingIsCommitted(@TempDir Path directory) throws Exception {
        Path sharedScheduling = directory.resolve("scheduling-shared");
        var scheduler = new DeploymentSchedulingConfig.SharedLockScheduler(sharedScheduling);
        var invocations = new CountDownLatch(1);
        var skippedFirings = new CountDownLatch(3);
        scheduler.initialize();
        try {
            scheduler.schedule(invocations::countDown, context -> {
                skippedFirings.countDown();
                return Instant.now().plus(Duration.ofMillis(10));
            });
            assertThat(skippedFirings.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(invocations.getCount()).isEqualTo(1);

            Files.writeString(directory.resolve("active-slot"), "app-green\n");
            assertThat(invocations.getCount()).isEqualTo(1);

            Path pending = Files.createFile(directory.resolve("pending-switch"));
            Files.move(pending, sharedScheduling);

            assertThat(invocations.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            scheduler.shutdown();
        }
    }
}
