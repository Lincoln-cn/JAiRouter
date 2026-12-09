package org.unreal.modelrouter.auth.security.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.unreal.modelrouter.auth.security.config.properties.AuditConfig;
import org.unreal.modelrouter.common.dto.SecurityAlert;
import org.unreal.modelrouter.common.dto.SecurityReport;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity.RiskLevel;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * AuditLogCleanupTask 单元测试
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AuditLogCleanupTask 测试")
class AuditLogCleanupTaskTest {

    @Mock
    private ExtendedSecurityAuditService auditService;

    private AuditConfig auditConfig;
    private AuditLogCleanupTask cleanupTask;

    @BeforeEach
    void setUp() {
        auditConfig = new AuditConfig();
        auditConfig.setEnabled(true);
        auditConfig.setRetentionDays(90);
        auditConfig.setMaxStorageSizeMb(1000);
        
        cleanupTask = new AuditLogCleanupTask(auditService, auditConfig, alwaysAcquireLock());
    }

    /**
     * 无 Redis 的锁：总是放行。这些用例验证的是清理逻辑本身，多副本排他行为由
     * ScheduledTaskLockTest 覆盖。
     */
    @SuppressWarnings("unchecked")
    private static ScheduledTaskLock alwaysAcquireLock() {
        ObjectProvider<ReactiveStringRedisTemplate> provider = mock(ObjectProvider.class);
        // lenient：部分用例在到达取锁守卫前就提前返回，届时该桩不会被使用
        lenient().when(provider.getIfAvailable()).thenReturn(null);
        return new ScheduledTaskLock(provider, true);
    }

    @Nested
    @DisplayName("cleanupExpiredAuditLogs 测试")
    class CleanupExpiredAuditLogsTests {

        @Test
        @DisplayName("#1663 第 2 条：取不到跨副本锁时不执行清理")
        void cleanupSkippedWhenLockNotAcquired() {
            ScheduledTaskLock denied = mock(ScheduledTaskLock.class);
            when(denied.tryAcquire(anyString(), any())).thenReturn(false);
            AuditLogCleanupTask guarded = new AuditLogCleanupTask(auditService, auditConfig, denied);

            guarded.cleanupExpiredAuditLogs();

            verify(auditService, never()).cleanupExpiredLogs(anyInt(), any());
            verify(denied).tryAcquire(eq("audit.cleanup"), any());
        }

        @Test
        @DisplayName("清理过期审计日志 - 成功")
        void testCleanupExpiredAuditLogs_Success() {
            // Arrange
            when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(100L));

            // Act
            cleanupTask.cleanupExpiredAuditLogs();

            // Assert - 验证各风险等级的清理被调用
            verify(auditService, atLeastOnce()).cleanupExpiredLogs(anyInt(), any());
        }

        @Test
        @DisplayName("清理过期审计日志 - LOW 风险等级")
        void testCleanupExpiredAuditLogs_LowRisk() {
            // Arrange
            when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(50L));

            // Act
            cleanupTask.cleanupExpiredAuditLogs();

