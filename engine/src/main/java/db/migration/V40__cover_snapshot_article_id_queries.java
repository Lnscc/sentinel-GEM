package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V40__cover_snapshot_article_id_queries extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        if (!"PostgreSQL".equals(context.getConnection().getMetaData().getDatabaseProductName())) return;
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    CREATE INDEX idx_story_article_inputs_article_covering
                    ON story_article_inputs (id) INCLUDE (article_id)
                    """);
        }
    }
}
