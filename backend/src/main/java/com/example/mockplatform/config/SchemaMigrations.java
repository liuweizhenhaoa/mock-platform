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
    private final StartupLock startupLock;
    private final StartupReadiness startupReadiness;
    private final boolean sqlite;
    private final boolean mysql;
    private final boolean postgres;
    private final boolean h2;

    public SchemaMigrations(JdbcTemplate jdbcTemplate, Environment environment,
                            StartupLock startupLock, StartupReadiness startupReadiness) {
        this.jdbcTemplate = jdbcTemplate;
        this.startupLock = startupLock;
        this.startupReadiness = startupReadiness;
        String url = environment.getProperty("spring.datasource.url", "");
        String driver = environment.getProperty("spring.datasource.driver-class-name", "");
        this.sqlite = isSqlite(url, driver);
        this.mysql = isMysql(url, driver);
        this.postgres = isPostgres(url, driver);
        this.h2 = isH2(url, driver);
    }

    @Override
    public void run(ApplicationArguments args) {
        startupReadiness.markMigrating();
        startupLock.withLock("schema-migrations", this::migrate);
    }

    private void migrate() {
        if (mysql) {
            widenMysqlTextColumns();
        }
        if (postgres) {
            widenPostgresTextColumns();
        }
        if (h2) {
            widenH2TextColumns();
        }
        // Unknown-project HTTP misses are recorded with project_id = null. Older databases were
        // created with NOT NULL, which Hibernate does not relax during schema update.
        if (!sqlite) {
            try {
                if (mysql) {
                    jdbcTemplate.execute("ALTER TABLE invocation_logs MODIFY COLUMN project_id BIGINT NULL");
                } else {
                    jdbcTemplate.execute("ALTER TABLE invocation_logs ALTER COLUMN project_id SET NULL");
                }
                log.info("invocation_logs.project_id is nullable (unknown-project diagnostics enabled)");
            } catch (RuntimeException e) {
                log.debug("invocation_logs.project_id already nullable or unsupported syntax: {}", e.getMessage());
            }
        }

        // P0-4 adds these columns through ddl-auto=update. Normalize pre-existing rules.
        try {
            addColumnIfMissing("mock_http_rules", "response_sequence",
                    mysql ? "LONGTEXT" : "TEXT");
        } catch (RuntimeException e) {
            log.warn("mock_http_rules response_sequence migration skipped: {}", e.getMessage());
        }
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
            jdbcTemplate.update(
                    "UPDATE mock_method_rules SET validation_message = '等待探针校验' "
                            + "WHERE validation_message = '等待 Agent 校验'");
            if (updated > 0) {
                log.info("Normalized {} legacy method rules to validationStatus=UNVERIFIED", updated);
            }
        } catch (RuntimeException e) {
            log.debug("mock_method_rules validation backfill skipped: {}", e.getMessage());
        }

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
            // MySQL caps an index key at 3072 bytes; annotation_key is varchar(1024) (4096 bytes
            // in utf8mb4), so use a prefix. The key starts with agent/project/environment and ends
            // with a SHA-256 signature, and is far shorter than 768 chars in practice.
            String annotationKeyColumns = mysql ? "annotation_key(768)" : "annotation_key";
            createIndexIfMissing("mock_method_rules", "uk_method_rule_annotation_key",
                    annotationKeyColumns, true);
        } catch (RuntimeException e) {
            log.warn("mock_method_rules annotation key index skipped: {}", e.getMessage());
        }

        // R26 步骤编排列：老库没有这一列时补上，Hibernate ddl-auto=update 对新库会自动建。
        try {
            addColumnIfMissing("mock_scenarios", "orchestration_json",
                    mysql ? "LONGTEXT" : "TEXT");
        } catch (RuntimeException e) {
            log.warn("mock_scenarios orchestration_json migration skipped: {}", e.getMessage());
        }

        migrateEnvironments();
        migrateRuleQueryIndexes();
        migrateMqAndCacheEnvironments();
        migrateIdempotencyInstance();
        migrateRbac();
    }

    /**
     * Both rule tables are read on every mock request with {@code project_id = ? AND
     * environment_id = ? AND enabled = true ORDER BY priority DESC, id ASC}. Without a matching
     * index that is a full table scan over every project and environment. Column order is the
     * equality prefix first (project, environment, enabled), then the sort keys (priority, id), so
     * the same index also serves the unconditional per-environment list and count queries.
     *
     * <p>The expiry scan runs every minute and only needs rows whose {@code expires_at} is in the
     * past. A B-tree range on {@code expires_at} ignores the mostly-null permanent rules, so the
     * scan reads only the few expired rows instead of every large response body, and the cheap
     * {@code enabled} check is applied to those rows. Indexes are created through JDBC metadata
     * probing, so this is a no-op on the next start and works on H2, PostgreSQL, MySQL and
     * SQLite.
     */
    private void migrateRuleQueryIndexes() {
        ensureRuleIndex("mock_http_rules", "idx_http_rule_env_enabled_priority",
                "project_id, environment_id, enabled, priority DESC, id");
        ensureRuleIndex("mock_method_rules", "idx_method_rule_env_enabled_priority",
                "project_id, environment_id, enabled, priority DESC, id");
        ensureRuleIndex("mock_http_rules", "idx_http_rule_expiry", "expires_at");
        ensureRuleIndex("mock_method_rules", "idx_method_rule_expiry", "expires_at");
    }

    /** One failure (for example a hand-trimmed legacy table) must not skip the other indexes. */
    private void ensureRuleIndex(String table, String index, String columns) {
        try {
            createIndexIfMissing(table, index, columns, false);
        } catch (RuntimeException e) {
            log.warn("Rule index {} on {} skipped: {}", index, table, e.getMessage());
        }
    }

    /**
     * Claim ownership is observability only, so legacy rows stay null. The
     * column and index are additive; scope, uniqueness and lease rules are
     * unchanged.
     */
    private void migrateIdempotencyInstance() {
        try {
            addColumnIfMissing("request_idempotency", "instance_id", "VARCHAR(128)");
            createIndexIfMissing("request_idempotency", "idx_request_idempotency_instance",
                    "instance_id", false);
        } catch (RuntimeException e) {
            log.warn("request_idempotency instance_id migration skipped: {}", e.getMessage());
        }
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
            createIndexIfMissing("project_members", "idx_project_member_user", "username", false);
            createIndexIfMissing("environment_members", "idx_environment_member_user", "username", false);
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
                dropIndexIfExists("cache_entries", "uk_cache_project_key", mysql);
            } catch (RuntimeException e) {
                log.debug("cache_entries legacy unique constraint already removed: {}", e.getMessage());
            }
        }
        try {
            createIndexIfMissing("cache_entries", "idx_cache_environment", "environment_id", false);
            createIndexIfMissing("mq_rules", "idx_mq_rule_environment", "environment_id", false);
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
            createIndexIfMissing("invocation_logs", "idx_log_environment", "environment", false);
        } catch (RuntimeException e) {
            log.warn("Environment migration failed: {}", e.getMessage(), e);
        }
        // Retention scans by created_at; ddl-auto=update does not backfill indexes on older tables.
        try {
            createIndexIfMissing("invocation_logs", "idx_log_created_at", "created_at", false);
        } catch (RuntimeException e) {
            log.debug("invocation_logs created_at index skipped: {}", e.getMessage());
        }
        // Caller-side correlation keys for the TradeAgent log filters. Explicit ALTERs keep
        // SQLite/fresh ddl-auto orderings identical; Hibernate may already have added them.
        try {
            addColumnIfMissing("invocation_logs", "client_trace_id", "VARCHAR(128)");
            addColumnIfMissing("invocation_logs", "trade_batch", "VARCHAR(128)");
            createIndexIfMissing("invocation_logs", "idx_log_client_trace", "client_trace_id", false);
            createIndexIfMissing("invocation_logs", "idx_log_trade_batch", "trade_batch", false);
        } catch (RuntimeException e) {
            log.debug("invocation_logs correlation columns skipped: {}", e.getMessage());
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

    /**
     * Hibernate maps the shared {@code LONGVARCHAR} mapping to MySQL {@code text} (64 KB). Mock
     * response bodies, rule snapshots and request diagnostics can exceed that, so widen every
     * MySQL text column once. Entities declare {@code text} with the LONGTEXT capacity as the
     * expected length, so after this migration runs Hibernate sees a matching type and length and
     * emits no further ALTER on restart.
     */
    private void widenMysqlTextColumns() {
        try {
            List<Map<String, Object>> columns = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME AS table_name, COLUMN_NAME AS column_name, IS_NULLABLE AS is_nullable "
                            + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND DATA_TYPE IN ('tinytext', 'text', 'mediumtext')");
            int altered = 0;
            for (Map<String, Object> row : columns) {
                String table = stringValue(row, "table_name");
                String column = stringValue(row, "column_name");
                if (table == null || column == null) {
                    continue;
                }
                boolean nullable = "YES".equalsIgnoreCase(stringValue(row, "is_nullable"));
                jdbcTemplate.execute("ALTER TABLE `" + table + "` MODIFY COLUMN `" + column
                        + "` LONGTEXT" + (nullable ? "" : " NOT NULL"));
                altered++;
            }
            if (altered > 0) {
                log.info("Widened {} MySQL text columns to LONGTEXT", altered);
            }
        } catch (RuntimeException e) {
            log.warn("MySQL LONGTEXT widening failed: {}", e.getMessage(), e);
        }
    }

    /**
     * Older PostgreSQL databases were created while {@code LONGVARCHAR} mapped to
     * {@code varchar(32600)}. Entities now declare {@code columnDefinition = "text"}, so fresh
     * schemas are unbounded; this one-time widening upgrades existing rows without requiring a
     * manual migration. Re-running is a no-op because widened columns no longer report
     * character_maximum_length = 32600.
     */
    private void widenPostgresTextColumns() {
        try {
            List<Map<String, Object>> columns = jdbcTemplate.queryForList(
                    "SELECT table_name, column_name FROM information_schema.columns "
                            + "WHERE table_schema = current_schema() "
                            + "AND data_type = 'character varying' "
                            + "AND character_maximum_length = 32600");
            int altered = 0;
            for (Map<String, Object> row : columns) {
                String table = stringValue(row, "table_name");
                String column = stringValue(row, "column_name");
                if (table == null || column == null) {
                    continue;
                }
                jdbcTemplate.execute("ALTER TABLE " + quoteIdentifier(table)
                        + " ALTER COLUMN " + quoteIdentifier(column) + " TYPE text");
                altered++;
            }
            if (altered > 0) {
                log.info("Widened {} PostgreSQL varchar(32600) columns to text", altered);
            }
        } catch (RuntimeException e) {
            log.warn("PostgreSQL text widening failed: {}", e.getMessage(), e);
        }
    }

    /**
     * Older H2 databases were created while {@code LONGVARCHAR} mapped to
     * {@code varchar(32600)}, so saving a rule whose response body exceeds that limit fails at the
     * column boundary. Fresh schemas now use {@code text} (H2 reports
     * {@code CHARACTER VARYING(1000000000)}); this widening upgrades existing databases in place.
     * It is idempotent: widened columns no longer match {@code character_maximum_length = 32600}.
     */
    private void widenH2TextColumns() {
        try {
            List<Map<String, Object>> columns = jdbcTemplate.queryForList(
                    "SELECT table_name, column_name FROM information_schema.columns "
                            + "WHERE table_schema = CURRENT_SCHEMA "
                            + "AND data_type = 'CHARACTER VARYING' "
                            + "AND character_maximum_length = 32600");
            int altered = 0;
            for (Map<String, Object> row : columns) {
                String table = stringValue(row, "table_name");
                String column = stringValue(row, "column_name");
                if (table == null || column == null) {
                    continue;
                }
                jdbcTemplate.execute("ALTER TABLE " + quoteIdentifier(table)
                        + " ALTER COLUMN " + quoteIdentifier(column)
                        + " SET DATA TYPE VARCHAR(1000000000)");
                altered++;
            }
            if (altered > 0) {
                log.info("Widened {} H2 varchar(32600) columns for large text", altered);
            }
        } catch (RuntimeException e) {
            log.warn("H2 text widening failed: {}", e.getMessage(), e);
        }
    }

    private static String quoteIdentifier(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    private static String stringValue(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toUpperCase(Locale.ROOT));
        }
        return value == null ? null : value.toString();
    }

    private void enforceNotNull(String table) {
        if (sqlite) {
            // SQLite cannot add a NOT NULL constraint with ALTER COLUMN. Fresh databases get it
            // from ddl-auto; legacy databases rely on the application-level checks instead.
            log.debug("SQLite: skipping NOT NULL tightening for {}.environment_id", table);
            return;
        }
        if (!columnNullable(table, "environment_id")) {
            return;
        }
        try {
            if (mysql) {
                jdbcTemplate.execute("ALTER TABLE " + table + " MODIFY COLUMN environment_id BIGINT NOT NULL");
            } else {
                jdbcTemplate.execute("ALTER TABLE " + table + " ALTER COLUMN environment_id SET NOT NULL");
            }
        } catch (RuntimeException e) {
            log.debug("{} environment_id NOT NULL tightening skipped: {}", table, e.getMessage());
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

    /**
     * MySQL does not support {@code CREATE INDEX IF NOT EXISTS}, and its
     * {@code DROP CONSTRAINT ... IF EXISTS} syntax differs as well. Check metadata first on all
     * databases so the same helper works everywhere.
     */
    private void createIndexIfMissing(String table, String index, String columns, boolean unique) {
        if (indexExists(table, index)) {
            return;
        }
        jdbcTemplate.execute("CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + index
                + " ON " + table + "(" + columns + ")");
    }

    private void dropIndexIfExists(String table, String index, boolean mysqlDropIndex) {
        if (!indexExists(table, index)) {
            return;
        }
        jdbcTemplate.execute("ALTER TABLE " + table
                + (mysqlDropIndex ? " DROP INDEX " : " DROP CONSTRAINT ") + index);
    }

    private boolean columnExists(String table, String column) {
        Boolean exists = jdbcTemplate.execute((ConnectionCallback<Boolean>) connection -> {
            DatabaseMetaData meta = connection.getMetaData();
            for (String candidate : tableCandidates(table)) {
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

    private boolean columnNullable(String table, String column) {
        Boolean nullable = jdbcTemplate.execute((ConnectionCallback<Boolean>) connection -> {
            DatabaseMetaData meta = connection.getMetaData();
            for (String candidate : tableCandidates(table)) {
                try (ResultSet columns = meta.getColumns(connection.getCatalog(), null, candidate, null)) {
                    while (columns.next()) {
                        if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                            return "YES".equalsIgnoreCase(columns.getString("IS_NULLABLE"))
                                    || columns.getInt("NULLABLE") == DatabaseMetaData.columnNullable;
                        }
                    }
                }
            }
            return true;
        });
        return Boolean.TRUE.equals(nullable);
    }

    private boolean indexExists(String table, String index) {
        Boolean exists = jdbcTemplate.execute((ConnectionCallback<Boolean>) connection -> {
            DatabaseMetaData meta = connection.getMetaData();
            for (String candidate : tableCandidates(table)) {
                try (ResultSet indexes = meta.getIndexInfo(
                        connection.getCatalog(), null, candidate, false, false)) {
                    while (indexes.next()) {
                        String name = indexes.getString("INDEX_NAME");
                        if (name != null && name.equalsIgnoreCase(index)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        });
        return Boolean.TRUE.equals(exists);
    }

    private static String[] tableCandidates(String table) {
        return new String[] {table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT)};
    }

    /** Hibernate stores Instant values as epoch milliseconds on SQLite, not as SQL text. */
    private String currentTimestampExpression() {
        return sqlite ? "CAST(strftime('%s','now') AS INTEGER) * 1000" : "CURRENT_TIMESTAMP";
    }

    private static boolean isSqlite(String datasourceUrl, String driverClass) {
        return datasourceUrl.startsWith("jdbc:sqlite:")
                || (driverClass != null && driverClass.toLowerCase(Locale.ROOT).contains("sqlite"));
    }

    private static boolean isMysql(String datasourceUrl, String driverClass) {
        return datasourceUrl.startsWith("jdbc:mysql:")
                || (driverClass != null && driverClass.toLowerCase(Locale.ROOT).contains("mysql"));
    }

    private static boolean isPostgres(String datasourceUrl, String driverClass) {
        return datasourceUrl.startsWith("jdbc:postgresql:")
                || (driverClass != null && driverClass.toLowerCase(Locale.ROOT).contains("postgresql"));
    }

    private static boolean isH2(String datasourceUrl, String driverClass) {
        return datasourceUrl.startsWith("jdbc:h2:")
                || (driverClass != null && driverClass.toLowerCase(Locale.ROOT).contains("h2"));
    }
}
