package com.yeogido.backend.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yeogido.backend.domain.course.embedding.scheduler.CourseEmbeddingIndexScheduler;
import com.yeogido.backend.domain.course.embedding.service.CourseEmbeddingIndexService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

class SchedulerLockConfigTest {

    @Test
    void twoAppInstancesShareTheJobLockAndReleaseItAfterTheFirstJobCompletes() throws Exception {
        var database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("db/migration/V56__create_shedlock_table.sql")
                .build();
        var blueJob = mock(CourseEmbeddingIndexService.class);
        var greenJob = mock(CourseEmbeddingIndexService.class);
        var blueStarted = new CountDownLatch(1);
        var allowBlueToFinish = new CountDownLatch(1);
        when(blueJob.reindexNextBatch()).thenAnswer(invocation -> {
            blueStarted.countDown();
            assertThat(allowBlueToFinish.await(5, TimeUnit.SECONDS)).isTrue();
            return 0;
        });

        try (var blue = appInstance(database, blueJob);
                var green = appInstance(database, greenJob);
                var executor = Executors.newSingleThreadExecutor()) {
            var blueScheduler = blue.getBean(CourseEmbeddingIndexScheduler.class);
            var greenScheduler = green.getBean(CourseEmbeddingIndexScheduler.class);
            var runningJob = executor.submit(blueScheduler::indexCourses);
            try {
                assertThat(blueStarted.await(5, TimeUnit.SECONDS)).isTrue();
                greenScheduler.indexCourses();
                verifyNoInteractions(greenJob);
            } finally {
                allowBlueToFinish.countDown();
            }

            runningJob.get(5, TimeUnit.SECONDS);
            greenScheduler.indexCourses();
            verify(greenJob).reindexNextBatch();
        } finally {
            database.shutdown();
        }
    }

    private AnnotationConfigApplicationContext appInstance(DataSource database, CourseEmbeddingIndexService job) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().setActiveProfiles("prod");
        TestPropertyValues.of("app.course-search.embedding.enabled=true").applyTo(context);
        context.registerBean(DataSource.class, () -> database);
        context.registerBean(CourseEmbeddingIndexService.class, () -> job);
        context.register(SchedulerLockConfig.class, CourseEmbeddingIndexScheduler.class);
        context.refresh();
        return context;
    }
}
