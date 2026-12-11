package com.example.globalnewsenginev1.images;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.util.Set;

import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

class ThumbnailMaintenanceTests {
    @TempDir java.nio.file.Path directory;
    @Test
    void doesNotRemoveNewEntriesCreatedWhileArticleReferencesAreBeingChecked() throws Exception {
        var downloader = mock(ImageDownloader.class);
        var renderer = mock(ThumbnailRenderer.class);
        when(downloader.download(anyString())).thenReturn(new byte[]{1});
        when(renderer.render(any())).thenReturn(new byte[]{2});
        var cache = new ThumbnailCache(downloader, renderer, directory.toString(), 100_000);
        var sources = mock(ThumbnailSourceRepository.class);
        var snapshot = Set.of("https://example.com/old.jpg");
        cache.get("https://example.com/old.jpg");
        when(sources.retained(snapshot)).thenAnswer(invocation -> {
            cache.get("https://example.com/new.jpg");
            return Set.of();
        });

        new ThumbnailMaintenance(cache, sources).clean();

        assertThat(cache.sources()).containsExactly("https://example.com/new.jpg");
        assertThat(directory.resolve(ThumbnailCache.key("https://example.com/new.jpg") + ".thumb")).exists();
        assertThat(directory.resolve(ThumbnailCache.key("https://example.com/old.jpg") + ".thumb")).doesNotExist();
    }
}
