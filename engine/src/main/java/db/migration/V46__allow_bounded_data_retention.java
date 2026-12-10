package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Authorizes only the individual rows registered by the bounded retention transaction. */
public class V46__allow_bounded_data_retention extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        if (!"PostgreSQL".equals(context.getConnection().getMetaData().getDatabaseProductName())) return;
        try (var sql = context.getConnection().createStatement()) {
            sql.execute("""
                    CREATE TABLE data_retention_progress (
                        singleton SMALLINT PRIMARY KEY CHECK (singleton=1),
                        artifact_cursor BIGINT NOT NULL DEFAULT 0 CHECK (artifact_cursor>=0),
                        projection_cursor TEXT NOT NULL DEFAULT ''
                    )
                    """);
            sql.execute("INSERT INTO data_retention_progress(singleton) VALUES(1)");
            // These are also needed by PostgreSQL's referential-integrity checks on parent deletion.
            for (String definition : new String[]{
                    "story_article_inputs (article_id)", "story_article_inputs (embedding_artifact_id)",
                    "story_snapshot_members (article_input_id, snapshot_id)",
                    "story_pair_decisions (left_article_input_id)", "story_pair_decisions (right_article_input_id)",
                    "story_pair_decisions (left_embedding_artifact_id)", "story_pair_decisions (right_embedding_artifact_id)",
                    "story_assignment_decisions (article_input_id)", "story_assignment_decisions (previous_story_id)",
                    "story_assignment_decisions (resulting_story_id)", "story_memberships (article_id)",
                    "story_memberships (decision_id)", "story_memberships (valid_from_run_id)",
                    "story_memberships (valid_to_run_id)", "stories (representative_article_ref)",
                    "stories (created_by_run_id)", "stories (last_changed_by_run_id)",
                    "story_snapshot_retention_prepared_pairs (pair_id)"}) {
                String index = "idx_retention_" + definition.replace(" (", "_").replace(")", "")
                        .replace(", ", "_");
                sql.execute("CREATE INDEX " + index + " ON " + definition);
            }
            // Skip the fresh artifact tail without fetching every heap row during an ID-keyset sweep.
            sql.execute("CREATE INDEX idx_retention_embedding_artifacts_candidates ON story_embedding_artifacts (id) INCLUDE (created_at)");
            // Match both ordering keys so timestamp ties do not expand a bounded article batch.
            sql.execute("CREATE INDEX idx_retention_articles_expiry ON articles (first_seen_at, id)");
            // Protect in-flight requests without scanning the completed attempt history.
            sql.execute("CREATE INDEX idx_retention_pending_embedding_attempts ON story_embedding_attempts (started_at, embedding_artifact_id) WHERE status = 'PENDING'");
            sql.execute("""
                    CREATE FUNCTION data_retention_row_allowed(table_name TEXT, row_key TEXT)
                    RETURNS BOOLEAN LANGUAGE plpgsql STABLE AS $$
                    DECLARE permitted BOOLEAN;
                    BEGIN
                        IF current_setting('data.retention', true) IS DISTINCT FROM 'on'
                           OR to_regclass('pg_temp.data_retention_scope') IS NULL THEN
                            RETURN FALSE;
                        END IF;
                        SELECT EXISTS (SELECT 1 FROM pg_temp.data_retention_scope authorized
                            WHERE authorized.table_name = $1 AND authorized.row_key = $2)
                            INTO permitted;
                        RETURN permitted;
                    END $$
                    """);
            sql.execute("""
                    CREATE OR REPLACE FUNCTION story_guard_ready_embedding() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_OP = 'DELETE' AND data_retention_row_allowed(TG_TABLE_NAME, OLD.id::text) THEN RETURN OLD; END IF;
                        IF OLD.status = 'READY' THEN RAISE EXCEPTION 'READY embedding artifacts are immutable'; END IF;
                        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
                    END $$
                    """);
            sql.execute("""
                    CREATE OR REPLACE FUNCTION story_reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_OP = 'DELETE' AND data_retention_row_allowed(TG_TABLE_NAME, OLD.id::text) THEN RETURN OLD; END IF;
                        IF TG_TABLE_NAME = 'story_assignment_decisions' AND TG_OP = 'UPDATE' THEN
                            IF data_retention_row_allowed(TG_TABLE_NAME, OLD.id::text)
                               AND NEW.previous_story_id IS NULL
                               AND (to_jsonb(NEW) - 'previous_story_id') = (to_jsonb(OLD) - 'previous_story_id') THEN RETURN NEW; END IF;
                        END IF;
                        RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
                    END $$
                    """);
            sql.execute("""
                    CREATE OR REPLACE FUNCTION story_guard_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_OP = 'DELETE' AND data_retention_row_allowed(TG_TABLE_NAME, OLD.id::text) THEN RETURN OLD; END IF;
                        RAISE EXCEPTION 'Story snapshots are immutable';
                    END $$
                    """);
            sql.execute("""
                    CREATE OR REPLACE FUNCTION story_guard_pair_decision() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_OP = 'DELETE' AND (data_retention_row_allowed(TG_TABLE_NAME, OLD.id::text)
                            OR story_retention_delete_allowed(OLD.snapshot_id)) THEN RETURN OLD; END IF;
                        RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
                    END $$
                    """);
            sql.execute("""
                    CREATE OR REPLACE FUNCTION story_guard_snapshot_member() RETURNS trigger LANGUAGE plpgsql AS $$
                    DECLARE affected_snapshot_id BIGINT;
                    BEGIN
                        affected_snapshot_id := CASE WHEN TG_OP = 'DELETE' THEN OLD.snapshot_id ELSE NEW.snapshot_id END;
                        IF TG_OP = 'DELETE' AND (data_retention_row_allowed('story_article_inputs', OLD.article_input_id::text)
                            OR data_retention_row_allowed(TG_TABLE_NAME,
                            OLD.snapshot_id::text || ':' || OLD.article_input_id::text)
                            OR story_retention_delete_allowed(affected_snapshot_id)) THEN RETURN OLD; END IF;
                        IF EXISTS (SELECT 1 FROM story_processing_runs WHERE snapshot_id = affected_snapshot_id) THEN
                            RAISE EXCEPTION 'Snapshot members are immutable after the first run';
                        END IF;
                        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
                    END $$
                    """);
            sql.execute("""
                    CREATE OR REPLACE FUNCTION story_guard_membership_history() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_OP = 'DELETE' THEN
                            IF data_retention_row_allowed(TG_TABLE_NAME, OLD.id::text) THEN RETURN OLD; END IF;
                            RAISE EXCEPTION 'Story memberships cannot be deleted';
                        END IF;
                        IF OLD.current_marker = 1 AND NEW.current_marker IS NULL
                            AND OLD.valid_to_run_id IS NULL AND NEW.valid_to_run_id IS NOT NULL
                            AND OLD.ended_at IS NULL AND NEW.ended_at IS NOT NULL
                            AND (to_jsonb(NEW) - 'current_marker' - 'valid_to_run_id' - 'ended_at')
                                IS NOT DISTINCT FROM (to_jsonb(OLD) - 'current_marker' - 'valid_to_run_id' - 'ended_at') THEN RETURN NEW; END IF;
                        RAISE EXCEPTION 'Story memberships may only transition from current to historical';
                    END $$
                    """);
            sql.execute("""
                    CREATE OR REPLACE FUNCTION story_guard_complete_article_set() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_OP = 'DELETE' AND data_retention_row_allowed(TG_TABLE_NAME, OLD.snapshot_id::text) THEN RETURN OLD; END IF;
                        IF OLD.article_ids IS NOT NULL THEN RAISE EXCEPTION 'Completed snapshot article sets are immutable'; END IF;
                        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
                    END $$
                    """);
        }
    }
}
