package com.example.globalnewsenginev1.statistics;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.example.globalnewsenginev1.statistics.StatisticsReport.Metric;

/** Slow or unavailable measurements never execute on the HTTP statistics transaction. */
@Component
public class OperationsStatisticsSampler {
    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;
    private final ObjectMapper json;
    private final CleanupStatistics cleanup;
    private final RetentionWindow clock;
    private final String diskPath;
    private final String visibleVersion;
    private volatile OperationsStatistics latest = new OperationsStatistics(null, null,
            "Noch keine Betriebsmessung vorhanden.", true, List.of(), List.of(), List.of());

    public OperationsStatisticsSampler(JdbcTemplate jdbc, PlatformTransactionManager transactions, ObjectMapper json,
                                       CleanupStatistics cleanup, RetentionWindow clock,
                                       @Value("${statistics.database-disk-path:}") String diskPath,
                                       @Value("${stories.visible-version}") String visibleVersion) {
        this.jdbc = new JdbcTemplate(jdbc.getDataSource());
        this.jdbc.setQueryTimeout(2);
        this.transactions = transactions;
        this.json = json;
        this.cleanup = cleanup;
        this.clock = clock;
        this.diskPath = diskPath;
        this.visibleVersion = visibleVersion;
    }

    public OperationsStatistics report(Instant now) {
        OperationsStatistics report = latest;
        Instant cutoff = now.minus(RetentionWindow.PERIOD);
        if (report.measuredAt() != null && report.measuredAt().isBefore(cutoff)) {
            return new OperationsStatistics(null, report.lastAttemptAt(),
                    "Kein Betriebsmessstand innerhalb der letzten sieben Tage verfügbar.",
                    true, List.of(), List.of(), List.of());
        }
        return new OperationsStatistics(report.measuredAt(), report.lastAttemptAt(), report.unavailableReason(),
                report.stale() || report.measuredAt() == null || report.measuredAt().isBefore(now.minus(Duration.ofMinutes(15))),
                report.metrics(), report.storageHistory().stream().filter(row -> !row.measuredAt().isBefore(cutoff)).toList(),
                report.cleanups());
    }

    @Scheduled(scheduler = "statisticsScheduler", initialDelayString = "${statistics.initial-delay:PT5S}",
            fixedDelayString = "${statistics.poll-interval:PT5M}")
    public void sample() {
        Instant now = clock.now();
        List<Metric> metrics = new ArrayList<>();
        storage(metrics, now);
        disk(metrics, now);
        freshness(metrics, now);
        Snapshot snapshot = new Snapshot(now, visibleVersion, List.copyOf(metrics), cleanup.collect(now));
        try {
            String payload = json.writeValueAsString(snapshot);
            transaction(false, () -> {
                jdbc.update("DELETE FROM statistics_samples WHERE measured_at < ?", Timestamp.from(now.minus(RetentionWindow.PERIOD)));
                jdbc.update("""
                        INSERT INTO statistics_samples(measured_at,database_bytes,disk_total_bytes,disk_used_bytes,disk_available_bytes,report)
                        VALUES (?,?,?,?,?,?) ON CONFLICT (measured_at) DO UPDATE SET report = EXCLUDED.report,
                        database_bytes = EXCLUDED.database_bytes, disk_total_bytes = EXCLUDED.disk_total_bytes,
                        disk_used_bytes = EXCLUDED.disk_used_bytes, disk_available_bytes = EXCLUDED.disk_available_bytes
                        """, Timestamp.from(now), bytes(metrics, "databaseBytes"), bytes(metrics, "diskTotalBytes"),
                        bytes(metrics, "diskUsedBytes"), bytes(metrics, "diskAvailableBytes"), payload);
                return null;
            });
            latest = new OperationsStatistics(now, now, null, false, snapshot.metrics(), history(now), snapshot.cleanups());
        } catch (Exception exception) {
            // Rehydrate persisted data after a restart even if the current measurement cannot be stored.
            try {
                Snapshot previous = transaction(true, () -> jdbc.query("""
                        SELECT report FROM statistics_samples WHERE measured_at >= ? ORDER BY measured_at DESC LIMIT 1
                        """, (rs, row) -> json.readValue(rs.getString(1), Snapshot.class),
                        Timestamp.from(now.minus(RetentionWindow.PERIOD))).stream().findFirst().orElse(null));
                if (previous != null && visibleVersion.equals(previous.visibleVersion())) latest = new OperationsStatistics(previous.measuredAt(), now, null, false,
                        previous.metrics(), history(now), previous.cleanups());
            } catch (Exception ignored) { /* Keep the last in-memory report if persistence is unavailable. */ }
            OperationsStatistics previous = latest;
            latest = new OperationsStatistics(previous.measuredAt(), now,
                    "Betriebsmessung konnte nicht gespeichert oder geladen werden (" + exception.getClass().getSimpleName() + ").",
                    true, previous.metrics(), previous.storageHistory(), previous.cleanups());
        }
    }

