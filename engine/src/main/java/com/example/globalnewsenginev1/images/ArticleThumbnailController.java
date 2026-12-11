package com.example.globalnewsenginev1.images;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

@RestController
public class ArticleThumbnailController {
    private final ThumbnailSourceRepository sources;
    private final ThumbnailCache cache;

    public ArticleThumbnailController(ThumbnailSourceRepository sources, ThumbnailCache cache) {
        this.sources = sources;
        this.cache = cache;
    }

    @GetMapping("/articles/{id}/thumbnail")
    public ResponseEntity<byte[]> thumbnail(@PathVariable long id,
            @RequestParam(required = false) String v,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        if (id <= 0 || v == null || !v.matches("[a-f0-9]{64}")) return failure(400);
        var source = sources.find(id).filter(url -> ThumbnailCache.key(url).equals(v));
        if (source.isEmpty()) return failure(404);
        String etag = '"' + v + '"';
        // Resolve retention and source revision before honouring a browser validator.
        if (ifNoneMatch != null && Arrays.stream(ifNoneMatch.split(","))
                .map(String::trim).anyMatch(tag -> tag.equals("*") || tag.equals(etag) || tag.equals("W/" + etag))) {
            return ResponseEntity.status(304).eTag(etag)
                    .cacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePublic()).build();
        }
        try {
            byte[] image = cache.get(source.get());
            // A cold download may overlap article expiry/deletion or a source update.
            if (!sources.find(id).equals(source)) {
                if (!sources.retained(java.util.Set.of(source.get())).contains(source.get())) cache.remove(source.get());
                return failure(404);
            }
            return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).eTag(etag)
                    .header("X-Content-Type-Options", "nosniff")
                    .cacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePublic()).body(image);
        } catch (IOException exception) {
            return failure(502);
        }
    }

    private static ResponseEntity<byte[]> failure(int status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }
}
