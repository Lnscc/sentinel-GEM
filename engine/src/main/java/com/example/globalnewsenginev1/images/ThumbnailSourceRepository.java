package com.example.globalnewsenginev1.images;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.List;
import java.util.Set;

@Repository
public class ThumbnailSourceRepository {
    private final JdbcTemplate jdbc;
    private final RetentionWindow retention;

    public ThumbnailSourceRepository(JdbcTemplate jdbc, RetentionWindow retention) {
        this.jdbc = jdbc;
        this.retention = retention;
    }

    public Optional<String> find(long articleId) {
        return jdbc.query("""
                SELECT g.main_image_url FROM articles a JOIN gdelt_gkg g ON g.article_id = a.id
                WHERE a.id = ? AND a.first_seen_at >= ?
                  AND g.main_image_url IS NOT NULL AND TRIM(g.main_image_url) <> ''
                ORDER BY g.source_timestamp, g.id LIMIT 1
                """, (rs, row) -> rs.getString(1), articleId, Timestamp.from(retention.cutoff()))
                .stream().findFirst();
    }

    public Set<String> retained(Collection<String> sources) {
        if (sources.isEmpty()) return Set.of();
        // One array parameter avoids a full GKG scan for every small URL batch.
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Set<String>>) connection -> {
            var urls = connection.createArrayOf("varchar", sources.toArray(String[]::new));
            try (var statement = connection.prepareStatement("""
                    SELECT DISTINCT g.main_image_url FROM gdelt_gkg g JOIN articles a ON a.id = g.article_id
                    WHERE a.first_seen_at >= ? AND g.main_image_url = ANY(?)
                    """)) {
                statement.setTimestamp(1, Timestamp.from(retention.cutoff()));
                statement.setArray(2, urls);
                statement.setQueryTimeout(30);
                try (var rows = statement.executeQuery()) {
                    var retained = new HashSet<String>();
                    while (rows.next()) retained.add(rows.getString(1));
                    return retained;
                }
            } finally {
                urls.free();
            }
        });
    }

    public List<Long> preparationCandidates(int limit) {
        return jdbc.query(connection -> {
            // Bound each version's priority scan before merging; a global join sorts the full retained set.
            var statement = connection.prepareStatement("""
                SELECT candidate.representative_article_id
                FROM story_clustering_versions v
                CROSS JOIN LATERAL (
                    SELECT s.representative_article_id, s.member_count, s.effective_to, s.id
                    FROM stories s
                    JOIN articles a ON a.id = s.representative_article_id AND a.first_seen_at >= ?
                    WHERE s.clustering_version_id = v.id AND s.state <> 'SUPERSEDED'
                      AND EXISTS (SELECT 1 FROM gdelt_gkg g WHERE g.article_id = a.id
                                  AND g.main_image_url IS NOT NULL AND TRIM(g.main_image_url) <> '')
                    ORDER BY s.member_count DESC, s.effective_to DESC, s.id DESC
                    LIMIT ?
                ) candidate
                WHERE v.status = 'ACTIVE'
                ORDER BY candidate.member_count DESC, candidate.effective_to DESC, candidate.id DESC
                LIMIT ?
                """);
            statement.setTimestamp(1, Timestamp.from(retention.cutoff()));
            statement.setInt(2, limit);
            statement.setInt(3, limit);
            statement.setQueryTimeout(2);
            return statement;
        }, (rs, row) -> rs.getLong(1));
    }
}
