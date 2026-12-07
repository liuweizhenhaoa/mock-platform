package com.example.mockplatform.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Small idempotent widenings that Hibernate's {@code ddl-auto=update} does not apply.
 */
@Slf4j
@Component
@Order(0)
public class SchemaMigrations implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    public SchemaMigrations(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        // Unknown-project HTTP misses are recorded with project_id = null. Older databases were
        // created with NOT NULL, which Hibernate does not relax during schema update.
        try {
            jdbcTemplate.execute("ALTER TABLE invocation_logs ALTER COLUMN project_id SET NULL");
            log.info("invocation_logs.project_id is nullable (unknown-project diagnostics enabled)");
        } catch (RuntimeException e) {
            log.debug("invocation_logs.project_id already nullable or unsupported syntax: {}", e.getMessage());
        }

        // P0-4 adds these columns through ddl-auto=update. Normalize pre-existing rules.
        try {
            int updated = jdbcTemplate.update(
                    "UPDATE mock_http_rules SET body_match_type = 'NONE' WHERE body_match_type IS NULL OR body_match_type = ''");
            if (updated > 0) {
                log.info("Normalized {} legacy HTTP rules to bodyMatchType=NONE", updated);
            }
        } catch (RuntimeException e) {
            log.debug("mock_http_rules body_match_type backfill skipped: {}", e.getMessage());
        }
    }
}
