package com.example.globalnewsenginev1.images;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class ArticleThumbnailControllerTests {
    private final String source = "https://publisher.example/image.jpg";
    private final String version = ThumbnailCache.key(source);
    private ThumbnailSourceRepository sources;
    private ThumbnailCache cache;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        sources = mock(ThumbnailSourceRepository.class);
        cache = mock(ThumbnailCache.class);
        mvc = standaloneSetup(new ArticleThumbnailController(sources, cache)).build();
        when(sources.find(1)).thenReturn(Optional.of(source));
    }

    @Test
    void servesCompressedImageWithVersionedBrowserCaching() throws Exception {
        byte[] image = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9};
        when(cache.get(source)).thenReturn(image);
        mvc.perform(get("/articles/1/thumbnail").param("v", version))
                .andExpect(status().isOk()).andExpect(content().contentType("image/jpeg"))
                .andExpect(header().string("ETag", '"' + version + '"'))
                .andExpect(header().string("Cache-Control", "max-age=86400, public"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(image));
    }

    @Test
    void validatesArticleBeforeReturningNotModified() throws Exception {
        mvc.perform(get("/articles/1/thumbnail").param("v", version)
                        .header("If-None-Match", "W/\"" + version + "\""))
                .andExpect(status().isNotModified());
        verifyNoInteractions(cache);
        when(sources.find(1)).thenReturn(Optional.empty());
        mvc.perform(get("/articles/1/thumbnail").param("v", version).header("If-None-Match", "*"))
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void rejectsMalformedInputAndNeverDownloadsStaleOrAbsentSources() throws Exception {
        mvc.perform(get("/articles/1/thumbnail")).andExpect(status().isBadRequest());
        mvc.perform(get("/articles/0/thumbnail").param("v", version)).andExpect(status().isBadRequest());
        mvc.perform(get("/articles/1/thumbnail").param("v", "bad")).andExpect(status().isBadRequest());
        mvc.perform(get("/articles/1/thumbnail").param("v", "0".repeat(64))).andExpect(status().isNotFound());
        mvc.perform(get("/articles/2/thumbnail").param("v", version)).andExpect(status().isNotFound());
        verifyNoInteractions(cache);
    }

    @Test
    void returnsNonCacheableFailureAndHandlesDeletionDuringDownload() throws Exception {
        when(cache.get(source)).thenThrow(new IOException("unreachable"));
        mvc.perform(get("/articles/1/thumbnail").param("v", version))
                .andExpect(status().isBadGateway()).andExpect(header().string("Cache-Control", "no-store"));
        reset(cache);
        when(cache.get(source)).thenReturn(new byte[]{1});
        when(sources.find(1)).thenReturn(Optional.of(source), Optional.empty());
        mvc.perform(get("/articles/1/thumbnail").param("v", version)).andExpect(status().isNotFound());
        verify(cache).remove(source);
    }
}
