package com.example.globalnewsenginev1.statistics;

import com.example.globalnewsenginev1.retention.CleanupRunRecorder;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Bounded background probes; never called from the statistics HTTP transaction. */
@Component
public class CleanupStatistics {
    public static final String DATA = CleanupRunRecorder.DATA;
    public static final String DATA_SIGNALS = "data-retention-signals";
    public static final String DATA_EMBEDDINGS = "data-retention-embeddings";
    public static final String PAYLOAD = CleanupRunRecorder.PAYLOAD;
    public static final String SNAPSHOT = CleanupRunRecorder.SNAPSHOT;
    private static final int CAP = 10_001;
    private static final String ARTICLE_ELIGIBLE = """
            NOT EXISTS (
                SELECT 1 FROM story_article_inputs input
                JOIN story_snapshot_members member ON member.article_input_id=input.id
                JOIN story_processing_runs run ON run.snapshot_id=member.snapshot_id
                WHERE input.article_id=article.id AND run.status IN ('PENDING','RUNNING')
                  AND run.started_at>=?) AND NOT EXISTS (
                SELECT 1 FROM story_article_inputs input
                JOIN story_embedding_attempts attempt ON attempt.embedding_artifact_id=input.embedding_artifact_id
                WHERE input.article_id=article.id AND attempt.status='PENDING' AND attempt.started_at>=?)
            """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final boolean dataEnabled;
    private final boolean payloadEnabled;
    private final boolean snapshotEnabled;
    private final Duration payloadPeriod;
    private final Duration snapshotAge;
    private final Duration snapshotLease;

    public CleanupStatistics(JdbcTemplate jdbc, PlatformTransactionManager manager,
            @Value("${data.retention.enabled:false}") boolean dataEnabled,
            @Value("${gdelt.retention.enabled:true}") boolean payloadEnabled,
            @Value("${stories.snapshots.retention.enabled:false}") boolean snapshotEnabled,
            @Value("${gdelt.retention.period:PT168H}") Duration payloadPeriod,
            @Value("${stories.snapshots.retention.minimum-age:PT30M}") Duration snapshotAge,
            @Value("${stories.snapshots.claim-timeout:PT30M}") Duration snapshotLease) {
        this.jdbc = new JdbcTemplate(jdbc.getDataSource());
        this.jdbc.setQueryTimeout(2);
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setReadOnly(true);
        this.transaction.setTimeout(2);
        this.dataEnabled = dataEnabled;
        this.payloadEnabled = payloadEnabled;
        this.snapshotEnabled = snapshotEnabled;
        this.payloadPeriod = payloadPeriod;
        this.snapshotAge = snapshotAge;
        this.snapshotLease = snapshotLease;
    }