            // Assert
            verify(auditService).cleanupExpiredLogs(30, List.of(RiskLevel.LOW)); // LOW 默认30天，只删 LOW
        }

        @Test
        @DisplayName("清理过期审计日志 - MEDIUM 风险等级")
        void testCleanupExpiredAuditLogs_MediumRisk() {
            // Arrange
            when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(30L));

            // Act
            cleanupTask.cleanupExpiredAuditLogs();

            // Assert
            verify(auditService).cleanupExpiredLogs(90, List.of(RiskLevel.MEDIUM)); // MEDIUM 默认90天，只删 MEDIUM
        }

        @Test
        @DisplayName("清理过期审计日志 - HIGH 风险等级")
        void testCleanupExpiredAuditLogs_HighRisk() {
            // Arrange
            when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(10L));

            // Act
            cleanupTask.cleanupExpiredAuditLogs();

            // Assert
            verify(auditService).cleanupExpiredLogs(365, List.of(RiskLevel.HIGH)); // HIGH 默认365天，只删 HIGH
        }

        @Test
        @DisplayName("清理过期审计日志 - CRITICAL 风险等级")
        void testCleanupExpiredAuditLogs_CriticalRisk() {
            // Arrange
            when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(5L));

            // Act
            cleanupTask.cleanupExpiredAuditLogs();

            // Assert
            verify(auditService).cleanupExpiredLogs(730, List.of(RiskLevel.CRITICAL)); // CRITICAL 默认730天，只删 CRITICAL
        }

        @Test
        @DisplayName("清理过期审计日志 - 异常处理")
        void testCleanupExpiredAuditLogs_Exception() {
            // Arrange
            when(auditService.cleanupExpiredLogs(anyInt(), any()))
                    .thenReturn(Mono.error(new RuntimeException("Database error")));

            // Act & Assert - 不应抛出异常
            assertDoesNotThrow(() -> cleanupTask.cleanupExpiredAuditLogs());
        }
    }

    @Nested
    @DisplayName("checkStorageSize 测试")
    class CheckStorageSizeTests {

        @Test
        @DisplayName("检查存储空间 - 未超限")
        void testCheckStorageSize_UnderLimit() {
            // Arrange
            auditConfig.setMaxStorageSizeMb(1000); // 1000MB 限制

            // Act
            cleanupTask.checkStorageSize();

            // Assert - 不应触发紧急清理
            verify(auditService, never()).cleanupExpiredLogs(anyInt());
            verify(auditService, never()).cleanupExpiredLogs(anyInt(), any());
        }

        @Test
        @DisplayName("检查存储空间 - 未配置限制")
        void testCheckStorageSize_NoLimit() {
            // Arrange
            auditConfig.setMaxStorageSizeMb(0); // 不限制

            // Act
            cleanupTask.checkStorageSize();

            // Assert - 不应调用任何清理
            verify(auditService, never()).cleanupExpiredLogs(anyInt());
            verify(auditService, never()).cleanupExpiredLogs(anyInt(), any());
        }

        @Test
        @DisplayName("检查存储空间 - 小于50MB的上限不触发紧急清理（存储大小测量未实现）")
        void testCheckStorageSize_SmallLimitDoesNotTriggerCleanup() {
            // Arrange
            // 旧实现硬编码返回 50，导致 maxStorageSizeMb=30 时每小时误触发紧急清理；
            // 真实大小测量未实现时必须跳过判断，而不是拿假值比较
            auditConfig.setMaxStorageSizeMb(30);
            // 给两个重载都打桩：若紧急清理被误触发，红文应直接展示误触发的调用而不是 mock NPE
            lenient().when(auditService.cleanupExpiredLogs(anyInt())).thenReturn(Mono.just(0L));
            lenient().when(auditService.cleanupExpiredLogs(anyInt(), any())).thenReturn(Mono.just(0L));

            // Act
            cleanupTask.checkStorageSize();

            // Assert
            verify(auditService, never()).cleanupExpiredLogs(anyInt());
            verify(auditService, never()).cleanupExpiredLogs(anyInt(), any());
        }
    }

    @Nested
    @DisplayName("generateDailyReport 测试")
    class GenerateDailyReportTests {

        @Test
        @DisplayName("生成每日报告 - 成功")
        void testGenerateDailyReport_Success() {
            // Arrange
            SecurityReport report = new SecurityReport();
            report.setTotalJwtOperations(100L);
            report.setTotalApiKeyOperations(50L);
            report.setFailedAuthentications(5L);
            report.setSuspiciousActivities(2L);
            report.setAlerts(new ArrayList<>());

            when(auditService.generateSecurityReport(any(LocalDateTime.class), any(LocalDateTime.class)))
                    .thenReturn(Mono.just(report));

            // Act
            cleanupTask.generateDailyReport();

            // Assert
            verify(auditService).generateSecurityReport(any(LocalDateTime.class), any(LocalDateTime.class));
        }

        @Test
        @DisplayName("生成每日报告 - 包含告警")
        void testGenerateDailyReport_WithAlerts() {
            // Arrange
            SecurityReport report = new SecurityReport();
            report.setTotalJwtOperations(100L);
            report.setTotalApiKeyOperations(50L);
            report.setFailedAuthentications(5L);
            report.setSuspiciousActivities(2L);
            SecurityAlert alert1 = new SecurityAlert("AUTH_FAILURE", "Multiple auth failures", "user-001", "192.168.1.1", LocalDateTime.now());
            SecurityAlert alert2 = new SecurityAlert("SUSPICIOUS", "Suspicious activity detected", "user-002", "192.168.1.2", LocalDateTime.now());
            report.setAlerts(List.of(alert1, alert2));

            when(auditService.generateSecurityReport(any(LocalDateTime.class), any(LocalDateTime.class)))
                    .thenReturn(Mono.just(report));

            // Act
            cleanupTask.generateDailyReport();

            // Assert
            verify(auditService).generateSecurityReport(any(LocalDateTime.class), any(LocalDateTime.class));
        }

        @Test
        @DisplayName("生成每日报告 - 异常处理")
        void testGenerateDailyReport_Exception() {
            // Arrange
            when(auditService.generateSecurityReport(any(LocalDateTime.class), any(LocalDateTime.class)))
                    .thenReturn(Mono.error(new RuntimeException("Report generation failed")));

            // Act & Assert - 不应抛出异常
            assertDoesNotThrow(() -> cleanupTask.generateDailyReport());
        }
    }

    @Nested
    @DisplayName("配置测试")
    class ConfigurationTests {

        @Test
        @DisplayName("验证默认保留策略")
        void testDefaultRetentionPolicies() {
            // Assert
            assertEquals(30, auditConfig.getRetentionDaysByRiskLevel("LOW"));
            assertEquals(90, auditConfig.getRetentionDaysByRiskLevel("MEDIUM"));
            assertEquals(365, auditConfig.getRetentionDaysByRiskLevel("HIGH"));
            assertEquals(730, auditConfig.getRetentionDaysByRiskLevel("CRITICAL"));
        }

        @Test
        @DisplayName("验证未知风险等级使用默认保留天数")
        void testUnknownRiskLevelUsesDefault() {
            // Assert
            assertEquals(90, auditConfig.getRetentionDaysByRiskLevel("UNKNOWN"));
        }
    }
}
