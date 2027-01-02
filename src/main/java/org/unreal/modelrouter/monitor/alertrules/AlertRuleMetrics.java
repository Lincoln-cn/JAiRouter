package org.unreal.modelrouter.monitor.alertrules;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.MonitoringProperties;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 自定义告警规则 Prometheus 指标出口（v3.13 主题 A3，issue #2165）。
 *
 * <p>四个指标（按 {@code jairouter.monitoring.prefix}，默认 {@code jairouter_alert_rule_*}）：</p>
 * <ul>
 *   <li>{@code alert_rule_state{rule_id,severity}}：Gauge，0=OK / 1=PENDING / 2=FIRING
 *       （RESOLVED 按 0 计）；规则删除时注销；</li>
 *   <li>{@code alert_rule_events_total{rule_id,severity,event}}：Counter，event=firing/resolved/repeat；</li>
 *   <li>{@code alert_rule_evaluation_duration_seconds}：Timer，一轮评估的耗时；</li>
 *   <li>{@code alert_rule_evaluation_failures_total{rule_id}}：Counter，单条规则评估失败次数。</li>
 * </ul>
 */
@Component
public class AlertRuleMetrics {

    static final String STATE_GAUGE = "alert_rule_state";
    static final String EVENTS_COUNTER = "alert_rule_events_total";
    static final String EVALUATION_DURATION_TIMER = "alert_rule_evaluation_duration_seconds";
    static final String EVALUATION_FAILURES_COUNTER = "alert_rule_evaluation_failures_total";

    private static final double STATE_OK = 0d;
    private static final double STATE_PENDING = 1d;
    private static final double STATE_FIRING = 2d;

    private final MeterRegistry registry;
    private final String metricPrefix;
    private final Timer evaluationDuration;
    private final Map<Long, StateGauge> stateGauges = new ConcurrentHashMap<>();

    @Autowired
    public AlertRuleMetrics(final MeterRegistry registry, final MonitoringProperties monitoringProperties) {
        this.registry = registry;
        this.metricPrefix = resolvePrefix(monitoringProperties);
        this.evaluationDuration = Timer.builder(metricPrefix + EVALUATION_DURATION_TIMER)
                .description("告警规则评估一轮的耗时")
                .register(registry);
    }

    private static String resolvePrefix(final MonitoringProperties properties) {
        if (properties == null) {
            return "jairouter_";
        }
        final String raw = properties.getPrefix();
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim() + "_";
    }

    /**
     * 注册或更新某规则当前状态的 Gauge；severity 变化时先移除旧 Gauge 再以新标签重建。
     * 状态取值：OK/RESOLVED→0、PENDING→1、FIRING→2。
     */
    public synchronized void updateState(final Long ruleId, final String severity, final String state) {
        if (ruleId == null) {
            return;
        }
        final String severityTag = severity == null || severity.isBlank() ? "UNKNOWN" : severity;
        final double code = stateCode(state);
        StateGauge gauge = stateGauges.get(ruleId);
        if (gauge != null && !gauge.severity().equals(severityTag)) {
            unregister(gauge);
            stateGauges.remove(ruleId);
            gauge = null;
        }
        if (gauge == null) {
            final AtomicReference<Double> value = new AtomicReference<>(code);
            final Gauge meter = Gauge.builder(metricPrefix + STATE_GAUGE, value, AlertRuleMetrics::doubleValue)
                    .tags("rule_id", String.valueOf(ruleId), "severity", severityTag)
                    .description("告警规则当前状态: 0=OK, 1=PENDING, 2=FIRING")
                    .register(registry);
            gauge = new StateGauge(severityTag, value, meter);
            stateGauges.put(ruleId, gauge);
        }
        gauge.value().set(code);
    }

    private static double doubleValue(final AtomicReference<Double> ref) {
        final Double v = ref.get();
        return v == null ? 0d : v;
    }

    private static double stateCode(final String state) {
        if (AlertRuleState.PENDING.name().equals(state)) {
            return STATE_PENDING;
        }
        if (AlertRuleState.FIRING.name().equals(state)) {
            return STATE_FIRING;
        }
        return STATE_OK;
    }

    /**
     * 累加触发/恢复/重复提醒事件计数。
     */
    public void recordEvent(final Long ruleId, final String severity, final String event) {
        Counter.builder(metricPrefix + EVENTS_COUNTER)
                .description("告警规则状态迁移与重复提醒事件数")
                .tags("rule_id", String.valueOf(ruleId),
                        "severity", severity == null || severity.isBlank() ? "UNKNOWN" : severity,
                        "event", event)
                .register(registry)
                .increment();
    }

    /**
     * 累加单条规则的评估失败计数。
     */
    public void recordEvaluationFailure(final Long ruleId) {
        Counter.builder(metricPrefix + EVALUATION_FAILURES_COUNTER)
                .description("告警规则评估失败次数")
                .tag("rule_id", String.valueOf(ruleId))
                .register(registry)
                .increment();
    }

    /**
     * 记录一轮评估的整体耗时。
     */
    public void recordEvaluationDuration(final Duration duration) {
        if (duration != null) {
            evaluationDuration.record(duration);
        }
    }

    /**
     * 移除某规则的 Gauge（规则删除时调用）。
     */
    public synchronized void removeRule(final Long ruleId) {
        if (ruleId == null) {
            return;
        }
        final StateGauge gauge = stateGauges.remove(ruleId);
        if (gauge != null) {
            unregister(gauge);
        }
    }

    private void unregister(final StateGauge gauge) {
        final Meter meter = gauge.meter();
        registry.remove(meter);
    }

    private record StateGauge(String severity, AtomicReference<Double> value, Gauge meter) {
    }
}
