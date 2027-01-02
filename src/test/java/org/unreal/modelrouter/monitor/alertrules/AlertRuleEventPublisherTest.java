package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 告警事件出口：结构化日志字段、Prometheus 计数与异常隔离（v3.13 主题 A3，issue #2165）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AlertRuleEventPublisher：结构化日志与指标事件")
class AlertRuleEventPublisherTest {

    private static final LocalDateTime WINDOW_START = LocalDateTime.of(2027, 1, 2, 11, 55);
    private static final LocalDateTime WINDOW_END = LocalDateTime.of(2027, 1, 2, 12, 0);

    @Mock
    private StructuredLogger structuredLogger;

    @Mock
    private AlertRuleMetrics metrics;

    private AlertRuleEventPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new AlertRuleEventPublisher(structuredLogger, metrics);
    }

    private static AlertRuleEntity rule() {
        return AlertRuleEntity.builder()
                .id(7L).name("错误率过高").metric("ERROR_RATE").operator("GTE")
                .threshold(new BigDecimal("10")).windowSeconds(300).forSeconds(60).cooldownSeconds(120)
                .severity("CRITICAL").enabled(true).scopeType("MODEL").scopeValue("gpt-x").build();
    }

    @Test
    @DisplayName("publishFired：计数事件 firing、日志事件 alert_rule_fired 与完整字段")
    void publishFiredEmitsCounterAndLog() {
        publisher.publishFired(rule(), new BigDecimal("12.5"), WINDOW_START, WINDOW_END);

        verify(metrics).recordEvent(7L, "CRITICAL", "firing");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(structuredLogger).logBusinessEvent(eq("alert_rule_fired"), captor.capture(), isNull());
        Map<String, Object> data = captor.getValue();
        assertEquals(7L, data.get("ruleId"));
        assertEquals("错误率过高", data.get("ruleName"));
        assertEquals("CRITICAL", data.get("severity"));
        assertEquals("ERROR_RATE", data.get("metric"));
        assertEquals(new BigDecimal("12.5"), data.get("value"));
        assertEquals(new BigDecimal("10"), data.get("threshold"));
        assertEquals("GTE", data.get("operator"));
        assertEquals(300, data.get("windowSeconds"));
        assertEquals(60, data.get("forSeconds"));
        assertEquals("2027-01-02T11:55:00", data.get("windowStart"));
        assertEquals("2027-01-02T12:00:00", data.get("windowEnd"));
        assertEquals("MODEL", data.get("scopeType"));
        assertEquals("gpt-x", data.get("scopeValue"));
    }

    @Test
    @DisplayName("publishResolved / publishRepeat：各自的事件名与计数标签")
    void resolvedAndRepeatNames() {
        publisher.publishResolved(rule(), new BigDecimal("3"), WINDOW_START, WINDOW_END);
        publisher.publishRepeat(rule(), new BigDecimal("12"), WINDOW_START, WINDOW_END);

        verify(metrics).recordEvent(7L, "CRITICAL", "resolved");
        verify(metrics).recordEvent(7L, "CRITICAL", "repeat");
        verify(structuredLogger).logBusinessEvent(eq("alert_rule_resolved"), anyMap(), isNull());
        verify(structuredLogger).logBusinessEvent(eq("alert_rule_repeat"), anyMap(), isNull());
    }

    @Test
    @DisplayName("空时间字段序列化为 null")
    void nullWindowTimes() {
        publisher.publishFired(rule(), null, null, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(structuredLogger).logBusinessEvent(eq("alert_rule_fired"), captor.capture(), isNull());
        assertNull(captor.getValue().get("windowStart"));
        assertNull(captor.getValue().get("windowEnd"));
        assertNull(captor.getValue().get("value"));
    }

    @Test
    @DisplayName("指标异常不影响结构化日志；日志异常不外抛")
    void failuresAreIsolated() {
        doThrow(new IllegalStateException("meter boom")).when(metrics)
                .recordEvent(any(), any(), any());
        doThrow(new IllegalStateException("log boom")).when(structuredLogger)
                .logBusinessEvent(any(), any(), any());

        assertDoesNotThrow(() -> publisher.publishFired(rule(), BigDecimal.ONE, WINDOW_START, WINDOW_END));

        verify(structuredLogger).logBusinessEvent(eq("alert_rule_fired"), anyMap(), isNull());
    }

    @Test
    @DisplayName("updateState / removeRule 委托指标组件，异常只记日志")
    void delegateAndIsolateStateOperations() {
        publisher.updateState(rule(), "FIRING");
        verify(metrics).updateState(7L, "CRITICAL", "FIRING");

        publisher.removeRule(7L);
        verify(metrics).removeRule(7L);

        doThrow(new IllegalStateException("boom")).when(metrics).updateState(any(), any(), any());
        doThrow(new IllegalStateException("boom")).when(metrics).removeRule(any());
        assertDoesNotThrow(() -> publisher.updateState(rule(), "FIRING"));
        assertDoesNotThrow(() -> publisher.removeRule(7L));
    }

    @Test
    @DisplayName("指标为空 ruleId 时各方法直接忽略且不触碰日志")
    void nullRuleIdIgnored() {
        AlertRuleEntity noId = rule();
        noId.setId(null);
        assertDoesNotThrow(() -> publisher.updateState(noId, "FIRING"));
        publisher.removeRule(null);

        verifyNoInteractions(structuredLogger);
    }
}
