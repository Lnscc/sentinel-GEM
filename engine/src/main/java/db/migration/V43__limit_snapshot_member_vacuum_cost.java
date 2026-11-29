package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V43__limit_snapshot_member_vacuum_cost extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        if (!"PostgreSQL".equals(context.getConnection().getMetaData().getDatabaseProductName())) return;
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    ALTER TABLE story_snapshot_members SET (
                        autovacuum_vacuum_cost_limit = 50,
                        autovacuum_vacuum_cost_delay = 10)
                    """);
        }
    }
}
