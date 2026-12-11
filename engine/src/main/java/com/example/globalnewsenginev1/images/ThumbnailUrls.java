package com.example.globalnewsenginev1.images;

/** Versioned, same-origin map image URLs; detail views keep the source URL. */
public final class ThumbnailUrls {
    private ThumbnailUrls() {}

    public static String forArticle(long articleId, String source) {
        if (articleId <= 0 || source == null || source.isBlank()) return null;
        return "/api/articles/" + articleId + "/thumbnail?v=" + ThumbnailCache.key(source);
    }
}
