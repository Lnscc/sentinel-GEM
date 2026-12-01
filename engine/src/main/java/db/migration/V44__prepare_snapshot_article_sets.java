package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V44__prepare_snapshot_article_sets extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        boolean postgres = "PostgreSQL".equals(context.getConnection().getMetaData().getDatabaseProductName());
        String binary = postgres ? "BYTEA" : "BINARY LARGE OBJECT";
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TABLE story_snapshot_article_sets (
                        snapshot_id BIGINT PRIMARY KEY REFERENCES story_snapshots(id),
                        last_input_id BIGINT NOT NULL DEFAULT 0,
                        article_ids %s
                    )
                    """.formatted(binary));
            if (postgres) {
                statement.execute("""
                        CREATE FUNCTION story_guard_complete_article_set() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            IF OLD.article_ids IS NOT NULL THEN
                                RAISE EXCEPTION 'Completed snapshot article sets are immutable';
                            END IF;
                            RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
                        END $$
                        """);
                statement.execute("""
                        CREATE TRIGGER trg_story_snapshot_article_set_immutable
                        BEFORE UPDATE OR DELETE ON story_snapshot_article_sets
                        FOR EACH ROW EXECUTE FUNCTION story_guard_complete_article_set()
                        """);
            }
            statement.execute("""
                    CREATE TABLE story_snapshot_article_set_chunks (
                        snapshot_id BIGINT NOT NULL REFERENCES story_snapshot_article_sets(snapshot_id),
                        last_input_id BIGINT NOT NULL,
                        article_ids %s NOT NULL,
                        PRIMARY KEY(snapshot_id, last_input_id)
                    )
                    """.formatted(binary));
        }
    }
}
