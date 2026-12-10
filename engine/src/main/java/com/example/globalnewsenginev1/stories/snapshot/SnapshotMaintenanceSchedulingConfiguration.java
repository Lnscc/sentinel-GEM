package com.example.globalnewsenginev1.stories.snapshot;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
class SnapshotMaintenanceSchedulingConfiguration {
    // Keep Boot's default scheduler for all unqualified jobs.
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler snapshotMaintenanceScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("snapshot-maintenance-");
        return scheduler;
    }
}
