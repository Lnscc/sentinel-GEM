package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V41__vacuum_snapshot_members_after_bounded_deletes extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        if (!"PostgreSQL".equals(context.getConnection().getMetaData().getDatabaseProductName())) return;
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    ALTER TABLE story_snapshot_members SET (autovacuum_vacuum_scale_factor = 0.01)
                    """);
        }
    }
}
