package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.unreal.modelrouter.auth.security.permission.PermissionRuleRegistry;
import org.unreal.modelrouter.persistence.jpa.repository.RolePermissionRepository;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1941：RolePermissionSeeder 写入方言与并发冲突回归。
 *
 * <p>多副本同时首次启动时，后提交者的普通 INSERT 会在唯一约束 {@code uk_role_permission}
 * 上抛 {@code DataIntegrityViolationException} 并冲出 {@code ApplicationRunner}。这里守住两点：
 * PostgreSQL 必须走 {@code ON CONFLICT (role_name, permission_code) DO NOTHING} 的批量幂等插入，
 * 且即使全部行都被跳过（返回更新计数 0）也不能抛异常；非 PostgreSQL 方言保留仓库 {@code saveAll} 路径。</p>
 */
@DisplayName("RolePermissionSeeder 写入方言回归")
class RolePermissionSeederDialectWriteTest {

    private RolePermissionRepository repository;
    private RolePermissionService rolePermissionService;
    private JdbcTemplate jdbcTemplate;
    private ObjectProvider<JdbcTemplate> provider;
    private RolePermissionSeeder seeder;
    private Connection connection;
    private DatabaseMetaData metaData;

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(RolePermissionRepository.class);
        rolePermissionService = mock(RolePermissionService.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        provider = mock(ObjectProvider.class);
        connection = mock(Connection.class);
        metaData = mock(DatabaseMetaData.class);
        when(repository.count()).thenReturn(0L);
        when(provider.getIfAvailable()).thenReturn(jdbcTemplate);
        when(connection.getMetaData()).thenReturn(metaData);
        seeder = new RolePermissionSeeder(repository, new PermissionRuleRegistry(), rolePermissionService);
        seeder.setJdbcTemplateProvider(provider);
    }

    private void productNameIs(final String product) {
        when(jdbcTemplate.execute(anyConnectionCallback())).thenAnswer(invocation -> {
            ConnectionCallback<String> callback = invocation.getArgument(0);
            return callback.doInConnection(connection);
        });
        try {
            when(metaData.getDatabaseProductName()).thenReturn(product);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static ConnectionCallback<String> anyConnectionCallback() {
        return org.mockito.ArgumentMatchers.any(ConnectionCallback.class);
    }

    private static int expectedTemplateRows() {
        return RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES.values().stream().mapToInt(List::size).sum();
    }

    @Test
    @DisplayName("PostgreSQL 走 ON CONFLICT DO NOTHING 批量插入，冲突跳过不抛异常")
    void postgresUsesIdempotentUpsert() {
        productNameIs("PostgreSQL");
        int rows = expectedTemplateRows();
        when(jdbcTemplate.batchUpdate(eq(RolePermissionSeeder.POSTGRES_UPSERT_SQL), anyList()))
                .thenReturn(new int[rows]);

        seeder.seedIfEmpty();

        verify(repository, never()).saveAll(anyList());
        verify(jdbcTemplate, times(1)).batchUpdate(eq(RolePermissionSeeder.POSTGRES_UPSERT_SQL), anyList());
        verify(rolePermissionService, times(1)).invalidateCache();
        // #2159 新增 2 个业务指标权限码：ADMIN +2、OPERATOR/VIEWER 各 +1（全局 read）、USER +1（self:read），合计 285；
        // #2163 再新增 2 个告警规则权限码：ADMIN +2、OPERATOR +2（read+write）、VIEWER +1（read），合计 290
        // #2180 新增 2 个限流拒绝统计权限码：ADMIN +2、OPERATOR +1（read）、USER +1（self:read）、VIEWER +1（read），合计 295
        assertEquals(295, rows);
        assertTrue(RolePermissionSeeder.POSTGRES_UPSERT_SQL.contains("ON CONFLICT (role_name, permission_code) DO NOTHING"));
    }

    @Test
    @DisplayName("PostgreSQL 部分行被其它副本抢先写入时，只把实际新增计数计入日志且不中断启动")
    void postgresCountsOnlyInsertedRows() {
        productNameIs("PostgreSQL");
        int rows = expectedTemplateRows();
        int[] updateCounts = new int[rows];
        updateCounts[0] = 1;
        when(jdbcTemplate.batchUpdate(eq(RolePermissionSeeder.POSTGRES_UPSERT_SQL), anyList()))
                .thenReturn(updateCounts);

        seeder.seedIfEmpty();

        verify(repository, never()).saveAll(anyList());
        verify(jdbcTemplate, times(1)).batchUpdate(eq(RolePermissionSeeder.POSTGRES_UPSERT_SQL), anyList());
    }

    @Test
    @DisplayName("非 PostgreSQL 方言回退仓库 saveAll，保持 H2/单测语义")
    void nonPostgresFallsBackToSaveAll() {
        productNameIs("H2");

        seeder.seedIfEmpty();

        verify(repository, times(1)).saveAll(anyList());
        verify(jdbcTemplate, never()).batchUpdate(anyString(), anyList());
    }

    @Test
    @DisplayName("方言探测异常时回退仓库 saveAll")
    void detectionFailureFallsBackToSaveAll() {
        when(jdbcTemplate.execute(anyConnectionCallback())).thenThrow(new IllegalStateException("metadata unavailable"));

        seeder.seedIfEmpty();

        verify(repository, times(1)).saveAll(anyList());
        verify(jdbcTemplate, never()).batchUpdate(anyString(), anyList());
    }
}
