package org.unreal.modelrouter.auth.security.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.unreal.modelrouter.auth.security.config.properties.AuditConfig;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity.RiskLevel;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1345：清理任务必须按风险等级区分删除范围。
 *
 * <p>此前 {@code cleanupByRiskLevel} 调用旧签名 {@code cleanupExpiredLogs(retentionDays)}，
 * 而实现把删除范围写死为 {@code [LOW, MEDIUM]}，导致：LOW（30 天）的调用把 30 天前的
 * MEDIUM 一并删掉（MEDIUM 的 90 天保留期失效），HIGH/CRITICAL 因不在删除范围内而永久保留。</p>
 *
 * <p>本类用 Mockito 断言 {@code SecurityAuditService}（经 {@code ExtendedSecurityAuditService}）
 * 收到的删除范围：每个风险等级一次调用、只携带自己。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AuditLogCleanupTask 风险等级区分删除范围测试")
class AuditLogCleanupRiskLevelTest {

    @Mock
    private ExtendedSecurityAuditService auditService;

    @Mock
    private AuditLogStorageSizeProvider storageSizeProvider;

    private AuditConfig auditConfig;
    private AuditLogCleanupTask cleanupTask;

    @BeforeEach
    void setUp() {
        auditConfig = new AuditConfig();
        auditConfig.setEnabled(true);
        auditConfig.setRetentionDays(90);
        cleanupTask = new AuditLogCleanupTask(auditService, auditConfig, alwaysAcquireLock(), storageSizeProvider);
    }

    /**
     * 无 Redis 的锁：总是放行。这些用例验证的是清理逻辑本身，多副本排他行为由
     * ScheduledTaskLockTest 覆盖。
     */
    @SuppressWarnings("unchecked")
    private static ScheduledTaskLock alwaysAcquireLock() {
        ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
        lenient().when(provider.getIfAvailable()).thenReturn(null);
        return new ScheduledTaskLock(provider, true);
    }

    @Test
    @DisplayName("四个风险等级各自传入正确的单元素集合与保留天数")
    void cleanupExpiredAuditLogs_eachRiskLevelGetsOwnSingleLevelSet() {
        // Arrange
        lenient().when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(1L));

        // Act
        cleanupTask.cleanupExpiredAuditLogs();

        // Assert
        verify(auditService).cleanupExpiredLogs(30, List.of(RiskLevel.LOW));
        verify(auditService).cleanupExpiredLogs(90, List.of(RiskLevel.MEDIUM));
        verify(auditService).cleanupExpiredLogs(365, List.of(RiskLevel.HIGH));
        verify(auditService).cleanupExpiredLogs(730, List.of(RiskLevel.CRITICAL));
    }

    @Test
    @DisplayName("关键断言：MEDIUM 不再被 LOW 的调用连带删除")
    void lowCallDoesNotCarryMedium() {
        // Arrange
        lenient().when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(1L));

        // Act
        cleanupTask.cleanupExpiredAuditLogs();

        // Assert - 两次调用必须都发生，且各自只含自己的风险等级
        verify(auditService).cleanupExpiredLogs(30, List.of(RiskLevel.LOW));
        verify(auditService).cleanupExpiredLogs(90, List.of(RiskLevel.MEDIUM));
        // 不允许出现旧形态：LOW 的天数带着 [LOW, MEDIUM] 一起删
        verify(auditService, never()).cleanupExpiredLogs(30, List.of(RiskLevel.LOW, RiskLevel.MEDIUM));
    }

    @Test
    @DisplayName("每次调用的删除范围恰好是单个风险等级")
    void everyCallCarriesExactlyOneRiskLevel() {
        // Arrange
        lenient().when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(1L));

        // Act
        cleanupTask.cleanupExpiredAuditLogs();

        // Assert
        verify(auditService, times(4))
                .cleanupExpiredLogs(anyInt(), argThat(levels -> levels != null && levels.size() == 1));
    }

    @Test
    @DisplayName("单个风险等级清理失败不抛出异常")
    void cleanupByRiskLevel_failureIsSwallowed() {
        // Arrange
        lenient().when(auditService.cleanupExpiredLogs(anyInt(), any()))
                .thenReturn(Mono.error(new RuntimeException("Database error")));

        // Act & Assert
        assertDoesNotThrow(() -> cleanupTask.cleanupExpiredAuditLogs());
    }

    @Test
    @DisplayName("缺陷 #1346：maxStorageSizeMb=30 时不得触发任何清理（大小未知不参与超限判断）")
    void checkStorageSize_smallLimitDoesNotTriggerCleanup() {
        // Arrange
        auditConfig.setMaxStorageSizeMb(30);
        // 给两个重载都打桩：若紧急清理被误触发，红文应直接展示误触发的调用而不是 mock NPE
        lenient().when(auditService.cleanupExpiredLogs(anyInt())).thenReturn(Mono.just(0L));
        lenient().when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(0L));

        // Act
        cleanupTask.checkStorageSize();

        // Assert - 真实大小测量未实现（返回 0 = 未知），绝不能据此触发紧急清理
        verify(auditService, never()).cleanupExpiredLogs(anyInt());
        verify(auditService, never()).cleanupExpiredLogs(anyInt(), any());
    }
}
