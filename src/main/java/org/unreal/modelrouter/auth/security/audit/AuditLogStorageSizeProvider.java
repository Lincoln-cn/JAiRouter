package org.unreal.modelrouter.auth.security.audit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

/**
 * 审计日志表占用空间的真实测量（#2007）。
 *
 * <p>审计日志落在关系数据库表 {@code security_audit}（{@code SecurityAuditEventEntity}）。
 * 本类按 JDBC 实际连接的数据库产品查询该表占用的磁盘字节数：</p>
 * <ul>
 *   <li>PostgreSQL：{@code pg_total_relation_size('security_audit')}（表 + TOAST + 索引）；</li>
 *   <li>H2（文件库，默认部署形态）：{@code DISK_SPACE_USED(table_name)}（表 + 索引的近似值；
 *       内存库没有磁盘占用，结果为 0，按「未知」处理）。</li>
 * </ul>
 *
 * <p>返回值为向上取整后的 MB（只要有正字节数就至少返回 1），这样比较
 * {@code currentSizeMb > maxSizeMb} 时不会因向下取整漏判刚刚超过上限的表。
 * 任何无法测量/不支持的数据库产品都返回 0 表示「未知」，由调用方跳过本次判断；
 * 不把未知当作 0 MB。</p>
 */
@Slf4j
@Component
public class AuditLogStorageSizeProvider {

    /** 审计事件表名（见 SecurityAuditEventEntity 的 @Table）。 */
    static final String AUDIT_TABLE = "security_audit";

    private static final long BYTES_PER_MB = 1024L * 1024L;

    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;

    public AuditLogStorageSizeProvider(final ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        this.jdbcTemplateProvider = jdbcTemplateProvider;
    }

    /**
     * 测量审计日志表当前占用的磁盘空间。
     *
     * @return 向上取整后的 MB；无法测量时返回 0（未知）
     */
    public long measureSizeMb() {
        final JdbcTemplate jdbcTemplate = jdbcTemplateProvider == null
                ? null : jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            log.debug("JDBC 模板不可用，无法测量审计日志存储大小");
            return 0;
        }
        try {
            final Long bytes = jdbcTemplate.execute((ConnectionCallback<Long>) connection -> measureBytes(jdbcTemplate, connection));
            if (bytes == null || bytes <= 0) {
                log.debug("审计日志存储大小测量结果为 0 或未知，跳过本次容量判断");
                return 0;
            }
            return (bytes + BYTES_PER_MB - 1) / BYTES_PER_MB;
        } catch (RuntimeException e) {
            // JdbcTemplate 会把 SQLException 等底层异常翻译为 DataAccessException（RuntimeException）
            log.warn("审计日志存储大小测量失败，跳过本次容量判断: {}", e.toString());
            return 0;
        }
    }

    private long measureBytes(final JdbcTemplate jdbcTemplate, final Connection connection) throws SQLException {
        final String product = connection.getMetaData().getDatabaseProductName();
        final String database = product == null ? "" : product.toLowerCase(Locale.ROOT);
        if (database.contains("postgresql")) {
            final Long bytes = jdbcTemplate.queryForObject(
                    "SELECT pg_total_relation_size('" + AUDIT_TABLE + "')", Long.class);
            return bytes == null ? 0 : bytes;
        }
        if (database.equals("h2")) {
            final String schema = connection.getSchema();
            final List<String> tableNames = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE LOWER(TABLE_NAME) = ? AND LOWER(TABLE_SCHEMA) = LOWER(?)",
                    String.class, AUDIT_TABLE, schema == null ? "PUBLIC" : schema);
            if (tableNames.isEmpty()) {
                return 0;
            }
            final String actualTableName = tableNames.get(0);
            if (actualTableName == null || !actualTableName.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                log.debug("审计日志表名包含无法安全内联的字符，跳过容量判断: {}", actualTableName);
                return 0;
            }
            // H2 的 DISK_SPACE_USED 只接受字面量常量参数（列名/占位符会报语法错误），
            // 因此先用普通参数化查询取到系统目录中的实际表名，再以字面量调用。
            final Long bytes = jdbcTemplate.queryForObject(
                    "SELECT COALESCE(DISK_SPACE_USED('" + actualTableName + "'), 0)", Long.class);
            return bytes == null ? 0 : bytes;
        }
        log.debug("不支持的数据库类型 {}，无法测量审计日志存储大小", product);
        return 0;
    }
}
