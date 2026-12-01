package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V45__checkpoint_story_snapshot_retention_preparation extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            String arrayType = "PostgreSQL".equals(context.getConnection().getMetaData().getDatabaseProductName())
                    ? "BIGINT[]" : "BIGINT ARRAY";
            statement.execute("""
                    CREATE TABLE story_snapshot_retention_preparation (
                        snapshot_id BIGINT PRIMARY KEY REFERENCES story_snapshots(id),
                        run_fencing_token BIGINT NOT NULL,
                        last_assignment_id BIGINT NOT NULL DEFAULT 0,
                        pairs_complete BOOLEAN NOT NULL DEFAULT FALSE,
                        article_id_deltas %s
                    )
                    """.formatted(arrayType));
            statement.execute("""
                    CREATE TABLE story_snapshot_retention_prepared_pairs (
                        snapshot_id BIGINT NOT NULL REFERENCES story_snapshot_retention_preparation(snapshot_id) ON DELETE CASCADE,
                        pair_id BIGINT NOT NULL REFERENCES story_pair_decisions(id),
                        PRIMARY KEY (snapshot_id, pair_id)
                    )
                    """);
            statement.execute("""
                    CREATE INDEX idx_story_assignment_decisions_snapshot_id
                    ON story_assignment_decisions (snapshot_id, id)
                    """);
        }
    }
}
