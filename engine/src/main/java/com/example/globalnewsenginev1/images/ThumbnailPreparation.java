package com.example.globalnewsenginev1.images;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;

/** Small, resumable preparation outside story publication and browser requests. */
@Component
@ConditionalOnProperty(name = "images.thumbnails.prepare.enabled", havingValue = "true", matchIfMissing = true)
public class ThumbnailPreparation {
    private final ThumbnailCache cache;
    private final ThumbnailSourceRepository sources;
    private final int batchSize;
    private final Duration budget;
    private long afterArticleId;

    public ThumbnailPreparation(ThumbnailCache cache, ThumbnailSourceRepository sources,
            @Value("${images.thumbnails.prepare-batch-size:4}") int batchSize,
            @Value("${images.thumbnails.prepare-budget:PT12S}") Duration budget) {
        if (batchSize < 1 || batchSize > 100 || budget.isNegative() || budget.isZero()) {
            throw new IllegalArgumentException("Invalid thumbnail preparation budget");
        }
        this.cache = cache;
        this.sources = sources;
        this.batchSize = batchSize;
        this.budget = budget;
    }

    @Scheduled(scheduler = "thumbnailScheduler", initialDelayString = "${images.thumbnails.prepare-initial-delay:PT30S}",
            fixedDelayString = "${images.thumbnails.prepare-interval:PT30S}")
    public void prepare() {
        long started = System.nanoTime();
        var cached = new java.util.HashSet<>(cache.sources());
        int attempted = 0;
        var candidates = sources.preparationCandidates(100).stream().distinct().toList();
        int next = candidates.indexOf(afterArticleId) + 1;
        for (int step = 0; step < candidates.size(); step++) {
            if (Thread.currentThread().isInterrupted() || attempted >= batchSize
                    || System.nanoTime() - started >= budget.toNanos()) break;
            long id = candidates.get((next + step) % candidates.size());
            afterArticleId = id;
            var source = sources.find(id);
            if (source.isEmpty() || cached.contains(source.get())) continue;
            attempted++;
            try {
                if (!cache.prepare(source.get())) break; // Foreground generation owns the available slots.
                cached.add(source.get());
                if (!sources.find(id).equals(source)
                        && !sources.retained(java.util.Set.of(source.get())).contains(source.get())) {
                    cache.remove(source.get());
                }
            } catch (IOException ignored) {
                // Cache failure suppression and the next bounded poll allow other sources to progress.
            }
        }
    }
}
