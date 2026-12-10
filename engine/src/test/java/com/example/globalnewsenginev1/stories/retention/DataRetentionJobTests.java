package com.example.globalnewsenginev1.stories.retention;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import com.example.globalnewsenginev1.statistics.CleanupRunRecorder;
import com.example.globalnewsenginev1.statistics.CleanupStatistics;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.mockito.Mockito.*;

class DataRetentionJobTests {
    @Test
    void recordsSuccessfulNoOpButNotBusyRun() {
        var now = Instant.parse("2026-12-10T12:00:00Z");
        var service = mock(DataRetentionService.class);
        var recorder = mock(CleanupRunRecorder.class);
        var job = new DataRetentionJob(service, new RetentionWindow(Clock.fixed(now, ZoneOffset.UTC)), 2);
        job.setCleanupRuns(recorder);
        when(service.clean(now)).thenReturn(new DataRetentionService.Result(false, 0, Map.of()));
        job.clean();
        verify(recorder).succeeded(CleanupStatistics.DATA, now);

        var busyRecorder = mock(CleanupRunRecorder.class);
        job.setCleanupRuns(busyRecorder);
        when(service.clean(now)).thenReturn(new DataRetentionService.Result(true, 0, Map.of()));
        job.clean();
        verifyNoInteractions(busyRecorder);
    }
}
