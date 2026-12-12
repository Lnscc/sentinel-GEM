package com.example.globalnewsenginev1.images;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThumbnailCacheTests {
    @TempDir Path directory;
    private final ImageDownloader downloader = mock(ImageDownloader.class);
    private final ThumbnailRenderer renderer = mock(ThumbnailRenderer.class);
    private final String first = "https://images.example.com/one.jpg";
    private final String second = "https://images.example.com/two.jpg";

    @Test
    void backgroundPreparationYieldsToForegroundAndReusesCompletedEntry() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(downloader.download(anyString())).thenAnswer(invocation -> {
            started.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Test timed out");
            return new byte[] {9};
        });
        when(renderer.render(any())).thenReturn(new byte[] {1});
        var cache = cache(10_000);
        String third = "https://images.example.com/three.jpg";
        try (var threads = Executors.newFixedThreadPool(2)) {
            var one = threads.submit(() -> cache.get(first));
            var two = threads.submit(() -> cache.get(second));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cache.prepare(third)).isFalse();
            verify(downloader, never()).download(third);
            release.countDown();
            one.get(5, TimeUnit.SECONDS);
            two.get(5, TimeUnit.SECONDS);
        }
        assertThat(cache.prepare(first)).isTrue();
        assertThat(cache.prepare(third)).isTrue();
        assertThat(cache.get(third)).containsExactly(1);
        verify(downloader, times(1)).download(third);
    }

    @Test
    void reusesOneDurableEntryPerSourceAndPrunesUnreferencedSources() throws Exception {
        var thumbnail = new byte[] {1, 2, 3};
        when(downloader.download(anyString())).thenReturn(new byte[] {9});
        when(renderer.render(any())).thenReturn(thumbnail);
        var cache = cache(10_000);
        assertThat(cache.get(first)).containsExactly(thumbnail);
        assertThat(cache.get(first)).containsExactly(thumbnail);
        cache.get(second);
        verify(downloader, times(1)).download(first);
        var restored = cache(10_000);
        assertThat(restored.get(first)).containsExactly(thumbnail);
        verify(downloader, times(1)).download(first);
        restored.prune(Set.of(first));
        assertThat(restored.sources()).containsExactly(first);
        restored.prune(Set.of());
        assertThat(restored.sources()).isEmpty();
        try (var files = Files.list(directory)) { assertThat(files.count()).isZero(); }
    }

    @Test
    void evictsOldestEntryWithinBudgetIncludingItsMetadata() throws Exception {
        when(downloader.download(anyString())).thenReturn(new byte[] {9});
        when(renderer.render(any())).thenReturn(new byte[100]);
        var cache = cache(200);
        cache.get(first);
        cache.get(second);
        assertThat(cache.sources()).containsExactly(second);
        try (var files = Files.list(directory)) {
            assertThat(files.mapToLong(path -> path.toFile().length()).sum()).isLessThanOrEqualTo(200);
        }
        assertThat(cache(120).sources()).isEmpty();
    }

    @Test
    void deduplicatesConcurrentRequestsForSameSource() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(downloader.download(first)).thenAnswer(invocation -> {
            started.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Test timed out");
            return new byte[] {9};
        });
        when(renderer.render(any())).thenReturn(new byte[] {1});
        var cache = cache(10_000);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var one = threads.submit(() -> cache.get(first));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var two = threads.submit(() -> cache.get(first));
            release.countDown();
            assertThat(one.get(5, TimeUnit.SECONDS)).containsExactly(1);
            assertThat(two.get(5, TimeUnit.SECONDS)).containsExactly(1);
        }
        verify(downloader, times(1)).download(first);
    }

    @Test
    void suppressesRepeatedDownloadFailuresUntilThirtySecondsHaveElapsed() throws Exception {
        when(downloader.download(first)).thenThrow(new IOException("unavailable"));
        var now = new AtomicLong();
        var cache = new ThumbnailCache(downloader, renderer, directory.toString(), 10_000, now::get);
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        assertThat(cache.sources()).isEmpty();
        try (var files = Files.list(directory)) { assertThat(files.count()).isZero(); }
        doReturn(new byte[] {9}).when(downloader).download(first);
        when(renderer.render(any())).thenReturn(new byte[] {1});
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        now.set(TimeUnit.SECONDS.toNanos(30) - 1);
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        verify(downloader, times(1)).download(first);
        now.incrementAndGet();
        assertThat(cache.get(first)).containsExactly(1);
        verify(downloader, times(2)).download(first);
    }

    @Test
    void suppressesRenderingFailuresWithoutBlockingOtherSources() throws Exception {
        when(downloader.download(first)).thenReturn(new byte[] {1});
        when(downloader.download(second)).thenReturn(new byte[] {2});
        when(renderer.render(new byte[] {1})).thenThrow(new IOException("unsupported image"));
        when(renderer.render(new byte[] {2})).thenReturn(new byte[] {3});
        var cache = cache(10_000);
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        assertThat(cache.get(second)).containsExactly(3);
        verify(downloader, times(1)).download(first);
        verify(renderer, times(1)).render(new byte[] {1});
    }

    @Test
    void boundsFailureEntriesAndEvictsTheOldestFailure() throws Exception {
        when(downloader.download(anyString())).thenThrow(new IOException("unavailable"));
        var cache = new ThumbnailCache(downloader, renderer, directory.toString(), 10_000, () -> 0L);
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        for (int index = 0; index < ThumbnailCache.MAX_FAILURE_ENTRIES; index++) {
            String source = "https://images.example.com/" + index + ".jpg";
            assertThatThrownBy(() -> cache.get(source)).isInstanceOf(IOException.class);
        }
        String latest = "https://images.example.com/" + (ThumbnailCache.MAX_FAILURE_ENTRIES - 1) + ".jpg";
        assertThatThrownBy(() -> cache.get(latest)).isInstanceOf(IOException.class);
        verify(downloader, times(1)).download(latest);
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        verify(downloader, times(2)).download(first);
    }

    @Test
    void doesNotCacheInterruptedGenerationAdmission() throws Exception {
        when(downloader.download(first)).thenReturn(new byte[] {9});
        when(renderer.render(any())).thenReturn(new byte[] {1});
        var cache = cache(10_000);
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        } finally {
            Thread.interrupted();
        }
        assertThat(cache.get(first)).containsExactly(1);
        verify(downloader, times(1)).download(first);
    }

    @Test
    void doesNotCacheLocalStorageFailures() throws Exception {
        when(downloader.download(first)).thenReturn(new byte[] {9});
        when(renderer.render(any())).thenReturn(new byte[200]);
        var cache = cache(150);
        assertThatThrownBy(() -> cache.get(first)).isInstanceOf(IOException.class);
        when(renderer.render(any())).thenReturn(new byte[] {1});
        assertThat(cache.get(first)).containsExactly(1);
        verify(downloader, times(2)).download(first);
    }

    private ThumbnailCache cache(long bytes) throws IOException {
        return new ThumbnailCache(downloader, renderer, directory.toString(), bytes);
    }
}
