package com.example.mockplatform.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Legacy H2 databases created {@code RESPONSE_BODY VARCHAR(32600)}. The startup migration must
 * widen it in place, keep existing rows, and be harmless on the next startup.
 */
class SchemaMigrationsH2Test {

    @Test
    void widensLegacyH2TextColumnsInPlaceAndIsIdempotent() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:legacy-h2-widen;DB_CLOSE_DELAY=-1", "sa", "");
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("spring.datasource.url", "jdbc:h2:mem:legacy-h2-widen;DB_CLOSE_DELAY=-1")));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE mock_http_rules ("
                + "id BIGINT PRIMARY KEY, response_body VARCHAR(32600))");
        jdbc.update("INSERT INTO mock_http_rules (id, response_body) VALUES (1, 'legacy row')");

        SchemaMigrations migrations = new SchemaMigrations(jdbc, environment,
                new StartupLock(dataSource, environment), new StartupReadiness());

        migrations.run(new DefaultApplicationArguments());
        assertThat(characterMaximumLength(dataSource, "MOCK_HTTP_RULES", "RESPONSE_BODY"))
                .isEqualTo(1_000_000_000);
        assertThat(jdbc.queryForObject("SELECT response_body FROM mock_http_rules WHERE id = 1",
                String.class)).isEqualTo("legacy row");

        String large = "x".repeat(4 * 1024 * 1024 + 1024);
        jdbc.update("UPDATE mock_http_rules SET response_body = ? WHERE id = 1", large);

        // A second startup must not fail or shrink the column again.
        migrations.run(new DefaultApplicationArguments());
        assertThat(characterMaximumLength(dataSource, "MOCK_HTTP_RULES", "RESPONSE_BODY"))
                .isEqualTo(1_000_000_000);
        assertThat(jdbc.queryForObject("SELECT response_body FROM mock_http_rules WHERE id = 1",
                String.class)).hasSize(large.length());
    }

    @Test
    void createsRuleQueryIndexesAndIsIdempotent() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:legacy-h2-rule-indexes;DB_CLOSE_DELAY=-1", "sa", "");
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("spring.datasource.url", "jdbc:h2:mem:legacy-h2-rule-indexes;DB_CLOSE_DELAY=-1")));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        for (String table : java.util.List.of("mock_http_rules", "mock_method_rules")) {
            jdbc.execute("CREATE TABLE " + table + " ("
                    + "id BIGINT PRIMARY KEY, project_id BIGINT, environment_id BIGINT, "
                    + "enabled BOOLEAN, priority INT, expires_at TIMESTAMP)");
        }

        SchemaMigrations migrations = new SchemaMigrations(jdbc, environment,
                new StartupLock(dataSource, environment), new StartupReadiness());

        migrations.run(new DefaultApplicationArguments());
        assertThat(indexColumns(dataSource, "IDX_HTTP_RULE_ENV_ENABLED_PRIORITY"))
                .containsExactly("PROJECT_ID", "ENVIRONMENT_ID", "ENABLED", "PRIORITY", "ID");
        assertThat(indexColumns(dataSource, "IDX_METHOD_RULE_ENV_ENABLED_PRIORITY"))
                .containsExactly("PROJECT_ID", "ENVIRONMENT_ID", "ENABLED", "PRIORITY", "ID");
        assertThat(indexColumns(dataSource, "IDX_HTTP_RULE_EXPIRY"))
                .containsExactly("EXPIRES_AT");
        assertThat(indexColumns(dataSource, "IDX_METHOD_RULE_EXPIRY"))
                .containsExactly("EXPIRES_AT");

        // A second startup must see the existing indexes and not fail.
        migrations.run(new DefaultApplicationArguments());
        assertThat(indexColumns(dataSource, "IDX_HTTP_RULE_ENV_ENABLED_PRIORITY"))
                .containsExactly("PROJECT_ID", "ENVIRONMENT_ID", "ENABLED", "PRIORITY", "ID");
    }

    private static java.util.List<String> indexColumns(DriverManagerDataSource dataSource, String index)
            throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT column_name FROM information_schema.index_columns "
                             + "WHERE index_name = '" + index + "' ORDER BY ordinal_position")) {
            java.util.List<String> columns = new java.util.ArrayList<>();
            while (rows.next()) {
                columns.add(rows.getString(1));
            }
            return columns;
        }
    }

    private static Integer characterMaximumLength(DriverManagerDataSource dataSource,
                                                  String table, String column) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT character_maximum_length FROM information_schema.columns "
                             + "WHERE table_schema = CURRENT_SCHEMA AND table_name = '" + table
                             + "' AND column_name = '" + column + "'")) {
            assertThat(rows.next()).isTrue();
            return rows.getInt(1);
        }
    }
}
