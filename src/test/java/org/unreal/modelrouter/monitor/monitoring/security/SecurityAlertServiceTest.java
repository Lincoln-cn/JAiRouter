package org.unreal.modelrouter.monitor.monitoring.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #283 / #285：告警判据必须落在正确的枚举类型上，且在存储侧计数（不受取回条数限制）。
 * #292：出口 = 指标 + 日志（不再发布无人订阅的仓内事件），因此断言落在指标上。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SecurityAlertService：告警判据取数与出口")
class SecurityAlertServiceTest {

    private static final String CLIENT_IP = "10.0.0.9";

    @Mock
    private SecurityAuditService auditService;

    @Mock
    private SecurityMetrics securityMetrics;

    private SecurityAlertService alertService;

    private SecurityAlertProperties properties;

    @Mock
    private ScheduledTaskLock taskLock;

    @BeforeEach
    void setUp() {
        properties = new SecurityAlertProperties();
        alertService = new SecurityAlertService(auditService, securityMetrics, properties, taskLock);
        // 触发告警时会落一条审计事件（#291 的数据源）；未触发的用例用不到这个 stub
        lenient().when(auditService.recordEvent(any(SecurityAuditEvent.class))).thenReturn(Mono.empty());
        // 默认取得冷却锁（#300 的跨副本冷却）；被占用的用例自行覆盖
        lenient().when(taskLock.tryAcquire(anyString(), any(Duration.class))).thenReturn(true);
    }

    @Test
    @DisplayName("冷却窗口被占用（其他副本正在处理/本副本刚触发过）⇒ 不产指标、不写审计事件（#300）")
    void alertWithinCooldown_isSuppressed() {
        when(auditService.shouldTriggerAlert(AuditEventType.AUTHENTICATION_FAILED.name(), 5, 5))
                .thenReturn(Mono.just(true));
        when(taskLock.tryAcquire(anyString(), any(Duration.class))).thenReturn(false);

        alertService.checkAuthenticationFailureAlert(CLIENT_IP, "bad credentials").block();

        verify(securityMetrics, never()).recordSecurityViolation(anyString(), anyString());
        verify(auditService, never()).recordEvent(any(SecurityAuditEvent.class));
    }

    @Test
    @DisplayName("冷却锁按告警类型分键，且周期取自配置的 cooldown-minutes（#300 + #288）")
    void cooldownLock_usesConfiguredPeriodPerAlertType() {
        properties.getThresholds().setCooldownMinutes(7);
        when(auditService.shouldTriggerAlert(AuditEventType.AUTHENTICATION_FAILED.name(), 5, 5))
                .thenReturn(Mono.just(true));

        alertService.checkAuthenticationFailureAlert(CLIENT_IP, "bad credentials").block();

        verify(taskLock).tryAcquire(eq("security-alert-cooldown:AUTH_FAILURE_SPIKE"), eq(Duration.ofMinutes(7)));
        verify(securityMetrics).recordSecurityViolation("AUTH_FAILURE_SPIKE", "HIGH");
    }

    @Test
    @DisplayName("告警触发会落一条 SECURITY_ALERT 审计事件（#291 的计数数据源）")
    void alertTriggered_recordsSecurityAlertAuditEvent() {
        when(auditService.shouldTriggerAlert(AuditEventType.AUTHENTICATION_FAILED.name(), 5, 5))
                .thenReturn(Mono.just(true));

        alertService.checkAuthenticationFailureAlert(CLIENT_IP, "bad credentials").block();

        final ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
        verify(auditService).recordEvent(captor.capture());
        assertEquals(AuditEventType.SECURITY_ALERT.name(), captor.getValue().getEventType());
        assertEquals("AUTH_FAILURE_SPIKE", captor.getValue().getAction());
        assertEquals("HIGH", captor.getValue().getAdditionalData().get("severity"));
    }

