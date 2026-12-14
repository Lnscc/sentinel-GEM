package com.example.globalnewsenginev1.stories.query;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record StorySummary(
        UUID id,
        String state,
        Instant effectiveFrom,
        Instant effectiveTo,
        StoryLocation location,
        List<StoryLocation> locations,
        StoryArticle representativeArticle,
        long memberCount,
        long sourceCount,
        StoryMapPreview mapPreview
) {
    public StorySummary(UUID id, String state, Instant effectiveFrom, Instant effectiveTo,
                        StoryLocation location, List<StoryLocation> locations,
                        StoryArticle representativeArticle, long memberCount, long sourceCount) {
        this(id, state, effectiveFrom, effectiveTo, location, locations, representativeArticle, memberCount, sourceCount, null);
    }

    public StorySummary {
        locations = List.copyOf(locations);
    }
}
