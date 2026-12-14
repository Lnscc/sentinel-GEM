package com.example.globalnewsenginev1.stories.query;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;

import static org.assertj.core.api.Assertions.*;

class PublicReadQueriesTests {
    private JdbcTemplate source() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:public-reads-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        return new JdbcTemplate(db);
    }

    @Test
    void rejectsMissingDatasourceBeforeAnyUnboundedReadCanRun() {
        assertThatIllegalArgumentException().isThrownBy(() -> new PublicReadQueries(new JdbcTemplate()));
    }

    @Test
    void runsConstructorBasedReadsInAReadOnlySnapshotWithoutChangingTheSharedTemplate() {
        var shared = source();
        int originalTimeout = shared.getQueryTimeout();
        var reads = new PublicReadQueries(shared);
        assertThat(reads.read(() -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
            assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    .isEqualTo(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
            return reads.jdbc().queryForObject("SELECT 42", Integer.class);
        })).isEqualTo(42);
        assertThat(shared.getQueryTimeout()).isEqualTo(originalTimeout);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(shared.queryForObject("SELECT 7", Integer.class)).isEqualTo(7);
    }

    @Test
    void rejectsBudgetsBeyondPostgresMillisecondsBeforeAnyOverflowingConversion() {
        var shared = source();
        var manager = new DataSourceTransactionManager(shared.getDataSource());
        var maximum = Duration.ofMillis(Integer.MAX_VALUE);
        assertThatNoException().isThrownBy(() -> new PublicReadQueries(shared, manager, maximum));
        for (Duration excessive : new Duration[]{maximum.plusMillis(1), maximum.plusNanos(1), Duration.ofSeconds(Long.MAX_VALUE)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new PublicReadQueries(shared, manager, excessive))
                    .withMessageContaining("2147483647ms");
        }
    }

    @Test
    void rejectsNonpositiveBudgetsAndRestoresTransactionStateAfterFailure() {
        var shared = source();
        var manager = new DataSourceTransactionManager(shared.getDataSource());
        assertThatIllegalArgumentException().isThrownBy(() -> new PublicReadQueries(shared, manager, Duration.ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> new PublicReadQueries(shared, manager, Duration.ofSeconds(-1)));
        var reads = new PublicReadQueries(shared);
        assertThatThrownBy(() -> reads.read(() -> { throw new IllegalStateException("read failed"); }))
                .isInstanceOf(IllegalStateException.class).hasMessage("read failed");
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(shared.queryForObject("SELECT 9", Integer.class)).isEqualTo(9);
    }
}
