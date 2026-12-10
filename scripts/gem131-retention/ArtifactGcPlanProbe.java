import com.example.globalnewsenginev1.stories.retention.DataRetentionService;
import com.example.globalnewsenginev1.stories.snapshot.StoryLocationMaterializer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.Map;

/** Disposable-copy diagnostic: explain the real artifact candidate INSERT, then roll back all work. */
public final class ArtifactGcPlanProbe {
    private static final String DATABASE = "gem131_test_20261206";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class IntentionalRollback extends RuntimeException { }

    private static final class ExplainJdbc extends JdbcTemplate {
        ExplainJdbc(DataSource source) { super(source); }

        @Override
        public int update(String sql, Object... args) {
            if (sql.stripLeading().startsWith("INSERT INTO data_retention_scope")
                    && sql.contains("'story_embedding_artifacts'")) {
                execute("SET LOCAL statement_timeout = '50s'");
                long started = System.nanoTime();
                var plan = queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, String.class, args);
                emit(Map.of("phase", "artifact-gc-plan", "planLines", plan,
                        "seconds", (System.nanoTime() - started) / 1e9,
                        "intentionalRollback", true));
                // EXPLAIN ANALYZE executes the INSERT. Never continue to the artifact DELETE.
                throw new IntentionalRollback();
            }
            return super.update(sql, args);
        }
    }

    public static void main(String[] args) {
        if (args.length != 0) throw new IllegalArgumentException("This diagnostic accepts no database or time overrides");
        var source = new PGSimpleDataSource();
        source.setURL("jdbc:postgresql://127.0.0.1:5432/" + DATABASE);
        source.setUser("gne");
        source.setPassword("gem130-disposable-local");
        var jdbc = new ExplainJdbc(source);
        if (!DATABASE.equals(jdbc.queryForObject("SELECT current_database()", String.class)))
            throw new IllegalStateException("Wrong database");
        var manager = new DataSourceTransactionManager(source);
        var transaction = new TransactionTemplate(manager);
        transaction.setTimeout(60);
        var service = new DataRetentionService(jdbc, manager, new StoryLocationMaterializer(jdbc),
                1000, 5000, 1000);
        try {
            transaction.executeWithoutResult(status -> {
                try {
                    service.clean(Instant.parse("2026-12-06T21:45:00Z"));
                } finally {
                    // This also protects an early return before the diagnostic hook is reached.
                    status.setRollbackOnly();
                }
            });
        } catch (IntentionalRollback expected) {
            emit(Map.of("phase", "artifact-gc-plan-rolled-back", "committed", false));
            return;
        }
        throw new IllegalStateException("Artifact GC hook was not reached; diagnostic transaction rolled back");
    }

    private static void emit(Object value) {
        try {
            System.out.println(JSON.writeValueAsString(value));
            System.out.flush();
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not serialize diagnostic", failure);
        }
    }
}
