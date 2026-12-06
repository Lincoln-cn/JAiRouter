package org.unreal.modelrouter.persistence.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V26 的 {@code is_latest} 回填守卫（#1569）.
 *
 * <p>缺陷期每次配置导入都会插入一行 {@code (NULL, NULL, NULL)}，同一 {@code service_type}
 * 可能累积多行；回填若按 {@code MAX(version)} 取行，会把它们全部标成 latest。
 * 本测试直接在一个最小表上执行迁移脚本本身，断言每个服务类型只留下一行 latest。</p>
 */
@DisplayName("V26 is_latest 回填（#1569）")
class V26IsLatestBackfillTest {

    private static final String DDL = """
            CREATE TABLE service_config (
                id BIGINT PRIMARY KEY,
                config_key VARCHAR(100),
                service_type VARCHAR(50),
                version INT,
                is_latest BOOLEAN
            )
            """;

    @Test
    @DisplayName("同一服务类型多行同为最大版本时只标一行")
    void marksOnlyOneRowPerServiceType() throws Exception {
        try (Connection conn = connect()) {
            exec(conn, DDL);
            exec(conn, "INSERT INTO service_config VALUES (1, 'chat-a', 'chat', NULL, NULL)");
            exec(conn, "INSERT INTO service_config VALUES (2, 'chat-b', 'chat', NULL, NULL)");
            exec(conn, "INSERT INTO service_config VALUES (3, 'chat-c', 'chat', NULL, NULL)");
            exec(conn, "INSERT INTO service_config VALUES (4, 'img', 'image', NULL, NULL)");

            runMigration(conn);

            assertThat(latestIds(conn, "chat")).containsExactly(1L);
            assertThat(latestIds(conn, "image")).containsExactly(4L);
        }
    }

    @Test
    @DisplayName("该服务类型已有最新行时不追加")
    void keepsExistingLatestRow() throws Exception {
        try (Connection conn = connect()) {
            exec(conn, DDL);
            exec(conn, "INSERT INTO service_config VALUES (1, 'chat-old', 'chat', 1, FALSE)");
            exec(conn, "INSERT INTO service_config VALUES (2, 'chat-latest', 'chat', 2, TRUE)");
            exec(conn, "INSERT INTO service_config VALUES (3, 'chat-broken', 'chat', NULL, NULL)");

            runMigration(conn);

            assertThat(latestIds(conn, "chat")).containsExactly(2L);
            assertThat(latestVersion(conn, 3L)).isEqualTo(1);
        }
    }

    private static Connection connect() throws Exception {
        final String url = "jdbc:h2:mem:v26_" + UUID.randomUUID().toString().replace('-', '_')
                + ";DB_CLOSE_DELAY=-1";
        return DriverManager.getConnection(url, "sa", "");
    }

    private static void runMigration(final Connection conn) throws Exception {
        for (final String statement : loadV26()) {
            exec(conn, statement);
        }
    }

    private static void exec(final Connection conn, final String sql) throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static List<Long> latestIds(final Connection conn, final String serviceType) throws Exception {
        final List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM service_config WHERE service_type = ? AND is_latest = TRUE ORDER BY id")) {
            ps.setString(1, serviceType);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        return ids;
    }

    private static int latestVersion(final Connection conn, final long id) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT version FROM service_config WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static List<String> loadV26() throws Exception {
        final String raw;
        try (InputStream in = V26IsLatestBackfillTest.class.getResourceAsStream(
                "/db/migration/h2/V26__service_config_is_latest_backfill.sql")) {
            assertThat(in).as("迁移脚本应存在于 classpath").isNotNull();
            raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        final List<String> statements = new ArrayList<>();
        for (final String chunk : raw.split(";")) {
            final StringBuilder sb = new StringBuilder();
            for (final String line : chunk.replace("\r\n", "\n").split("\n")) {
                if (!line.trim().startsWith("--")) {
                    sb.append(line).append('\n');
                }
            }
            final String statement = sb.toString().trim();
            if (!statement.isEmpty()) {
                statements.add(statement);
            }
        }
        return statements;
    }
}
