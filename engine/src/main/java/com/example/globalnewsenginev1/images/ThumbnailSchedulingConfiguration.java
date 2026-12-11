package com.example.globalnewsenginev1.images;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
class ThumbnailSchedulingConfiguration {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler thumbnailScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("thumbnail-cleanup-");
        return scheduler;
    }
}
