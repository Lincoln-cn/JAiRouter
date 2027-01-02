package org.unreal.modelrouter.monitor.alertrules;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.MonitoringProperties;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 告警规则 Prometheus 指标出口（v3.13 主题 A3，issue #2165）。
 */
@DisplayName("AlertRuleMetrics：状态 Gauge、事件计数、失败计数与评估耗时")
class AlertRuleMetricsTest {

    private SimpleMeterRegistry registry;
    private MonitoringProperties properties;
    private AlertRuleMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        properties = new MonitoringProperties();
        metrics = new AlertRuleMetrics(registry, properties);
    }

    @Test
    @DisplayName("默认前缀：Gauge 名称 jairouter_alert_rule_state，状态码映射 0/1/2")
    void stateGaugeRegistersWithDefaultPrefix() {
        metrics.updateState(1L, "WARNING", "OK");
        metrics.updateState(2L, "WARNING", "PENDING");
        metrics.updateState(3L, "CRITICAL", "FIRING");

        assertEquals(0d, gauge(1L, "WARNING").value());
        assertEquals(1d, gauge(2L, "WARNING").value());
        assertEquals(2d, gauge(3L, "CRITICAL").value());
    }

    @Test
    @DisplayName("RESOLVED 与 OK 同为 0；状态更新复用同一个 Gauge")
    void stateUpdateReusesGauge() {
        metrics.updateState(1L, "WARNING", "FIRING");
        Gauge before = gauge(1L, "WARNING");
        metrics.updateState(1L, "WARNING", "RESOLVED");
        Gauge after = gauge(1L, "WARNING");

        assertEquals(0d, after.value());
        assertEquals(before.getId(), after.getId());
    }

    @Test
    @DisplayName("severity 变化：先注销旧 Gauge 再按新标签注册")
    void severityChangeReplacesGauge() {
        metrics.updateState(1L, "WARNING", "FIRING");
        metrics.updateState(1L, "CRITICAL", "FIRING");

        assertNull(gauge(1L, "WARNING"));
        assertEquals(2d, gauge(1L, "CRITICAL").value());
    }

    @Test
    @DisplayName("空 severity 归一为 UNKNOWN；空 ruleId 忽略")
    void nullSeverityBecomesUnknown() {
        metrics.updateState(null, "WARNING", "FIRING");
        metrics.updateState(1L, null, "PENDING");

        assertEquals(1d, gauge(1L, "UNKNOWN").value());
        assertNull(registry.find("jairouter_alert_rule_state").tag("rule_id", "null").gauge());
    }

    @Test
    @DisplayName("removeRule 注销该规则的 Gauge")
    void removeRuleUnregistersGauge() {
        metrics.updateState(1L, "WARNING", "FIRING");
        metrics.updateState(2L, "WARNING", "FIRING");

        metrics.removeRule(1L);

        assertNull(gauge(1L, "WARNING"));
        assertEquals(2d, gauge(2L, "WARNING").value());
    }

    @Test
    @DisplayName("monitoring.prefix 决定指标前缀：自定义取 <prefix>_，空串不加下划线")
    void customAndBlankPrefix() {
        properties.setPrefix("custom");
        AlertRuleMetrics custom = new AlertRuleMetrics(registry, properties);
        custom.updateState(1L, "WARNING", "FIRING");
        assertNotNull(registry.find("custom_alert_rule_state").tags("rule_id", "1", "severity", "WARNING").gauge());

        properties.setPrefix("");
        SimpleMeterRegistry blankRegistry = new SimpleMeterRegistry();
        AlertRuleMetrics blank = new AlertRuleMetrics(blankRegistry, properties);
        blank.updateState(1L, "WARNING", "FIRING");
        assertNotNull(blankRegistry.find("alert_rule_state").tags("rule_id", "1", "severity", "WARNING").gauge());
    }

    @Test
    @DisplayName("事件计数按 rule_id/severity/event 累加")
    void recordEventIncrementsCounter() {
        metrics.recordEvent(7L, "CRITICAL", "firing");
        metrics.recordEvent(7L, "CRITICAL", "firing");
        metrics.recordEvent(7L, "CRITICAL", "resolved");

        Counter firing = registry.find("jairouter_alert_rule_events_total")
                .tags("rule_id", "7", "severity", "CRITICAL", "event", "firing").counter();
        Counter resolved = registry.find("jairouter_alert_rule_events_total")
                .tags("rule_id", "7", "severity", "CRITICAL", "event", "resolved").counter();
        assertNotNull(firing);
        assertEquals(2d, firing.count());
        assertEquals(1d, resolved.count());
    }

    @Test
    @DisplayName("评估失败计数与评估耗时 Timer")
    void failureCounterAndDurationTimer() {
        metrics.recordEvaluationFailure(5L);
        metrics.recordEvaluationFailure(5L);
        metrics.recordEvaluationDuration(Duration.ofMillis(25));
        metrics.recordEvaluationDuration(null);

        Counter failures = registry.find("jairouter_alert_rule_evaluation_failures_total")
                .tag("rule_id", "5").counter();
        Timer timer = registry.find("jairouter_alert_rule_evaluation_duration_seconds").timer();
        assertNotNull(failures);
        assertEquals(2d, failures.count());
        assertNotNull(timer);
        assertEquals(1L, timer.count());
    }

    private Gauge gauge(final long ruleId, final String severity) {
        return registry.find("jairouter_alert_rule_state")
                .tags("rule_id", String.valueOf(ruleId), "severity", severity).gauge();
    }
}
