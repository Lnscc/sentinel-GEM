package com.example.globalnewsenginev1.stories.retention;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import com.example.globalnewsenginev1.statistics.CleanupRunRecorder;
import com.example.globalnewsenginev1.statistics.CleanupStatistics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "data.retention.enabled", havingValue = "true")
class DataRetentionJob {
    private static final Logger LOGGER = LoggerFactory.getLogger(DataRetentionJob.class);
    private final DataRetentionService service;
    private final RetentionWindow window;
    private final int maxBatches;
    private CleanupRunRecorder cleanupRuns;

    @Autowired
    void setCleanupRuns(CleanupRunRecorder cleanupRuns) { this.cleanupRuns = cleanupRuns; }

    DataRetentionJob(DataRetentionService service, RetentionWindow window,
                     @Value("${data.retention.max-batches-per-run:8}") int maxBatches) {
        if (maxBatches < 1) throw new IllegalArgumentException("Invalid retention work budget");
        this.service = service;
        this.window = window;
        this.maxBatches = maxBatches;
    }

    @Scheduled(scheduler = "snapshotMaintenanceScheduler",
            initialDelayString = "${data.retention.initial-delay:PT2M}",
            fixedDelayString = "${data.retention.poll-interval:PT1M}")
    void clean() {
        for (int batch = 0; batch < maxBatches; batch++) {
            var result = service.clean(window.now());
            if (result.busy()) return;
            if (result.removedRows() == 0 && !result.moreWork()) break;
            LOGGER.info("Seven-day retention batch: selectedArticles={}, removed={}", result.articlesSelected(), result.removed());
        }
        if (cleanupRuns != null) cleanupRuns.succeeded(CleanupStatistics.DATA, window.now());
    }
}
