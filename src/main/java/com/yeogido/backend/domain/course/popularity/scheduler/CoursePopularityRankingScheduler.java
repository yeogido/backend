package com.yeogido.backend.domain.course.popularity.scheduler;

import com.yeogido.backend.domain.course.popularity.service.CoursePopularityRankingService;
import com.yeogido.backend.global.logging.ScheduledExecution;
import lombok.RequiredArgsConstructor;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!test")
@Component
@RequiredArgsConstructor
public class CoursePopularityRankingScheduler {

    private final CoursePopularityRankingService coursePopularityRankingService;

    @Scheduled(cron = "0 0 * * * *")
    @SchedulerLock(name = "course.popularity.ranking", lockAtLeastFor = "5m")
    public void refreshPopularityRankings() {
        try (var execution = ScheduledExecution.start("coursePopularityRanking")) {
            try {
                // 조회용 인기 랭킹 갱신
                coursePopularityRankingService.refreshPopularityRankings();
                execution.complete();
            } catch (RuntimeException | Error failure) {
                execution.failed(failure);
                throw failure;
            }
        }
    }
}
