package com.example.globalnewsenginev1.gdelt.retention;

import com.example.globalnewsenginev1.statistics.CleanupRunRecorder;
import com.example.globalnewsenginev1.statistics.CleanupStatistics;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

class GdeltPayloadRetentionJobTests {

    @Test
    void recordsSuccessfulNoOpButNotFailedCleanup() {
        var service = mock(GdeltPayloadRetentionService.class);
        var recorder = mock(CleanupRunRecorder.class);
        var job = new GdeltPayloadRetentionJob(service, Duration.ofDays(7), 2, 1);
        job.setCleanupRuns(recorder);
        when(service.cleanupBatch(any(), eq(2))).thenReturn(new GdeltPayloadRetentionResult(0, 0, 0));
        job.cleanupPayloads();
        verify(recorder).succeeded(eq(CleanupStatistics.PAYLOAD), any());

        var failedRecorder = mock(CleanupRunRecorder.class);
        job.setCleanupRuns(failedRecorder);
        when(service.cleanupBatch(any(), eq(2))).thenThrow(new IllegalStateException("database unavailable"));
        assertThatThrownBy(job::cleanupPayloads).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(failedRecorder);
    }

    @Test
    void runsBoundedBatchesUntilNoMorePayloadsAreDeleted() {
        GdeltPayloadRetentionService service = mock(GdeltPayloadRetentionService.class);
        when(service.cleanupBatch(any(Instant.class), eq(2)))
                .thenReturn(new GdeltPayloadRetentionResult(2, 1, 1))
                .thenReturn(new GdeltPayloadRetentionResult(0, 0, 0));
        GdeltPayloadRetentionJob job = new GdeltPayloadRetentionJob(service, Duration.ofDays(7), 2, 10);

        job.cleanupPayloads();

        verify(service, times(2)).cleanupBatch(any(Instant.class), eq(2));
    }

    @Test
    void rejectsUnboundedOrInvalidConfiguration() {
        GdeltPayloadRetentionService service = mock(GdeltPayloadRetentionService.class);

        assertThatThrownBy(() -> new GdeltPayloadRetentionJob(service, Duration.ofDays(-1), 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GdeltPayloadRetentionJob(service, Duration.ofDays(7), 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GdeltPayloadRetentionJob(service, Duration.ofDays(7), 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
