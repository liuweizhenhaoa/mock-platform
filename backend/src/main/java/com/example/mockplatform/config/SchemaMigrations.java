package com.example.mockplatform.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Small idempotent widenings that Hibernate's {@code ddl-auto=update} does not apply.
 */
@Slf4j
@Component
@Order(0)
public class SchemaMigrations implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;
    private final boolean sqlite;

    public SchemaMigrations(JdbcTemplate jdbcTemplate, Environment environment) {
        this.jdbcTemplate = jdbcTemplate;
        this.sqlite = isSqlite(environment.getProperty("spring.datasource.url", ""),
                environment.getProperty("spring.datasource.driver-class-name", ""));
    }

    @Override
    public void run(ApplicationArguments args) {
        // Unknown-project HTTP misses are recorded with project_id = null. Older databases were
        // created with NOT NULL, which Hibernate does not relax during schema update.
        if (!sqlite) {
            try {
                jdbcTemplate.execute("ALTER TABLE invocation_logs ALTER COLUMN project_id SET NULL");
                log.info("invocation_logs.project_id is nullable (unknown-project diagnostics enabled)");
            } catch (RuntimeException e) {
                log.debug("invocation_logs.project_id already nullable or unsupported syntax: {}", e.getMessage());
            }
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

        // P0-5 adds agent-driven validation columns. Existing rules have never been checked by
        // an agent, so they must start as UNVERIFIED instead of accidentally looking valid.
        try {
            int updated = jdbcTemplate.update(
                    "UPDATE mock_method_rules SET validation_status = 'UNVERIFIED' "
                            + "WHERE validation_status IS NULL OR validation_status = ''");
            jdbcTemplate.update(
                    "UPDATE mock_method_rules SET validation_message = '等待探针校验' "
                            + "WHERE validation_message IS NULL");
            if (updated > 0) {
                log.info("Normalized {} legacy method rules to validationStatus=UNVERIFIED", updated);
            }
        } catch (RuntimeException e) {
            log.debug("mock_method_rules validation backfill skipped: {}", e.getMessage());
        }

            jdbcTemplate.update(
                    "UPDATE mock_method_rules SET validation_message = '等待探针校验' "
                            + "WHERE validation_message = '等待 Agent 校验'");
        // Annotation discovery columns: legacy rules are hand-written and already confirmed.
        try {
            int updated = jdbcTemplate.update(
                    "UPDATE mock_method_rules SET source = 'MANUAL' WHERE source IS NULL OR source = ''");
            jdbcTemplate.update(
                    "UPDATE mock_method_rules SET annotation_confirmed = TRUE "
                            + "WHERE source = 'MANUAL' AND annotation_confirmed IS NULL");
            if (updated > 0) {
                log.info("Marked {} legacy method rules as source=MANUAL", updated);
            }
        } catch (RuntimeException e) {
            log.debug("mock_method_rules annotation source backfill skipped: {}", e.getMessage());
        }
        try {
            jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_method_rule_annotation_key "
                    + "ON mock_method_rules(annotation_key)");
        } catch (RuntimeException e) {
            log.debug("mock_method_rules annotation key index skipped: {}", e.getMessage());
        }

        migrateEnvironments();
        migrateMqAndCacheEnvironments();
        migrateRbac();
    }

    /**
     * P1: project membership and environment ownership. Existing projects become owned only by
     * their current owner; existing environments become SHARED and inherit that owner. Personal
     * {@code dev-{user}} environments are created lazily, never in this migration.
     */
    private void migrateRbac() {
        try {
            List<Map<String, Object>> projects = jdbcTemplate.queryForList("SELECT id, owner FROM projects");
            int members = 0;
            int environments = 0;
            for (Map<String, Object> row : projects) {
                Number idValue = (Number) (row.get("ID") != null ? row.get("ID") : row.get("id"));
                Object ownerValue = row.get("OWNER") != null ? row.get("OWNER") : row.get("owner");
                if (idValue == null || ownerValue == null || ownerValue.toString().isBlank()) {
                    continue;
                }
                long projectId = idValue.longValue();
                String owner = ownerValue.toString();
                Integer existing = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM project_members WHERE project_id = ? AND username = ?",
                        Integer.class, projectId, owner);
                if (existing == null || existing == 0) {
                    String now = currentTimestampExpression();
                    jdbcTemplate.update(
                            "INSERT INTO project_members "
                                    + "(project_id, username, role, created_at, updated_at) "
                                    + "VALUES (?, ?, 'OWNER', " + now + ", " + now + ")",
                            projectId, owner);
                    members++;
                }
                environments += jdbcTemplate.update(
                        "UPDATE mock_environments SET owner = ? WHERE project_id = ? "
                                + "AND (owner IS NULL OR owner = '')",
                        owner, projectId);
            }
            if (members > 0 || environments > 0) {
                log.info("RBAC backfill: {} project owner memberships, {} environment owners", members, environments);
            }
            jdbcTemplate.update("UPDATE mock_environments SET visibility = 'SHARED' "
                    + "WHERE visibility IS NULL OR visibility = ''");
        } catch (RuntimeException e) {
            log.warn("RBAC backfill failed: {}", e.getMessage(), e);
        }
        try {
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_project_member_user "
                    + "ON project_members(username)");
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_environment_member_user "
                    + "ON environment_members(username)");
        } catch (RuntimeException e) {
            log.debug("RBAC indexes skipped: {}", e.getMessage());
        }
    }

    /**
     * MQ rules and cache entries become environment-scoped after P0-6. Existing rows move to the
     * project default environment; the legacy project-wide cache unique index is replaced by
     * (project_id, environment_id, cache_key) so the same key can exist per environment.
     */
    private void migrateMqAndCacheEnvironments() {
        try {
            // ddl-auto=update cannot add a NOT NULL column to a table that already has rows, so
            // legacy databases keep missing environment_id. Add it as nullable first; the
            // backfill below fills every row and enforceNotNull() tightens it afterwards.
            addColumnIfMissing("mq_rules", "environment_id", "BIGINT");
            addColumnIfMissing("cache_entries", "environment_id", "BIGINT");
            int mqRules = jdbcTemplate.update(
                    "UPDATE mq_rules SET environment_id = "
                            + "(SELECT e.id FROM mq_topics t JOIN mock_environments e "
                            + " ON e.project_id = t.project_id AND e.is_default = TRUE "
                            + " WHERE t.id = mq_rules.topic_id) "
                            + "WHERE NOT EXISTS (SELECT 1 FROM mock_environments e2 "
                            + " WHERE e2.id = mq_rules.environment_id AND e2.project_id = "
                            + " (SELECT t2.project_id FROM mq_topics t2 "
                            + " WHERE t2.id = mq_rules.topic_id))");
            int cacheEntries = jdbcTemplate.update(
                    "UPDATE cache_entries SET environment_id = "
                            + "(SELECT e.id FROM mock_environments e "
                            + " WHERE e.project_id = cache_entries.project_id AND e.is_default = TRUE) "
                            + "WHERE NOT EXISTS (SELECT 1 FROM mock_environments e2 "
                            + " WHERE e2.id = cache_entries.environment_id "
                            + " AND e2.project_id = cache_entries.project_id)");
            if (mqRules > 0 || cacheEntries > 0) {
                log.info("Migrated {} MQ rules and {} cache entries to their default environment",
                        mqRules, cacheEntries);
            }
        } catch (RuntimeException e) {
            log.warn("MQ/cache environment backfill failed: {}", e.getMessage(), e);
        }
        if (!sqlite) {
            try {
                jdbcTemplate.execute("ALTER TABLE cache_entries DROP CONSTRAINT IF EXISTS uk_cache_project_key");
            } catch (RuntimeException e) {
                log.debug("cache_entries legacy unique constraint already removed: {}", e.getMessage());
            }
        }
        try {
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_cache_environment "
                    + "ON cache_entries(environment_id)");
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_mq_rule_environment "
                    + "ON mq_rules(environment_id)");
        } catch (RuntimeException e) {
            log.debug("MQ/cache environment indexes skipped: {}", e.getMessage());
        }
        enforceNotNull("mq_rules");
        enforceNotNull("cache_entries");
    }

    /**
     * P0-6: every project gets exactly one default environment and every existing HTTP/Method
     * rule is moved onto it. Rules are never allowed to keep a null/global environment.
     */
    private void migrateEnvironments() {
        try {
            // Same legacy-upgrade guard as MQ/cache: a populated table cannot gain a NOT NULL
            // column through ddl-auto=update, so create it nullable and let the backfill fill it.
            addColumnIfMissing("mock_http_rules", "environment_id", "BIGINT");
            addColumnIfMissing("mock_method_rules", "environment_id", "BIGINT");
            List<Long> projectIds = jdbcTemplate.queryForList("SELECT id FROM projects", Long.class);
            for (Long projectId : projectIds) {
                ensureProjectDefault(projectId);
            }

            jdbcTemplate.update("UPDATE mock_environments SET updated_at = created_at "
                    + "WHERE updated_at IS NULL");

            int httpBackfilled = jdbcTemplate.update(
                    "UPDATE mock_http_rules SET environment_id = "
                            + "(SELECT e.id FROM mock_environments e "
                            + " WHERE e.project_id = mock_http_rules.project_id "
                            + " AND e.is_default = TRUE) "
                            + "WHERE NOT EXISTS (SELECT 1 FROM mock_environments e2 "
                            + " WHERE e2.id = mock_http_rules.environment_id "
                            + " AND e2.project_id = mock_http_rules.project_id)");
            int methodBackfilled = jdbcTemplate.update(
                    "UPDATE mock_method_rules SET environment_id = "
                            + "(SELECT e.id FROM mock_environments e "
                            + " WHERE e.project_id = mock_method_rules.project_id "
                            + " AND e.is_default = TRUE) "
                            + "WHERE NOT EXISTS (SELECT 1 FROM mock_environments e2 "
                            + " WHERE e2.id = mock_method_rules.environment_id "
                            + " AND e2.project_id = mock_method_rules.project_id)");
            if (httpBackfilled > 0 || methodBackfilled > 0) {
                log.info("Migrated {} HTTP and {} method rules to their default environment",
                        httpBackfilled, methodBackfilled);
            }

            enforceNotNull("mock_http_rules");
            enforceNotNull("mock_method_rules");
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_log_environment ON invocation_logs(environment)");
        } catch (RuntimeException e) {
            log.warn("Environment migration failed: {}", e.getMessage(), e);
        }
        // Retention scans by created_at; ddl-auto=update does not backfill indexes on older tables.
        try {
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_log_created_at "
                    + "ON invocation_logs(created_at)");
        } catch (RuntimeException e) {
            log.debug("invocation_logs created_at index skipped: {}", e.getMessage());
        }
    }

    private void ensureProjectDefault(Long projectId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, is_default FROM mock_environments WHERE project_id = ? ORDER BY id", projectId);
        if (rows.isEmpty()) {
            String now = currentTimestampExpression();
            jdbcTemplate.update(
                    "INSERT INTO mock_environments "
                            + "(project_id, code, name, description, is_default, created_at, updated_at) "
                            + "VALUES (?, 'default', '默认环境', '未指定 X-Mock-Env 时使用；不可删除', TRUE, "
                            + now + ", " + now + ")",
                    projectId);
            log.info("Created default environment for project {}", projectId);
            return;
        }
        Long defaultId = null;
        for (Map<String, Object> row : rows) {
            Number id = (Number) row.get("ID") != null ? (Number) row.get("ID") : (Number) row.get("id");
            Object flag = row.get("IS_DEFAULT") != null ? row.get("IS_DEFAULT") : row.get("is_default");
            boolean isDefault = flag instanceof Boolean value ? value
                    : flag != null && !"0".equals(flag.toString()) && !"false".equalsIgnoreCase(flag.toString());
            if (!isDefault) {
                continue;
            }
            if (defaultId == null) {
                defaultId = id.longValue();
            } else {
                // Repair duplicate defaults: only the oldest one stays default.
                jdbcTemplate.update("UPDATE mock_environments SET is_default = FALSE WHERE id = ?", id.longValue());
            }
        }
        if (defaultId == null) {
            Number firstId = (Number) rows.get(0).get("ID") != null
                    ? (Number) rows.get(0).get("ID") : (Number) rows.get(0).get("id");
            jdbcTemplate.update("UPDATE mock_environments SET is_default = TRUE WHERE id = ?", firstId.longValue());
            log.info("Promoted environment {} to default for project {}", firstId, projectId);
        }
    }

    private void enforceNotNull(String table) {
        if (sqlite) {
            // SQLite cannot add a NOT NULL constraint with ALTER COLUMN. Fresh databases get it
            // from ddl-auto; legacy databases rely on the application-level checks instead.
            log.debug("SQLite: skipping NOT NULL tightening for {}.environment_id", table);
            return;
        }
        try {
            jdbcTemplate.execute("ALTER TABLE " + table + " ALTER COLUMN environment_id SET NOT NULL");
        } catch (RuntimeException e) {
            log.debug("{} environment_id NOT NULL already enforced: {}", table, e.getMessage());
        }
    }

    /**
     * SQLite rejects {@code ADD COLUMN IF NOT EXISTS}. Check the live metadata first so the
     * backfills below always run, including on SQLite.
     */
    private void addColumnIfMissing(String table, String column, String type) {
        if (columnExists(table, column)) {
            return;
        }
        jdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }

    private boolean columnExists(String table, String column) {
        Boolean exists = jdbcTemplate.execute((ConnectionCallback<Boolean>) connection -> {
            DatabaseMetaData meta = connection.getMetaData();
            for (String candidate : new String[] {table, table.toUpperCase(Locale.ROOT),
                    table.toLowerCase(Locale.ROOT)}) {
                try (ResultSet columns = meta.getColumns(connection.getCatalog(), null, candidate, null)) {
                    while (columns.next()) {
                        if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                            return true;
                        }
                    }
                }
            }
            return false;
        });
        return Boolean.TRUE.equals(exists);
    }

    /** Hibernate stores Instant values as epoch milliseconds on SQLite, not as SQL text. */
    private String currentTimestampExpression() {
        return sqlite ? "CAST(strftime('%s','now') AS INTEGER) * 1000" : "CURRENT_TIMESTAMP";
    }

    private static boolean isSqlite(String datasourceUrl, String driverClass) {
        return datasourceUrl.startsWith("jdbc:sqlite:")
                || (driverClass != null && driverClass.toLowerCase(Locale.ROOT).contains("sqlite"));
    }
}
