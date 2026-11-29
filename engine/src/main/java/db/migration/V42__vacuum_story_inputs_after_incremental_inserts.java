package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V42__vacuum_story_inputs_after_incremental_inserts extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        if (!"PostgreSQL".equals(context.getConnection().getMetaData().getDatabaseProductName())) return;
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    ALTER TABLE story_article_inputs SET (autovacuum_vacuum_insert_scale_factor = 0.01)
                    """);
        }
    }
}