    public List<CleanupStatus> collect(Instant now) {
        return List.of(
                collect(DATA, "Sieben-Tage-Bereinigung: Artikel", dataEnabled, now,
                        "Artikel älter als sieben Tage: bereinigungsfähige und durch laufende Story-/Embedding-Verarbeitung geschützte Artikel. Höchstens die 10.001 ältesten abgelaufenen Artikel; keine Gesamtzählung abhängiger Historien-, Roh- oder Fachdaten. Bei Begrenzung sind die Zahlen Untergrenzen. Letzter Erfolg bezeichnet einen fehlerfrei abgeschlossenen begrenzten Bereinigungslauf, keinen geleerten Rückstand.",
                        () -> articles(now)),
                collect(DATA_SIGNALS, "Sieben-Tage-Bereinigung: GDELT-Roh-/Fachdaten", dataEnabled, now,
                        "GDELT-Zeilen mit source_timestamp vor der Sieben-Tage-Grenze; höchstens 10.001 Zeilen je Roh-/Fachtabelle, bei Begrenzung Untergrenzen. Abgelaufene Rohdaten und Fachdaten ohne Artikel sind bereinigungsfähig. An Artikel gebundene Fachdaten sind nur bei abgelaufenem, nicht durch laufende Verarbeitung geschütztem Artikel bereinigungsfähig; sonst geschützt. Dies zählt Datensätze, keine Bytes. Weitere jüngere Fachdaten können zusammen mit abgelaufenen Artikeln gelöscht werden. Letzter Erfolg stammt vom gemeinsamen Sieben-Tage-Bereinigungslauf.",
                        () -> signals(now)),
                collect(DATA_EMBEDDINGS, "Sieben-Tage-Bereinigung: Embeddings", dataEnabled, now,
                        "Höchstens 10.001 Embedding-Artefakte mit created_at vor der Sieben-Tage-Grenze, nach ID geprüft; bei Begrenzung Untergrenzen. Bereinigungsfähig nur ohne Referenz aus Artikel-Inputs, Snapshot-Mitgliedschaften oder Paarentscheidungen und ohne PENDING-Provider-Versuch innerhalb der 30-Minuten-Schutzfrist. Andernfalls geschützt, bis die Referenzen oder Schutzfristen entfallen. Dies zählt Artefakte, keine Bytes. Letzter Erfolg stammt vom gemeinsamen Sieben-Tage-Bereinigungslauf.",
                        () -> embeddings(now)),
                collect(PAYLOAD, "GDELT-Payload-Bereinigung", payloadEnabled, now,
                        "Je Datensatztyp höchstens 10.001 Payloads mit kleinster ID. Bereinigungsfähig: vorhandene Fachzeile mit parsed_at bis zur konfigurierten Payload-Aufbewahrungsgrenze. Geschützt: Frist nicht erreicht oder Fachzeile fehlt. Bei Begrenzung sind die Zahlen Untergrenzen; die Sieben-Tage-Bereinigung kann Rohdaten unabhängig hiervon löschen.",
                        () -> payloads(now)),
                collect(SNAPSHOT, "Snapshot-Verdichtung", snapshotEnabled, now,
                        "Höchstens 10.001 älteste abgeschlossene inkrementelle Snapshot-Läufe vor der Mindestaltergrenze ohne abgeschlossene Verdichtung. Bereinigungsfähige Läufe erfüllen dieselben Schutzregeln wie die Verdichtung; geschützt sind insbesondere aktuelle Veröffentlichungen, Release-Belege und gemeinsam verwendete Snapshots. Bei Begrenzung sind die Zahlen Untergrenzen; keine Mitgliedschaftszeilen gezählt.",
                        () -> snapshots(now)));
    }

    private CleanupStatus collect(String id, String label, boolean enabled, Instant now,
                                  String definition, Supplier<Counts> probe) {
        Success success = lastSuccess(id.equals(DATA_SIGNALS) || id.equals(DATA_EMBEDDINGS) ? DATA : id);
        try {
            return transaction.execute(status -> {
                Counts counts = probe.get();
                return new CleanupStatus(id, label, enabled, now,
                        success.at(), counts.eligible(), counts.protectedRows(),
                        counts.capped(), definition, success.unavailableReason());
            });
        } catch (RuntimeException unavailable) {
            return new CleanupStatus(id, label, enabled, now, success.at(), null, null, false, definition,
                    "Bereinigungsmessung nicht verfügbar (" + unavailable.getClass().getSimpleName() + ")."
                            + (success.unavailableReason() == null ? "" : " " + success.unavailableReason()));
        }
    }

    private Success lastSuccess(String job) {
        try {
            return transaction.execute(status -> {
                List<Instant> times = jdbc.query("SELECT last_success_at FROM statistics_cleanup_runs WHERE job_key=?",
                        (rs,row) -> rs.getTimestamp(1).toInstant(),job);
                return new Success(times.isEmpty() ? null : times.getFirst(),null);
            });
        } catch (RuntimeException unavailable) {
            return new Success(null,"Letzter erfolgreicher Bereinigungslauf nicht ermittelbar ("
                    + unavailable.getClass().getSimpleName() + ").");
        }
    }

    private Counts articles(Instant now) {
        return counts(jdbc.queryForMap("""
                WITH candidates AS MATERIALIZED (
                    SELECT id FROM articles WHERE first_seen_at < ? ORDER BY first_seen_at,id LIMIT ?
                ), classified AS (
                    SELECT article.id, %s AS eligible
                    FROM candidates article
                )
                SELECT COUNT(*) AS examined, COUNT(CASE WHEN eligible THEN 1 END) AS eligible,
                       COUNT(CASE WHEN NOT eligible THEN 1 END) AS protected_rows FROM classified
                """.formatted(ARTICLE_ELIGIBLE), ts(now.minus(Duration.ofDays(7))), CAP,
                ts(now.minus(snapshotLease)), ts(now.minus(Duration.ofMinutes(30)))));
    }

