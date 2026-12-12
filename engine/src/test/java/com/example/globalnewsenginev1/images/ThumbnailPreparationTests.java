package com.example.globalnewsenginev1.images;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.Mockito.*;

class ThumbnailPreparationTests {
    private final ThumbnailCache cache = mock(ThumbnailCache.class);
    private final ThumbnailSourceRepository sources = mock(ThumbnailSourceRepository.class);

    @Test
    void skipsCachedAndMissingSourcesAndContinuesPastFailedSourcesOnNextPoll() throws Exception {
        when(cache.sources()).thenReturn(Set.of("cached"));
        when(sources.preparationCandidates(100)).thenReturn(List.of(1L, 2L, 3L, 4L));
        when(sources.find(1)).thenReturn(Optional.of("cached"));
        when(sources.find(2)).thenReturn(Optional.empty());
        when(sources.find(3)).thenReturn(Optional.of("broken"));
        when(sources.find(4)).thenReturn(Optional.of("good"));
        when(cache.prepare("broken")).thenThrow(new IOException("source unavailable"));
        when(cache.prepare("good")).thenReturn(true);
        var preparation = new ThumbnailPreparation(cache, sources, 1, Duration.ofSeconds(12));

        preparation.prepare();
        verify(cache).prepare("broken");
        verify(cache, never()).prepare("good");
        preparation.prepare();
        verify(cache).prepare("good");
        verify(cache, never()).prepare("cached");
    }

    @Test
    void duplicateRepresentativesCannotStarveLaterImages() throws Exception {
        when(cache.sources()).thenReturn(Set.of());
        when(sources.preparationCandidates(100)).thenReturn(List.of(1L, 2L, 1L, 3L));
        for (long id : List.of(1L, 2L, 3L)) {
            when(sources.find(id)).thenReturn(Optional.of("source" + id));
            when(cache.prepare("source" + id)).thenThrow(new IOException("unavailable"));
        }
        var preparation = new ThumbnailPreparation(cache, sources, 1, Duration.ofSeconds(12));
        preparation.prepare();
        preparation.prepare();
        preparation.prepare();
        verify(cache).prepare("source3");
    }

    @Test
    void yieldsWhenForegroundGenerationIsBusy() throws Exception {
        when(cache.sources()).thenReturn(Set.of());
        when(sources.preparationCandidates(100)).thenReturn(List.of(1L, 2L));
        when(sources.find(1)).thenReturn(Optional.of("first"));
        when(cache.prepare("first")).thenReturn(false);
        new ThumbnailPreparation(cache, sources, 4, Duration.ofSeconds(12)).prepare();
        verify(sources, never()).find(2);
    }

    @Test
    void removesPreparedSourceThatChangedDuringDownloadUnlessStillShared() throws Exception {
        when(cache.sources()).thenReturn(Set.of());
        when(sources.preparationCandidates(100)).thenReturn(List.of(1L));
        when(sources.find(1)).thenReturn(Optional.of("old"), Optional.of("new"));
        when(cache.prepare("old")).thenReturn(true);
        when(sources.retained(Set.of("old"))).thenReturn(Set.of());
        new ThumbnailPreparation(cache, sources, 4, Duration.ofSeconds(12)).prepare();
        verify(cache).remove("old");
    }
}
