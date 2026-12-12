package com.example.globalnewsenginev1.stories.snapshot;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SnapshotArticleSetBackfillTests {
    @Test
    void boundedPollResumesDurablePreparationWithoutProcessingAnEntireLegacyBacklog() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.execute(any(ConnectionCallback.class))).thenReturn(true);
        when(jdbc.queryForList(any(String.class), eq(Long.class))).thenReturn(List.of(1L, 2L));
        var backfill = spy(new SnapshotArticleSetBackfill(jdbc, mock(PlatformTransactionManager.class)));
        doReturn(true).when(backfill).preparePage(anyLong());

        backfill.prepareLegacySets();
        verify(backfill, times(2)).preparePage(1L);
        verify(backfill, never()).preparePage(2L);

        backfill.prepareLegacySets();
        verify(backfill, times(2)).preparePage(1L);
        verify(backfill, times(2)).preparePage(2L);
    }
}
