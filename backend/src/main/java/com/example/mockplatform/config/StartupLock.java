package com.example.mockplatform.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;

/**
 * Serializes startup migrations/seeding when several instances share one PostgreSQL or MySQL
 * database.
 *
 * <p>H2 and SQLite are single-process runtimes, so this is a no-op there. The lock is held on a
 * dedicated JDBC connection for the whole action: PostgreSQL advisory locks and MySQL named locks
 * are both connection-scoped, so using a pooled {@code JdbcTemplate} per statement would release
 * the lock immediately.</p>
 */
@Slf4j
@Component
public class StartupLock {

    /** Stable key shared by every mock-platform instance. Do not change without a migration plan. */
    private static final long POSTGRES_KEY = 0x4D4F434B504C4154L; // "MOCKPLAT"
    private static final String MYSQL_KEY = "mock-platform-startup-v1";
    private static final int MYSQL_LOCK_TIMEOUT_SECONDS = 120;

    private final DataSource dataSource;
    private final boolean postgres;
    private final boolean mysql;

    public StartupLock(DataSource dataSource, Environment environment) {
        this.dataSource = dataSource;
        String url = environment.getProperty("spring.datasource.url", "");
        String driver = environment.getProperty("spring.datasource.driver-class-name", "");
        String normalizedUrl = url == null ? "" : url.toLowerCase(Locale.ROOT);
        String normalizedDriver = driver == null ? "" : driver.toLowerCase(Locale.ROOT);
        this.postgres = normalizedUrl.startsWith("jdbc:postgresql:")
                || normalizedDriver.contains("postgresql");
        this.mysql = normalizedUrl.startsWith("jdbc:mysql:")
                || normalizedDriver.contains("mysql");
    }

    /**
     * Runs {@code action} while holding the shared startup lock. If the database does not need a
     * cross-process lock, the action runs directly.
     */
    public void withLock(String phase, Runnable action) {
        if (!postgres && !mysql) {
            action.run();
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            acquire(connection, phase);
            try {
                action.run();
            } finally {
                release(connection, phase);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not acquire startup lock for " + phase, e);
        }
    }

    private void acquire(Connection connection, String phase) throws SQLException {
        log.info("Waiting for startup lock '{}'", phase);
        if (postgres) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT pg_advisory_lock(?)")) {
                statement.setLong(1, POSTGRES_KEY);
                statement.execute();
            }
        } else {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT GET_LOCK(?, ?)")) {
                statement.setString(1, MYSQL_KEY);
                statement.setInt(2, MYSQL_LOCK_TIMEOUT_SECONDS);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new SQLException("MySQL GET_LOCK(" + MYSQL_KEY + ") timed out");
                    }
                }
            }
        }
        log.info("Acquired startup lock '{}'", phase);
    }

    private void release(Connection connection, String phase) {
        try {
            if (postgres) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT pg_advisory_unlock(?)")) {
                    statement.setLong(1, POSTGRES_KEY);
                    statement.execute();
                }
            } else {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT RELEASE_LOCK(?)")) {
                    statement.setString(1, MYSQL_KEY);
                    statement.execute();
                }
            }
            log.info("Released startup lock '{}'", phase);
        } catch (SQLException | RuntimeException e) {
            // A dropped connection releases the lock server-side; never hide the startup result.
            log.warn("Could not explicitly release startup lock '{}': {}", phase, e.getMessage());
        }
    }
}
