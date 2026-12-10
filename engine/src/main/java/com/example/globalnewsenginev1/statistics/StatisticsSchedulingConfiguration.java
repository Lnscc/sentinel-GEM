package com.example.globalnewsenginev1.statistics;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
class StatisticsSchedulingConfiguration {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler statisticsScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("statistics-sampling-");
        return scheduler;
    }
}
