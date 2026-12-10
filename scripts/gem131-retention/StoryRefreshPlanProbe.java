import com.example.globalnewsenginev1.stories.retention.DataRetentionService;
import com.example.globalnewsenginev1.stories.snapshot.StoryLocationMaterializer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.Map;

/** Local diagnostic: explain the real story refresh after its preceding cleanup work, then roll back. */
public final class StoryRefreshPlanProbe {
    private static final String DATABASE = "gem131_test_20261206";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final class IntentionalRollback extends RuntimeException { }

    private static final class ExplainJdbc extends JdbcTemplate {
        ExplainJdbc(DataSource source) { super(source); }

        @Override
        public int update(String sql, Object... args) {
            if (sql.replaceAll("\\s+", " ").stripLeading()
                    .startsWith("UPDATE stories story SET representative_article_ref")) {
                execute("SET LOCAL statement_timeout = '45s'");
                long started = System.nanoTime();
                try {
                    var plan = queryForList("EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) " + sql, String.class, args);
                    emit(Map.of("phase", "story-refresh-plan", "planLines", plan,
                            "seconds", (System.nanoTime() - started) / 1e9,
                            "intentionalRollback", true));
                } catch (QueryTimeoutException | CannotAcquireLockException | TransactionTimedOutException timeout) {
                    emit(Map.of("phase", "story-refresh-plan-timeout", "seconds", (System.nanoTime() - started) / 1e9,
                            "type", timeout.getClass().getSimpleName()));
                    throw timeout;
                }
                // EXPLAIN ANALYZE executes the UPDATE. Do not execute it twice or continue cleanup.
                throw new IntentionalRollback();
            }
            return super.update(sql, args);
        }
    }

    public static void main(String[] args) {
        if (args.length != 0) throw new IllegalArgumentException("No database or time overrides accepted");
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
                    service.clean(Instant.parse("2026-12-09T00:00:00Z"));
                } finally {
                    status.setRollbackOnly();
                }
            });
        } catch (IntentionalRollback expected) {
            emit(Map.of("phase", "story-refresh-plan-rolled-back", "committed", false));
            return;
        } catch (RuntimeException failure) {
            emit(Map.of("phase", "story-refresh-plan-failed", "committed", false,
                    "type", failure.getClass().getSimpleName()));
            System.exit(2);
            return;
        }
        emit(Map.of("phase", "story-refresh-plan-hook-not-reached", "committed", false));
        System.exit(2);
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