    private List<OperationsStatistics.StorageSample> history(Instant now) {
        return transaction(true, () -> jdbc.query("""
                SELECT measured_at,database_bytes,disk_total_bytes,disk_used_bytes,disk_available_bytes
                FROM statistics_samples WHERE measured_at >= ? AND measured_at <= ? ORDER BY measured_at
                """, (rs, row) -> new OperationsStatistics.StorageSample(rs.getTimestamp(1).toInstant(),
                rs.getObject(2, Long.class), rs.getObject(3, Long.class), rs.getObject(4, Long.class), rs.getObject(5, Long.class)),
                Timestamp.from(now.minus(RetentionWindow.PERIOD)), Timestamp.from(now)));
    }

    private void storage(List<Metric> metrics, Instant now) {
        Map<String, Object> values = Map.of();
        String missing = null;
        try {
            values = transaction(true, () -> jdbc.queryForMap("""
                    WITH relations AS (
                        SELECT c.relname, pg_total_relation_size(c.oid) AS total,
                               pg_indexes_size(c.oid) + CASE WHEN c.reltoastrelid = 0 THEN 0
                                   ELSE pg_indexes_size(c.reltoastrelid) END AS indexes
                        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE c.relkind IN ('r','m') AND n.nspname NOT IN ('pg_catalog','information_schema')
                            AND n.nspname NOT LIKE 'pg_toast%' AND n.nspname NOT LIKE 'pg_temp%'
                    ), categories AS (
                        SELECT *, CASE WHEN relname LIKE 'gdelt\\_%' ESCAPE '\\' THEN 'gdelt'
                            WHEN relname IN ('articles','story_article_inputs') OR relname LIKE 'article\\_%' ESCAPE '\\' THEN 'article'
                            WHEN relname LIKE 'story_embedding\\_%' ESCAPE '\\' THEN 'embedding'
                            WHEN relname LIKE 'stor%' THEN 'story' ELSE 'other' END AS category
                        FROM relations
                    )
                    SELECT pg_database_size(current_database()) AS database,
                        COALESCE(SUM(total - indexes),0) AS data, COALESCE(SUM(indexes),0) AS indexes,
                        COALESCE(SUM(total),0) AS relations,
                        COALESCE(SUM(CASE WHEN category='gdelt' THEN total ELSE 0 END),0) AS gdelt,
                        COALESCE(SUM(CASE WHEN category='article' THEN total ELSE 0 END),0) AS article,
                        COALESCE(SUM(CASE WHEN category='embedding' THEN total ELSE 0 END),0) AS embedding,
                        COALESCE(SUM(CASE WHEN category='story' THEN total ELSE 0 END),0) AS story
                    FROM categories
                    """));
        } catch (Exception exception) {
            missing = "PostgreSQL-Speichergrößen nicht verfügbar (" + exception.getClass().getSimpleName() + ").";
        }
        metric(metrics,"databaseBytes","Datenbank insgesamt",number(values,"database"),"Bytes","storage",now,null,
                "Physische Größe der verbundenen Datenbank; alle Schemas, einschließlich Systemdaten. Größen sind Näherungswerte während paralleler Änderungen.",missing);
        metric(metrics,"databaseDataBytes","Tabellendaten einschließlich TOAST",number(values,"data"),"Bytes","storage",now,null,
                "Nutzertabellen aller Schemas einschließlich ausgelagerter Werte und Nebenstrukturen; ohne Tabellen- und TOAST-Indizes.",missing);
        metric(metrics,"databaseIndexBytes","Indizes",number(values,"indexes"),"Bytes","storage",now,null,
                "Tabellen- und TOAST-Indizes der Nutzertabellen aller Schemas; nicht zusätzlich zu den Datenkategorien addieren.",missing);
        metric(metrics,"databaseOtherBytes","Datenbank-Rest",difference(values,"database","relations"),"Bytes","storage",now,null,
                "Datenbankgröße abzüglich Nutzertabellen und deren Indizes, etwa Systemkataloge und sonstige Dateien. Bei parallelen Größenänderungen gegebenenfalls unbekannt.",missing);
        for (String[] category : new String[][]{{"gdelt","GDELT-Roh- und Fachdaten"},{"article","Artikel und Artikel-Inputs"},
                {"embedding","Embeddings"},{"story","Stories und Snapshots"}}) {
            metric(metrics,category[0]+"Bytes",category[1],number(values,category[0]),"Bytes","storage",now,null,
                    "Physischer Platzbedarf dieser Datenkategorie einschließlich TOAST und Indizes; alle Clustering-Versionen und Schemas. Tabellen werden genau einer Kategorie zugeordnet.",missing);
        }
        metric(metrics,"otherCategoryBytes","Weitere Daten und Datenbank-Rest",
                difference(values,"database","gdelt","article","embedding","story"),"Bytes","storage",now,null,
                "Rest der Datenbank außerhalb der vier fachlichen Kategorien; enthält unter anderem Betriebsstatistik und Systemdaten.",missing);
    }

