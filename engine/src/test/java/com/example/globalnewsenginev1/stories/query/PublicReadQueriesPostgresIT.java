package com.example.globalnewsenginev1.stories.query;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.TransactionTimedOutException;

import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PublicReadQueriesPostgresIT {
    private HikariDataSource pool;
    private JdbcTemplate shared;
    private int backend;

    @BeforeEach
    void setUp() {
        String url = System.getProperty("it.postgres.jdbc-url", "jdbc:postgresql://localhost:5432/gne");
        assertThat(url).matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/[a-zA-Z0-9_]+(?:\\?.*)?");
        var probe = new PGSimpleDataSource();
        probe.setURL(url);
        probe.setUser(System.getProperty("it.postgres.username", "gne"));
        probe.setPassword(System.getProperty("it.postgres.password", "gne"));
        probe.setConnectTimeout(2);
        try (var ignored = probe.getConnection()) {
            // Dedicated local database only; these tests create no tables or persistent settings.
        } catch (SQLException unavailable) {
            assumeTrue(false, "Dedicated local PostgreSQL must be explicitly available");
        }
        pool = new HikariDataSource();
        pool.setJdbcUrl(url);
        pool.setUsername(probe.getUser());
        pool.setPassword(System.getProperty("it.postgres.password", "gne"));
        pool.setPoolName("public-read-test-" + UUID.randomUUID());
        pool.setMaximumPoolSize(1);
        pool.setMinimumIdle(1);
        pool.setConnectionTimeout(1500);
        pool.setConnectionInitSql("SET statement_timeout = '37s'");
        shared = new JdbcTemplate(pool);
        backend = shared.queryForObject("SELECT pg_backend_pid()", Integer.class);
    }

    @AfterEach
    void tearDown() {
        if (pool != null) pool.close();
    }

    @Test
    void commitsOnTheBoundConnectionAndRestoresThePoolDefaults() {
        var reads = reads(Duration.ofMillis(150));
        reads.read(() -> {
            assertThat(reads.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(backend);
            assertThat(reads.jdbc().queryForObject("SHOW statement_timeout", String.class)).isEqualTo("150ms");
            assertThat(reads.jdbc().queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
            assertThat(reads.jdbc().queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("repeatable read");
            return reads.jdbc().queryForObject("SELECT 42", Integer.class);
        });
        assertPoolDefaults();
    }

    @Test
    void rollsBackSqlErrorsAndRestoresTheSamePhysicalConnection() {
        var reads = reads(Duration.ofMillis(150));
        assertThatThrownBy(() -> reads.read(() -> reads.jdbc().queryForObject("SELECT 1 / 0", Integer.class)))
                .isInstanceOf(DataAccessException.class);
        assertPoolDefaults();
    }

    @Test
    void serverStatementTimeoutCancelsEvenBeforeTheLongerJdbcTimer() {
        var reads = reads(Duration.ofMillis(150));
        assertThat(reads.jdbc().getQueryTimeout()).isEqualTo(1);
        Throwable error = catchThrowable(() -> reads.read(() -> {
            reads.jdbc().execute("SELECT pg_sleep(2)");
            return null;
        }));
        assertThat(error).isInstanceOf(DataAccessException.class);
        Throwable root = error;
        while (root.getCause() != null) root = root.getCause();
        assertThat(root).isInstanceOf(SQLException.class);
        assertThat(((SQLException) root).getSQLState()).isEqualTo("57014");
        assertThat(root.getMessage()).contains("statement timeout");
        assertPoolDefaults();
    }

    @Test
    void usesTheSameConnectionWithTheApplicationsJpaTransactionManager() {
        var factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(pool);
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setPackagesToScan("com.example.globalnewsenginev1.stories.query");
        factory.setJpaPropertyMap(java.util.Map.of("hibernate.hbm2ddl.auto", "none"));
        factory.afterPropertiesSet();
        try {
            var reads = new PublicReadQueries(shared, new JpaTransactionManager(factory.getObject()), Duration.ofMillis(150));
            reads.read(() -> {
                assertThat(reads.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(backend);
                assertThat(reads.jdbc().queryForObject("SHOW statement_timeout", String.class)).isEqualTo("150ms");
                assertThat(reads.jdbc().queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
                return reads.jdbc().queryForObject("SHOW transaction_isolation", String.class);
            });
            assertPoolDefaults();
            assertThatThrownBy(() -> reads.read(() -> reads.jdbc().queryForObject("SELECT 1 / 0", Integer.class)))
                    .isInstanceOf(DataAccessException.class);
            assertPoolDefaults();
        } finally {
            factory.destroy();
        }
    }

    @Test
    void totalJdbcDeadlinePreventsTheNextStatementAfterTheBudgetExpires() {
        var reads = reads(Duration.ofSeconds(1));
        assertThatThrownBy(() -> reads.read(() -> {
            assertThat(reads.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(backend);
            try {
                Thread.sleep(1100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return reads.jdbc().queryForObject("SELECT 1", Integer.class);
        })).isInstanceOf(TransactionTimedOutException.class);
        assertPoolDefaults();
    }

    private PublicReadQueries reads(Duration timeout) {
        return new PublicReadQueries(shared, new DataSourceTransactionManager(pool), timeout);
    }

    private void assertPoolDefaults() {
        assertThat(shared.queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(backend);
        assertThat(shared.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("37s");
        assertThat(shared.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("off");
        assertThat(shared.getQueryTimeout()).isEqualTo(-1);
        shared.execute((ConnectionCallback<Void>) connection -> {
            assertThat(connection.getAutoCommit()).isTrue();
            assertThat(connection.isReadOnly()).isFalse();
            assertThat(connection.getTransactionIsolation()).isEqualTo(java.sql.Connection.TRANSACTION_READ_COMMITTED);
            return null;
        });
    }
}