    @Test
    @DisplayName("审计写入失败只 warn 一次且不影响告警主流程（#1393）")
    void auditWriteFailure_warnsAndKeepsAlertFlow() {
        when(auditService.shouldTriggerAlert(AuditEventType.AUTHENTICATION_FAILED.name(), 5, 5))
                .thenReturn(Mono.just(true));
        when(auditService.recordEvent(any(SecurityAuditEvent.class)))
                .thenReturn(Mono.error(new RuntimeException("audit store down")));

        final Logger appLogger = (Logger) LoggerFactory.getLogger(SecurityAlertService.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        appLogger.addAppender(appender);
        try {
            assertDoesNotThrow(() -> alertService.checkAuthenticationFailureAlert(CLIENT_IP, "bad credentials").block());
            // 主流程继续：审计写入失败不得阻断告警（指标仍按契约记下）
            verify(securityMetrics).recordSecurityViolation("AUTH_FAILURE_SPIKE", "HIGH");
            // 审计写入失败必须 warn（可定位），不得降级为 debug
            final boolean warned = appender.list.stream().anyMatch(e ->
                    e.getLevel() == Level.WARN && e.getFormattedMessage().contains("安全告警审计事件写入失败"));
            assertTrue(warned, "审计写入失败必须 warn（#1393）");
        } finally {
            appLogger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("近 24 小时告警数按 SECURITY_ALERT 类型在存储侧计数")
    void countAlertsLast24Hours_countsSecurityAlertEvents() {
        when(auditService.countEvents(any(LocalDateTime.class), any(LocalDateTime.class),
                anyList(), any(), any())).thenReturn(Mono.just(7L));

        assertEquals(7L, alertService.countAlertsLast24Hours().block());

        assertEquals(List.of(AuditEventType.SECURITY_ALERT), capturedTypes());
    }

    @Test
    @DisplayName("阈值来自配置面（改配置即改判据，不再有类内常量）")
    void thresholds_comeFromConfiguration() {
        properties.getThresholds().setAuthenticationFailureCount(9);
        properties.getThresholds().setAuthenticationFailureWindowMinutes(30);
        when(auditService.shouldTriggerAlert("AUTHENTICATION_FAILED", 30, 9)).thenReturn(Mono.just(true));

        alertService.checkAuthenticationFailureAlert(CLIENT_IP, "bad credentials").block();

        verify(auditService).shouldTriggerAlert("AUTHENTICATION_FAILED", 30, 9);
        verify(securityMetrics).recordSecurityViolation("AUTH_FAILURE_SPIKE", "HIGH");
    }

    @Test
    @DisplayName("认证失败告警按 AUTHENTICATION_FAILED 取数（不是枚举里不存在的 AUTHENTICATION_FAILURE）")
    void authenticationFailureAlert_countsFailedAuthenticationEvents() {
        when(auditService.shouldTriggerAlert(AuditEventType.AUTHENTICATION_FAILED.name(), 5, 5))
                .thenReturn(Mono.just(true));

        alertService.checkAuthenticationFailureAlert(CLIENT_IP, "bad credentials").block();

        verify(auditService).shouldTriggerAlert("AUTHENTICATION_FAILED", 5, 5);
        verify(securityMetrics).recordSecurityViolation("AUTH_FAILURE_SPIKE", "HIGH");
    }

    @Test
    @DisplayName("可疑 IP 告警把 IP 条件交给存储侧计数")
    void suspiciousIpAlert_countsByIpInStorage() {
        when(auditService.countEvents(any(LocalDateTime.class), any(LocalDateTime.class),
                anyList(), eq(CLIENT_IP), any())).thenReturn(Mono.just(10L));

        alertService.checkSuspiciousIpAlert(CLIENT_IP).block();

        assertEquals(List.of(AuditEventType.AUTHENTICATION_FAILED), capturedTypes());
        verify(securityMetrics).recordSecurityViolation("SUSPICIOUS_IP_ACTIVITY", "HIGH");
    }

    @Test
    @DisplayName("可疑 IP 低于阈值时不告警")
    void suspiciousIpAlert_belowThreshold_doesNotAlert() {
        when(auditService.countEvents(any(LocalDateTime.class), any(LocalDateTime.class),
                anyList(), eq(CLIENT_IP), any())).thenReturn(Mono.just(9L));

        alertService.checkSuspiciousIpAlert(CLIENT_IP).block();

        verify(securityMetrics, never()).recordSecurityViolation(anyString(), anyString());
    }

    @Test
    @DisplayName("脱敏异常按 DATA_SANITIZATION 取数（该类型此前在枚举里不存在，判据恒为 0）")
    void sanitizationAnomalyAlert_countsSanitizationEvents() {
        when(auditService.countEvents(any(LocalDateTime.class), any(LocalDateTime.class),
                anyList(), any(), any())).thenReturn(Mono.just(100L));

        alertService.checkSanitizationAnomalyAlert().block();

        assertEquals(List.of(AuditEventType.DATA_SANITIZATION), capturedTypes());
        verify(securityMetrics).recordSecurityViolation("SANITIZATION_ANOMALY", "MEDIUM");
    }

    @Test
    @DisplayName("JWT 异常按 JWT 类型 + 失败条件取数（不再取回 100 条任意事件后在内存里筛）")
    void jwtAnomalyAlert_countsJwtFailures() {
        when(auditService.countEvents(any(LocalDateTime.class), any(LocalDateTime.class),
                anyList(), any(), any())).thenReturn(Mono.just(20L));

        alertService.checkJwtAnomalyAlert().block();

        final List<AuditEventType> types = capturedTypes();
        assertTrue(types.contains(AuditEventType.JWT_TOKEN_VALIDATED), "应包含 JWT 类型");
        assertTrue(types.contains(AuditEventType.JWT_TOKEN_EXPIRED), "应包含 JWT 类型");
        assertFalse(types.contains(AuditEventType.SYSTEM_MAINTENANCE), "不得落在回退类型上");
        verify(securityMetrics).recordSecurityViolation("JWT_ANOMALY", "MEDIUM");
    }

    @Test
    @DisplayName("连续两次触发：冷却锁第二次未取得 ⇒ 只产一次指标（#300 的跨副本冷却语义）")
    void repeatedAlert_secondTriggerIsSuppressedByCooldownLock() {
        when(auditService.countEvents(any(LocalDateTime.class), any(LocalDateTime.class),
                anyList(), any(), any())).thenReturn(Mono.just(100L));
        // 第一次取得锁、第二次被占用（等价于同一副本冷却窗口内 / 其他副本已触发）
        when(taskLock.tryAcquire(anyString(), any(Duration.class))).thenReturn(true, false);

        alertService.checkSanitizationAnomalyAlert().block();
        alertService.checkSanitizationAnomalyAlert().block();

        verify(securityMetrics, times(1)).recordSecurityViolation(anyString(), anyString());
        verify(taskLock, times(2)).tryAcquire(anyString(), any(Duration.class));
    }

    @SuppressWarnings("unchecked")
    private List<AuditEventType> capturedTypes() {
        final ArgumentCaptor<List<AuditEventType>> captor = ArgumentCaptor.forClass(List.class);
        verify(auditService).countEvents(any(LocalDateTime.class), any(LocalDateTime.class),
                captor.capture(), any(), any());
        return captor.getValue();
    }
}