    private Counts signals(Instant now) {
        Counts total = new Counts(0,0,false);
        for (String table : List.of("gdelt_event_payloads", "gdelt_mention_payloads", "gdelt_gkg_payloads")) {
            Counts raw = counts(jdbc.queryForMap("""
                    WITH candidates AS MATERIALIZED (
                        SELECT id FROM %s WHERE source_timestamp<? ORDER BY id LIMIT ?)
                    SELECT COUNT(*) AS examined,COUNT(*) AS eligible,0 AS protected_rows FROM candidates
                    """.formatted(table),ts(now.minus(Duration.ofDays(7))),CAP));
            total = total.plus(raw);
        }
        for (String table : List.of("gdelt_events", "gdelt_mentions", "gdelt_gkg")) {
            Counts domain = counts(jdbc.queryForMap("""
                    WITH candidates AS MATERIALIZED (
                        SELECT id,article_id FROM %s WHERE source_timestamp<? ORDER BY id LIMIT ?
                    ), classified AS (
                        SELECT source.id,(source.article_id IS NULL OR (article.first_seen_at<? AND %s)) AS eligible
                        FROM candidates source LEFT JOIN articles article ON article.id=source.article_id
                    )
                    SELECT COUNT(*) AS examined,COUNT(CASE WHEN eligible THEN 1 END) AS eligible,
                        COUNT(CASE WHEN NOT eligible THEN 1 END) AS protected_rows FROM classified
                    """.formatted(table,ARTICLE_ELIGIBLE),ts(now.minus(Duration.ofDays(7))),CAP,
                    ts(now.minus(Duration.ofDays(7))),ts(now.minus(snapshotLease)),ts(now.minus(Duration.ofMinutes(30)))));
            total = total.plus(domain);
        }
        return total;
    }

    private Counts embeddings(Instant now) {
        return counts(jdbc.queryForMap("""
                WITH candidates AS MATERIALIZED (
                    SELECT id FROM story_embedding_artifacts WHERE created_at<? ORDER BY id LIMIT ?
                ), classified AS (
                    SELECT artifact.id,NOT EXISTS (
                        SELECT 1 FROM story_article_inputs input WHERE input.embedding_artifact_id=artifact.id
                    ) AND NOT EXISTS (
                        SELECT 1 FROM story_snapshot_members member WHERE member.embedding_artifact_id=artifact.id
                    ) AND NOT EXISTS (
                        SELECT 1 FROM story_pair_decisions pair WHERE pair.left_embedding_artifact_id=artifact.id
                    ) AND NOT EXISTS (
                        SELECT 1 FROM story_pair_decisions pair WHERE pair.right_embedding_artifact_id=artifact.id
                    ) AND NOT EXISTS (
                        SELECT 1 FROM story_embedding_attempts attempt WHERE attempt.embedding_artifact_id=artifact.id
                            AND attempt.status='PENDING' AND attempt.started_at>=?
                    ) AS eligible FROM candidates artifact
                )
                SELECT COUNT(*) AS examined,COUNT(CASE WHEN eligible THEN 1 END) AS eligible,
                    COUNT(CASE WHEN NOT eligible THEN 1 END) AS protected_rows FROM classified
                """,ts(now.minus(Duration.ofDays(7))),CAP,ts(now.minus(Duration.ofMinutes(30)))));
    }

