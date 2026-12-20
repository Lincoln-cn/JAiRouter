package org.unreal.modelrouter.auth.security.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2007：审计日志存储大小的真实测量。
 */
@DisplayName("AuditLogStorageSizeProvider 测试")
class AuditLogStorageSizeProviderTest {

    private static final long MB = 1024L * 1024L;

    @SuppressWarnings("unchecked")
    private static ObjectProvider<JdbcTemplate> providerReturning(final JdbcTemplate jdbcTemplate) {
        final ObjectProvider<JdbcTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(jdbcTemplate);
        return provider;
    }

    @Test
    @DisplayName("JDBC 模板不可用时返回 0（未知）")
    void nullJdbcTemplateReturnsZero() {
        final AuditLogStorageSizeProvider provider = new AuditLogStorageSizeProvider(providerReturning(null));
        assertEquals(0L, provider.measureSizeMb());
    }

    @Test
    @DisplayName("H2 文件库：按 DISK_SPACE_USED 的真实字节数向上取整为 MB")
    void h2FileDatabaseReturnsCeilingMegabytes(@TempDir final Path tempDir) {
        final String url = "jdbc:h2:file:" + tempDir.resolve("audit-size").toString().replace('\\', '/')
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE";
        final JdbcTemplate jdbcTemplate = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        jdbcTemplate.execute("CREATE TABLE security_audit(id BIGINT PRIMARY KEY, payload VARCHAR(200))");
        jdbcTemplate.execute("INSERT INTO security_audit SELECT X, REPEAT('a', 200) FROM SYSTEM_RANGE(1, 5000)");
        jdbcTemplate.execute("CHECKPOINT SYNC");

        final Long rawBytes = jdbcTemplate.queryForObject("SELECT DISK_SPACE_USED('security_audit')", Long.class);
        assertTrue(rawBytes != null && rawBytes > 0, "H2 文件库应给出正的表占用字节数");

        final AuditLogStorageSizeProvider provider = new AuditLogStorageSizeProvider(providerReturning(jdbcTemplate));
        final long measuredMb = provider.measureSizeMb();

        assertEquals((rawBytes + MB - 1) / MB, measuredMb);
        assertTrue(measuredMb >= 1);
    }

    @Test
    @DisplayName("H2 内存库没有磁盘占用：返回 0（未知）而不是把 0 当成真实大小")
    void h2MemoryDatabaseReturnsUnknown() {
        final JdbcTemplate jdbcTemplate = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:audit-size-mem;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE", "sa", ""));
        jdbcTemplate.execute("CREATE TABLE security_audit(id BIGINT PRIMARY KEY, payload VARCHAR(200))");
        jdbcTemplate.execute("INSERT INTO security_audit SELECT X, REPEAT('a', 200) FROM SYSTEM_RANGE(1, 1000)");

        final AuditLogStorageSizeProvider provider = new AuditLogStorageSizeProvider(providerReturning(jdbcTemplate));
        assertEquals(0L, provider.measureSizeMb());
    }

    @Test
    @DisplayName("查询失败（如表不存在）时返回 0（未知），不抛出异常")
    void measurementFailureReturnsUnknown() {
        final JdbcTemplate jdbcTemplate = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:audit-size-missing;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE", "sa", ""));
        jdbcTemplate.execute("CREATE TABLE other_table(id INT)");

        final AuditLogStorageSizeProvider provider = new AuditLogStorageSizeProvider(providerReturning(jdbcTemplate));
        assertEquals(0L, provider.measureSizeMb());
    }

    @Test
    @DisplayName("PostgreSQL：查询 pg_total_relation_size 并向上取整为 MB")
    void postgresqlUsesPgTotalRelationSizeAndCeiling() throws Exception {
        final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(jdbcTemplate.execute(ArgumentMatchers.<ConnectionCallback<Long>>any())).thenAnswer(invocation -> {
            final ConnectionCallback<Long> callback = invocation.getArgument(0);
            return callback.doInConnection(connection);
        });
        final long bytes = 3 * MB + 1;
        when(jdbcTemplate.queryForObject(eq("SELECT pg_total_relation_size('security_audit')"), eq(Long.class)))
                .thenReturn(bytes);

        final AuditLogStorageSizeProvider provider = new AuditLogStorageSizeProvider(providerReturning(jdbcTemplate));
        assertEquals(4L, provider.measureSizeMb());
    }

    @Test
    @DisplayName("不支持的数据库产品：返回 0（未知）且不执行大小查询")
    void unsupportedDatabaseReturnsUnknown() throws Exception {
        final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("MySQL");
        when(jdbcTemplate.execute(ArgumentMatchers.<ConnectionCallback<Long>>any())).thenAnswer(invocation -> {
            final ConnectionCallback<Long> callback = invocation.getArgument(0);
            return callback.doInConnection(connection);
        });

        final AuditLogStorageSizeProvider provider = new AuditLogStorageSizeProvider(providerReturning(jdbcTemplate));
        assertEquals(0L, provider.measureSizeMb());
        verify(jdbcTemplate, never()).queryForObject(any(String.class), eq(Long.class));
    }
}