    private void disk(List<Metric> metrics, Instant now) {
        Double total = null, used = null, available = null, percent = null;
        String missing = null;
        try {
            if (diskPath.isBlank()) throw new IllegalStateException("Kein Datenbank-Datenträger-Messpfad konfiguriert.");
            Path path = Path.of(diskPath);
            if (!Files.isDirectory(path)) throw new IllegalStateException("Datenbank-Datenträger-Messpfad ist nicht erreichbar.");
            var store = Files.getFileStore(path);
            total = (double) store.getTotalSpace();
            used = total - store.getUnallocatedSpace();
            available = (double) store.getUsableSpace();
            if (total <= 0 || used < 0 || available < 0) throw new IllegalStateException("Ungültige Datenträgergrößen.");
            percent = used * 100 / total;
        } catch (Exception exception) {
            total = used = available = percent = null;
            missing = "Datenbank-Datenträger nicht messbar; Messpfad muss ausdrücklich auf denselben Datenträger wie PostgreSQL zeigen.";
        }
        String definition = "Dateisystem des ausdrücklich konfigurierten Datenbank-Messpfads; umfasst auch andere Dateien. Verfügbar ist der für den Messprozess nutzbare Platz; reservierter Platz kann abweichen. Kein Rückschluss aus gelöschten Zeilen.";
        metric(metrics,"diskTotalBytes","Datenträger gesamt",total,"Bytes","storage",now,null,definition,missing);
        metric(metrics,"diskUsedBytes","Datenträger belegt",used,"Bytes","storage",now,null,definition,missing);
        metric(metrics,"diskAvailableBytes","Datenträger verfügbar",available,"Bytes","storage",now,null,definition,missing);
        metric(metrics,"diskUsedPercent","Datenträgerauslastung",percent,"%","storage",now,null,definition,missing);
    }

    private void freshness(List<Metric> metrics, Instant now) {
        for (String kind : List.of("Import","Story")) {
            Instant completed = null;
            String missing = null;
            try {
                completed = transaction(true, () -> {
                    Timestamp timestamp = kind.equals("Import") ? jdbc.queryForObject("""
                            SELECT MAX(completed_at) FROM gdelt_import_files WHERE status='COMPLETED' AND completed_at <= ?
                            """, Timestamp.class, Timestamp.from(now)) : jdbc.queryForObject("""
                            SELECT MAX(run.completed_at) FROM story_processing_runs run
                            JOIN story_clustering_versions version ON version.id=run.clustering_version_id
                            WHERE run.status='SUCCEEDED' AND version.status='ACTIVE' AND version.version_key=? AND run.completed_at <= ?
                            """, Timestamp.class, visibleVersion, Timestamp.from(now));
                    return timestamp == null ? null : timestamp.toInstant();
                });
                if (completed == null) missing = "Kein erfolgreicher Lauf im vorhandenen Datenbestand; bei Stories muss die sichtbare Version ACTIVE sein.";
            } catch (Exception exception) {
                missing = "Aktualität konnte nicht gemessen werden (" + exception.getClass().getSimpleName() + ").";
            }
            metric(metrics,"last"+kind+"Age",kind.equals("Import") ? "Letzter erfolgreicher Import" : "Letzter erfolgreicher Story-Lauf",
                    completed == null ? null : Duration.between(completed,now).toMillis()/1000.0,"Sekunden","freshness",now,completed,
                    "Alter des letzten erfolgreich abgeschlossenen Laufs zum Messzeitpunkt; unabhängig vom gewählten Statistikzeitraum. "
                            + (kind.equals("Story") ? "Nur konfigurierte sichtbare ACTIVE-Version." : "Alle GDELT-Dateitypen."),missing);
        }
    }

    private <T> T transaction(boolean readOnly, Supplier<T> work) {
        var transaction = new TransactionTemplate(transactions);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setReadOnly(readOnly);
        transaction.setTimeout(2);
        return transaction.execute(status -> work.get());
    }

    private static Double number(Map<String,Object> values, String name) {
        Number value = (Number) values.get(name);
        return value == null ? null : value.doubleValue();
    }

    private static Double difference(Map<String,Object> values, String total, String... parts) {
        Double result = number(values,total);
        if (result == null) return null;
        for (String part : parts) result -= number(values,part);
        return result < 0 ? null : result;
    }

    private static Long bytes(List<Metric> metrics, String id) {
        return metrics.stream().filter(metric -> metric.id().equals(id)).findFirst()
                .map(Metric::value).map(Double::longValue).orElse(null);
    }

    private static void metric(List<Metric> metrics, String id, String label, Double value, String unit,
                               String group, Instant now, Instant from, String definition, String missing) {
        metrics.add(new Metric(id,group,label,value,unit,"INVENTORY",definition,from,now,
                value == null ? (missing == null ? "Keine konsistente Größenmessung vorhanden." : missing) : null));
    }

    public record Snapshot(Instant measuredAt, String visibleVersion, List<Metric> metrics,
                           List<CleanupStatistics.CleanupStatus> cleanups) {}
}
