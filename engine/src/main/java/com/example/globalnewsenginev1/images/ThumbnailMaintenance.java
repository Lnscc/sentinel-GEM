package com.example.globalnewsenginev1.images;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
public class ThumbnailMaintenance {
    private static final Logger log = LoggerFactory.getLogger(ThumbnailMaintenance.class);
    private final ThumbnailCache cache;
    private final ThumbnailSourceRepository sources;

    public ThumbnailMaintenance(ThumbnailCache cache, ThumbnailSourceRepository sources) {
        this.cache = cache;
        this.sources = sources;
    }

    @Scheduled(scheduler = "thumbnailScheduler", initialDelayString = "${images.thumbnails.cleanup-initial-delay:PT2M}",
            fixedDelayString = "${images.thumbnails.cleanup-interval:PT5M}")
    public void clean() throws IOException {
        var cached = cache.sources();
        var retained = sources.retained(cached);
        // New entries created while the database query runs were not part of this check.
        for (String source : cached) {
            if (!retained.contains(source)) cache.remove(source);
        }
        log.debug("Checked {} cached thumbnail sources for retained article references", cached.size());
    }
}