    private Counts payloads(Instant now) {
        long eligible = 0;
        long protectedRows = 0;
        boolean capped = false;
        for (String[] tables : List.of(new String[]{"gdelt_event_payloads", "gdelt_events"},
                new String[]{"gdelt_mention_payloads", "gdelt_mentions"}, new String[]{"gdelt_gkg_payloads", "gdelt_gkg"})) {
            Counts counts = counts(jdbc.queryForMap("""
                    WITH candidates AS MATERIALIZED (SELECT id FROM %s ORDER BY id LIMIT ?)
                    SELECT COUNT(*) AS examined,
                        COUNT(CASE WHEN domain_row.parsed_at<=? THEN 1 END) AS eligible,
                        COUNT(CASE WHEN domain_row.id IS NULL OR domain_row.parsed_at>? THEN 1 END) AS protected_rows
                    FROM candidates payload LEFT JOIN %s domain_row ON domain_row.id=payload.id
                    """.formatted(tables[0], tables[1]), CAP, ts(now.minus(payloadPeriod)), ts(now.minus(payloadPeriod))));
            eligible += counts.eligible();
            protectedRows += counts.protectedRows();
            capped |= counts.capped();
        }
        return new Counts(eligible, protectedRows, capped);
    }

    private Counts snapshots(Instant now) {
        return counts(jdbc.queryForMap("""
                WITH candidates AS MATERIALIZED (
                    SELECT run.*,snapshot.snapshot_watermark FROM story_processing_runs run
                    JOIN story_snapshots snapshot ON snapshot.id=run.snapshot_id
                    LEFT JOIN story_snapshot_retention archive ON archive.snapshot_id=run.snapshot_id
                    WHERE run.run_mode='INCREMENTAL' AND run.completed_at<? AND archive.completed_at IS NULL
                    ORDER BY snapshot.created_at,snapshot.id,run.id LIMIT ?
                ), classified AS (
                    SELECT run.id, NOT EXISTS (
                        SELECT 1 FROM story_processing_runs other WHERE other.snapshot_id=run.snapshot_id AND other.id<>run.id
                    ) AND (
                        (run.status='SUCCEEDED' AND EXISTS (
                            SELECT 1 FROM story_publish_commits commit WHERE commit.run_id=run.id
                            AND commit.id NOT IN (
                                SELECT recent.id FROM story_publish_commits recent
                                WHERE recent.clustering_version_id=run.clustering_version_id ORDER BY recent.id DESC LIMIT 3)
                            AND NOT EXISTS (
                                SELECT 1 FROM story_clustering_version_status_history history
                                CROSS JOIN LATERAL (
                                    SELECT basis.id FROM story_publish_commits basis
                                    WHERE basis.clustering_version_id=history.clustering_version_id AND basis.published_at<=history.changed_at
                                    ORDER BY basis.id DESC LIMIT 1
                                ) release
                                WHERE history.clustering_version_id=run.clustering_version_id
                                  AND history.previous_status IS NOT NULL AND release.id=commit.id)
                        )) OR (run.status IN ('FAILED','DISCARDED')
                            AND NOT EXISTS (SELECT 1 FROM story_publish_commits commit WHERE commit.run_id=run.id)
                            AND EXISTS (
                                SELECT 1 FROM story_publish_commits newer
                                JOIN story_processing_runs succeeded ON succeeded.id=newer.run_id
                                JOIN story_snapshots published ON published.id=newer.snapshot_id
                                WHERE newer.clustering_version_id=run.clustering_version_id AND succeeded.status='SUCCEEDED'
                                  AND published.snapshot_watermark>run.snapshot_watermark))
                    ) AS eligible FROM candidates run
                )
                SELECT COUNT(*) AS examined,COUNT(CASE WHEN eligible THEN 1 END) AS eligible,
                       COUNT(CASE WHEN NOT eligible THEN 1 END) AS protected_rows FROM classified
                """, ts(now.minus(snapshotAge)), CAP));
    }

    private static Counts counts(Map<String,Object> row) {
        return new Counts(((Number) row.get("eligible")).longValue(),
                ((Number) row.get("protected_rows")).longValue(), ((Number) row.get("examined")).longValue() >= CAP);
    }

    private static Timestamp ts(Instant value) { return Timestamp.from(value); }
    private record Success(Instant at,String unavailableReason) { }
    private record Counts(long eligible, long protectedRows, boolean capped) {
        Counts plus(Counts other) {
            return new Counts(eligible+other.eligible,protectedRows+other.protectedRows,capped||other.capped);
        }
    }

    public record CleanupStatus(String id, String label, boolean enabled, Instant measuredAt,
                                Instant lastSuccessAt, Long eligible, Long protectedRows, boolean capped,
                                String definition, String unavailableReason) { }
}
