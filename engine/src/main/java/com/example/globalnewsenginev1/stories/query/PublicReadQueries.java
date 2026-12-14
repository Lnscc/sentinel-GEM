package com.example.globalnewsenginev1.stories.query;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.function.Supplier;

/** Request-local read deadlines; pooled connections and background reads keep their defaults. */
@Component
final class PublicReadQueries {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final long milliseconds;
    private final int seconds;

    PublicReadQueries(JdbcTemplate source) {
        this(source, new DataSourceTransactionManager(source.getDataSource()), Duration.ofSeconds(10));
    }

    @Autowired
    PublicReadQueries(JdbcTemplate source, PlatformTransactionManager manager,
                      @Value("${stories.query.timeout:PT10S}") Duration timeout) {
        // PostgreSQL stores statement_timeout as a signed integer number of milliseconds.
        if (timeout.isNegative() || timeout.isZero()
                || timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("Read timeout must be positive and no greater than 2147483647ms");
        }
        milliseconds = Math.max(1, timeout.toMillis());
        seconds = Math.toIntExact(timeout.getSeconds() + (timeout.getNano() == 0 ? 0 : 1));
        jdbc = new JdbcTemplate(source.getDataSource());
        // Cursor fetches must not outlive the statement's JDBC deadline.
        jdbc.setFetchSize(0);
        jdbc.setMaxRows(source.getMaxRows());
        jdbc.setExceptionTranslator(source.getExceptionTranslator());
        jdbc.setQueryTimeout(seconds);
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.setReadOnly(true);
        transaction.setTimeout(seconds);
    }

    JdbcTemplate jdbc() {
        return jdbc;
    }

    <T> T read(Supplier<T> operation) {
        return transaction.execute(status -> {
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                if ("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
                    try (var setting = connection.createStatement()) {
                        setting.setQueryTimeout(seconds);
                        setting.execute("SET LOCAL statement_timeout = '" + milliseconds + "ms'");
                    }
                }
                return null;
            });
            // SET LOCAL resets on both commit and rollback, including a server-side timeout.
            return operation.get();
        });
    }
}
