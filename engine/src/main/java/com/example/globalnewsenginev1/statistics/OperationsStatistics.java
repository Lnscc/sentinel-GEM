package com.example.globalnewsenginev1.statistics;

import java.time.Instant;
import java.util.List;

public record OperationsStatistics(Instant measuredAt, Instant lastAttemptAt, String unavailableReason,
                                   boolean stale, List<StatisticsReport.Metric> metrics,
                                   List<StorageSample> storageHistory,
                                   List<CleanupStatistics.CleanupStatus> cleanups) {
    public record StorageSample(Instant measuredAt, Long databaseBytes, Long diskTotalBytes,
                                Long diskUsedBytes, Long diskAvailableBytes) {}
}
