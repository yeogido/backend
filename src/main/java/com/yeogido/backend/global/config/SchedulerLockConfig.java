package com.yeogido.backend.global.config;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import net.javacrumbs.shedlock.support.KeepAliveLockProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@Profile("prod")
@EnableSchedulerLock(defaultLockAtMostFor = "10m")
class SchedulerLockConfig {

    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService schedulerLockRenewalExecutor() {
        return Executors.newSingleThreadScheduledExecutor(task -> new Thread(task, "scheduler-lock-renewal"));
    }

    @Bean
    LockProvider lockProvider(DataSource dataSource, ScheduledExecutorService schedulerLockRenewalExecutor) {
        var jdbcProvider = new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(new JdbcTemplate(dataSource))
                .usingDbTime()
                .build());
        return new KeepAliveLockProvider(jdbcProvider, schedulerLockRenewalExecutor);
    }
}
