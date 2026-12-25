package org.unreal.modelrouter.persistence.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Flyway V32（成本预算 / 成本报表索引）的 H2 语义测试（v3.11 B1）。
 *
 * <p>常规测试 profile 关闭了 Flyway，迁移文件写错会被实体自动建表掩盖；
 * 这里直接驱动 Flyway 跑真实 H2 脚本，验证两张表、列精度、唯一约束与两条新索引的列序。</p>
 */
@DisplayName("Flyway V32：成本预算两张表与 token_usage 聚合索引")
class CostBudgetMigrationTest {

    private static final String URL =
            "jdbc:h2:mem:cost_budget_migration;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE";
    private static final String USER = "sa";
    private static final String PASS = "";

    private static Flyway flyway() {
        return Flyway.configure()
                .dataSource(URL, USER, PASS)
                .locations("classpath:db/migration/h2")
                .cleanDisabled(false)
                .load();
    }

    @BeforeEach
    void migrateFresh() {
        final Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();
    }

    private static List<String> queryColumn(final String sql) throws SQLException {
        final List<String> values = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(URL, USER, PASS);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    @Test
    @DisplayName("cost_budget / cost_budget_state 表存在且列与 not null 约束齐全")
    void tablesAndColumnsExist() throws SQLException {
        final List<String> tables = queryColumn(
                "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES "
                        + "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_TYPE = 'BASE TABLE'");
        assertTrue(tables.contains("cost_budget"), "cost_budget 表应存在，实际: " + tables);
        assertTrue(tables.contains("cost_budget_state"), "cost_budget_state 表应存在");

        final List<String> budgetColumns = queryColumn(
                "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = 'cost_budget' ORDER BY ORDINAL_POSITION");
        assertEquals(List.of("id", "scope_type", "scope_id", "period", "currency", "limit_amount",
                "enabled", "created_at", "updated_at"), budgetColumns);

        final List<String> stateColumns = queryColumn(
                "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = 'cost_budget_state' ORDER BY ORDINAL_POSITION");
        assertEquals(List.of("budget_id", "window_start", "alerted_level", "updated_at"), stateColumns);

        final List<String> nullableColumns = queryColumn(
                "SELECT TABLE_NAME || '.' || COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME IN ('cost_budget', 'cost_budget_state') "
                        + "AND IS_NULLABLE = 'YES'");
        assertTrue(nullableColumns.isEmpty(), "两张新表所有列都应 NOT NULL，实际可空列: " + nullableColumns);
    }

    @Test
    @DisplayName("limit_amount 为 NUMERIC(18,8)；alerted_level 为 SMALLINT")
    void numericPrecisionMatchesEntityModel() throws SQLException {
        final Map<String, String> columnInfo = new LinkedHashMap<>();
        try (Connection conn = DriverManager.getConnection(URL, USER, PASS);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, NUMERIC_PRECISION, NUMERIC_SCALE "
                             + "FROM INFORMATION_SCHEMA.COLUMNS "
                             + "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME IN ('cost_budget', 'cost_budget_state') "
                             + "AND COLUMN_NAME IN ('limit_amount', 'alerted_level', 'enabled', 'budget_id')")) {
            while (rs.next()) {
                columnInfo.put(rs.getString("TABLE_NAME") + "." + rs.getString("COLUMN_NAME"),
                        rs.getString("DATA_TYPE") + " precision=" + rs.getObject("NUMERIC_PRECISION")
                                + " scale=" + rs.getObject("NUMERIC_SCALE"));
            }
        }
        assertTrue(columnInfo.get("cost_budget.limit_amount").contains("precision=18"),
                "limit_amount 精度: " + columnInfo);
        assertTrue(columnInfo.get("cost_budget.limit_amount").contains("scale=8"),
                "limit_amount 小数位: " + columnInfo);
        assertTrue(columnInfo.get("cost_budget_state.alerted_level").toLowerCase().contains("smallint")
                        || columnInfo.get("cost_budget_state.alerted_level").toUpperCase().contains("TINYINT"),
                "alerted_level 应为 SMALLINT 映射，实际: " + columnInfo.get("cost_budget_state.alerted_level"));
        assertTrue(columnInfo.get("cost_budget.enabled").toUpperCase().contains("BOOLEAN"),
                "enabled 应为 BOOLEAN，实际: " + columnInfo);
    }

    @Test
    @DisplayName("唯一约束 uk_cost_budget_scope：重复维度 INSERT 抛 SQLState 23505，不同币种可插入")
    void uniqueConstraintRejectsDuplicateScope() throws SQLException {
        final String insert = "INSERT INTO cost_budget "
                + "(scope_type, scope_id, period, currency, limit_amount, enabled, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, TRUE, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)";
        try (Connection conn = DriverManager.getConnection(URL, USER, PASS)) {
            try (PreparedStatement ps = conn.prepareStatement(insert)) {
                ps.setString(1, "GLOBAL");
                ps.setString(2, "*");
                ps.setString(3, "DAILY");
                ps.setString(4, "USD");
                ps.setBigDecimal(5, new java.math.BigDecimal("100.00000000"));
                assertEquals(1, ps.executeUpdate());
            }
            try (PreparedStatement ps = conn.prepareStatement(insert)) {
                ps.setString(1, "GLOBAL");
                ps.setString(2, "*");
                ps.setString(3, "DAILY");
                ps.setString(4, "USD");
                ps.setBigDecimal(5, new java.math.BigDecimal("200.00000000"));
                final SQLException ex = assertThrows(SQLException.class, ps::executeUpdate);
                assertEquals("23505", ex.getSQLState(), "唯一约束冲突的 SQLState");
            }
            try (PreparedStatement ps = conn.prepareStatement(insert)) {
                ps.setString(1, "GLOBAL");
                ps.setString(2, "*");
                ps.setString(3, "DAILY");
                ps.setString(4, "CNY");
                ps.setBigDecimal(5, new java.math.BigDecimal("100.00000000"));
                assertEquals(1, ps.executeUpdate(), "不同币种是不同预算，应允许");
            }
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM cost_budget")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }
        }
    }

    @Test
    @DisplayName("token_usage 两条新索引存在且列序正确：api_key_id,occurred_at 与 cost_currency,occurred_at")
    void tokenUsageAggregationIndexesExistWithColumnOrder() throws SQLException {
        final Map<String, List<String>> indexColumns = new LinkedHashMap<>();
        try (Connection conn = DriverManager.getConnection(URL, USER, PASS);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT INDEX_NAME, COLUMN_NAME FROM INFORMATION_SCHEMA.INDEX_COLUMNS "
                             + "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = 'token_usage' "
                             + "ORDER BY INDEX_NAME, ORDINAL_POSITION")) {
            while (rs.next()) {
                indexColumns.computeIfAbsent(rs.getString("INDEX_NAME"), k -> new ArrayList<>())
                        .add(rs.getString("COLUMN_NAME"));
            }
        }
        assertEquals(List.of("api_key_id", "occurred_at"), indexColumns.get("idx_token_usage_api_key_occurred"),
                "API_KEY 维度索引列序，实际索引: " + indexColumns.keySet());
        assertEquals(List.of("cost_currency", "occurred_at"), indexColumns.get("idx_token_usage_currency_occurred"),
                "币种维度索引列序，实际索引: " + indexColumns.keySet());
        // 既有索引仍在，证明 V32 只是追加不是替换
        assertTrue(indexColumns.containsKey("idx_token_usage_occurred_at"));
        assertFalse(indexColumns.containsKey("idx_cost_budget_should_not_exist"));
    }
}
