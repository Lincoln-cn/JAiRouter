package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsQueryService;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsViews;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleRepository;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleStateRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 告警规则评估服务：窗口计算、指标值映射、scope 过滤、状态行初始化与错误隔离
 * （v3.13 主题 A2，issue #2164）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AlertRuleEvaluationService：评估轮、指标窗口、范围过滤与错误隔离")
class AlertRuleEvaluationServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 2, 12, 0, 0);
    private static final Clock CLOCK = Clock.fixed(NOW.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());

    @Mock
    private AlertRuleRepository ruleRepository;

    @Mock
    private AlertRuleStateRepository stateRepository;

    @Mock
    private BusinessMetricsQueryService metricsQueryService;

    @Mock
    private AlertRuleTransitionWriter transitionWriter;

    @Mock
    private AlertRuleMetrics alertRuleMetrics;

    private AlertRuleEvaluationService service;

    @BeforeEach
    void setUp() {
        service = new AlertRuleEvaluationService(ruleRepository, stateRepository, metricsQueryService,
                transitionWriter, alertRuleMetrics, CLOCK);
    }

    private static AlertRuleEntity rule(final long id, final String metric, final String scopeType,
                                        final String scopeValue, final String currency) {
        return AlertRuleEntity.builder()
                .id(id).name("rule-" + id).metric(metric).operator("GT").threshold(new BigDecimal("10"))
                .windowSeconds(300).forSeconds(0).cooldownSeconds(0).severity("WARNING").enabled(true)
                .scopeType(scopeType).scopeValue(scopeValue).currency(currency).build();
    }

    private static AlertRuleStateEntity state(final long ruleId, final String stateName) {
        return AlertRuleStateEntity.builder().ruleId(ruleId).state(stateName).version(2L).build();
    }

    private static BusinessMetricsQueryService.QueryResult<BusinessMetricsViews.Summary> summary(
            final String key, final Object value, final long sampleCount) {
        BusinessMetricsViews.Summary data = new BusinessMetricsViews.Summary(
                new BusinessMetricsViews.Range("f", "t", "f", "t", false), null,
                Map.of(key, new BusinessMetricsViews.MetricValue(value, sampleCount, "percent")));
        return new BusinessMetricsQueryService.QueryResult<>(data, Map.of());
    }

    @Test
    @DisplayName("评估启用规则：summary 窗口 [now-window_seconds, now)、值转 BigDecimal、交状态机并写迁移")
    void evaluatesEnabledRulesAndAppliesTransition() {
        AlertRuleEntity r = rule(1L, "ERROR_RATE", "GLOBAL", null, null);
        AlertRuleStateEntity ok = state(1L, "OK");
        when(ruleRepository.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(r));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(ok));
        when(metricsQueryService.summary(eq("error_rate"), eq("2027-01-02T11:55:00"),
                eq("2027-01-02T12:00:00"), eq(List.of()), isNull(), eq(DataScope.unrestricted())))
                .thenReturn(summary("error_rate", 20L, 5L));

        service.evaluateEnabledRules();

        ArgumentCaptor<AlertRuleStateMachine.Transition> captor =
                ArgumentCaptor.forClass(AlertRuleStateMachine.Transition.class);
        verify(transitionWriter).applyTransition(eq(r), eq(ok), captor.capture(),
                eq(NOW.minusSeconds(300)), eq(NOW), eq(NOW));
        AlertRuleStateMachine.Transition t = captor.getValue();
        assertEquals("OK", t.expectedState());
        assertEquals(2L, t.expectedVersion());
        assertEquals("FIRING", t.state());
        assertEquals(new BigDecimal("20"), t.lastValue());
        assertEquals(new BigDecimal("20"), t.firingValue());
        assertEquals(5L, t.lastSampleCount());
        assertEquals("FIRING", t.history().eventType());
    }

    @Test
    @DisplayName("scope 过滤：API_KEY/MODEL/PROVIDER/SERVICE_TYPE 映射为指标过滤参数")
    void scopeFiltersMappedToMetricFilters() {
        AlertRuleEntity apiKey = rule(1L, "REQUEST_COUNT", "API_KEY", "k1", null);
        AlertRuleEntity model = rule(2L, "REQUEST_COUNT", "MODEL", "m1", null);
        AlertRuleEntity provider = rule(3L, "REQUEST_COUNT", "PROVIDER", "p1", null);
        AlertRuleEntity serviceType = rule(4L, "REQUEST_COUNT", "SERVICE_TYPE", "chat", null);
        for (long id = 1; id <= 4; id++) {
            when(stateRepository.findByRuleId(id)).thenReturn(Optional.of(state(id, "OK")));
        }
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(summary("request_count", 20L, 5L));

        service.evaluateRule(apiKey, NOW);
        service.evaluateRule(model, NOW);
        service.evaluateRule(provider, NOW);
        service.evaluateRule(serviceType, NOW);

        verify(metricsQueryService).summary(eq("request_count"), anyString(), anyString(),
                eq(List.of("apiKeyId:k1")), isNull(), eq(DataScope.unrestricted()));
        verify(metricsQueryService).summary(eq("request_count"), anyString(), anyString(),
                eq(List.of("model:m1")), isNull(), eq(DataScope.unrestricted()));
        verify(metricsQueryService).summary(eq("request_count"), anyString(), anyString(),
                eq(List.of("provider:p1")), isNull(), eq(DataScope.unrestricted()));
        verify(metricsQueryService).summary(eq("request_count"), anyString(), anyString(),
                eq(List.of("serviceType:chat")), isNull(), eq(DataScope.unrestricted()));
    }

    @Test
    @DisplayName("TOKEN_TOTAL 映射 B1 键 total_tokens；COST_AMOUNT 原样传 currency")
    void tokenAndCostMetricMapping() {
        AlertRuleEntity tokens = rule(1L, "TOKEN_TOTAL", "GLOBAL", null, null);
        AlertRuleEntity cost = rule(2L, "COST_AMOUNT", "GLOBAL", null, "USD");
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state(1L, "OK")));
        when(stateRepository.findByRuleId(2L)).thenReturn(Optional.of(state(2L, "OK")));
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(summary("total_tokens", 100L, 1L))
                .thenReturn(summary("cost_amount", new BigDecimal("3.5"), 1L));

        service.evaluateRule(tokens, NOW);
        service.evaluateRule(cost, NOW);

        verify(metricsQueryService).summary(eq("total_tokens"), anyString(), anyString(),
                eq(List.of()), isNull(), eq(DataScope.unrestricted()));
        verify(metricsQueryService).summary(eq("cost_amount"), anyString(), anyString(),
                eq(List.of()), eq("USD"), eq(DataScope.unrestricted()));
    }

    @Test
    @DisplayName("状态行不存在时原子插入 OK 行并重读")
    void insertsMissingStateRow() {
        AlertRuleEntity r = rule(1L, "ERROR_RATE", "GLOBAL", null, null);
        AlertRuleStateEntity created = state(1L, "OK");
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.empty(), Optional.of(created));
        when(stateRepository.insertInitialState(1L, "OK", NOW)).thenReturn(1);
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(summary("error_rate", 5L, 1L));

        service.evaluateRule(r, NOW);

        verify(stateRepository).insertInitialState(1L, "OK", NOW);
        verify(transitionWriter).applyTransition(eq(r), eq(created), any(), eq(NOW.minusSeconds(300)),
                eq(NOW), eq(NOW));
    }

    @Test
    @DisplayName("并发插入状态行冲突时重读已有行继续评估")
    void insertConflictReloadsExistingState() {
        AlertRuleEntity r = rule(1L, "ERROR_RATE", "GLOBAL", null, null);
        AlertRuleStateEntity existing = state(1L, "PENDING");
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.empty(), Optional.of(existing));
        when(stateRepository.insertInitialState(1L, "OK", NOW))
                .thenThrow(new DataIntegrityViolationException("duplicate state row"));
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(summary("error_rate", 5L, 1L));

        service.evaluateRule(r, NOW);

        verify(transitionWriter).applyTransition(eq(r), eq(existing), any(), any(), any(), any());
    }

    @Test
    @DisplayName("状态行无法创建时抛 IllegalStateException（由 evaluateEnabledRules 的 try/catch 隔离）")
    void missingStateCannotBeCreatedThrows() {
        AlertRuleEntity r = rule(1L, "ERROR_RATE", "GLOBAL", null, null);
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.empty());

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.evaluateRule(r, NOW));
        assertTrue(ex.getMessage().contains("告警规则状态行创建失败"));
    }

    @Test
    @DisplayName("单条规则失败不影响其他规则：第一条未知指标记 warn 跳过，第二条照常评估")
    void singleRuleFailureDoesNotStopOthers() {
        AlertRuleEntity bad = rule(1L, "BOGUS", "GLOBAL", null, null);
        AlertRuleEntity good = rule(2L, "ERROR_RATE", "GLOBAL", null, null);
        when(ruleRepository.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(bad, good));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state(1L, "OK")));
        when(stateRepository.findByRuleId(2L)).thenReturn(Optional.of(state(2L, "OK")));
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(summary("error_rate", 20L, 5L));

        service.evaluateEnabledRules();

        verify(transitionWriter, times(1)).applyTransition(eq(good), any(), any(), any(), any(), any());
        verify(transitionWriter, never()).applyTransition(eq(bad), any(), any(), any(), any(), any());
        verify(alertRuleMetrics).recordEvaluationFailure(1L);
        verify(alertRuleMetrics, never()).recordEvaluationFailure(2L);
        verify(alertRuleMetrics).recordEvaluationDuration(any(java.time.Duration.class));
    }

    @Test
    @DisplayName("指标值缺失/无样本：state machine 收到 null 值 + 0 样本，不触发也不恢复")
    void missingMetricValueTreatedAsNoSamples() {
        AlertRuleEntity r = rule(1L, "ERROR_RATE", "GLOBAL", null, null);
        AlertRuleStateEntity firing = state(1L, "FIRING");
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(firing));
        BusinessMetricsViews.Summary data = new BusinessMetricsViews.Summary(
                new BusinessMetricsViews.Range("f", "t", "f", "t", false), null, Map.of());
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new BusinessMetricsQueryService.QueryResult<>(data, Map.of()));

        service.evaluateRule(r, NOW);

        ArgumentCaptor<AlertRuleStateMachine.Transition> captor =
                ArgumentCaptor.forClass(AlertRuleStateMachine.Transition.class);
        verify(transitionWriter).applyTransition(eq(r), eq(firing), captor.capture(), any(), any(), any());
        assertEquals("FIRING", captor.getValue().state());
        assertNull(captor.getValue().lastValue());
        assertEquals(0L, captor.getValue().lastSampleCount());
        assertNull(captor.getValue().history());
    }

    @Test
    @DisplayName("非数字指标值、未知 scope、缺失 scopeValue 均抛 IllegalStateException")
    void invalidMetricOrScopeThrows() {
        AlertRuleEntity r = rule(1L, "ERROR_RATE", "GLOBAL", null, null);
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state(1L, "OK")));
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(summary("error_rate", "not-a-number", 1L));
        assertThrows(IllegalStateException.class, () -> service.evaluateRule(r, NOW));

        AlertRuleEntity badScope = rule(2L, "ERROR_RATE", "BOGUS", null, null);
        when(stateRepository.findByRuleId(2L)).thenReturn(Optional.of(state(2L, "OK")));
        assertThrows(IllegalStateException.class, () -> service.evaluateRule(badScope, NOW));

        AlertRuleEntity missingValue = rule(3L, "ERROR_RATE", "MODEL", null, null);
        when(stateRepository.findByRuleId(3L)).thenReturn(Optional.of(state(3L, "OK")));
        assertThrows(IllegalStateException.class, () -> service.evaluateRule(missingValue, NOW));
    }

    @Test
    @DisplayName("window_seconds 为 null 时窗口退化为 [now, now)")
    void nullWindowSecondsDegradesToEmptyWindow() {
        AlertRuleEntity r = rule(1L, "ERROR_RATE", "GLOBAL", null, null);
        r.setWindowSeconds(null);
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state(1L, "OK")));
        when(metricsQueryService.summary(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(summary("error_rate", 20L, 1L));

        service.evaluateRule(r, NOW);

        verify(metricsQueryService).summary(eq("error_rate"), eq("2027-01-02T12:00:00"),
                eq("2027-01-02T12:00:00"), eq(List.of()), isNull(), eq(DataScope.unrestricted()));
    }
}
