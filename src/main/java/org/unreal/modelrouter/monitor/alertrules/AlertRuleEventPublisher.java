package org.unreal.modelrouter.monitor.alertrules;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自定义告警规则事件出口（v3.13 主题 A3，issue #2165）。
 *
 * <p>触发/恢复/重复提醒同时输出结构化日志（{@link StructuredLogger#logBusinessEvent}）与
 * Prometheus 计数；事件名分别为 {@code alert_rule_fired} / {@code alert_rule_resolved} /
 * {@code alert_rule_repeat}，计数标签 event 分别为 firing/resolved/repeat。状态 Gauge 也由此处
 * 刷新与注销（规则删除）。出口异常只记 warn，不影响状态迁移与历史落库。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlertRuleEventPublisher {

    public static final String EVENT_FIRING = "firing";
    public static final String EVENT_RESOLVED = "resolved";
    public static final String EVENT_REPEAT = "repeat";

    static final String LOG_EVENT_FIRED = "alert_rule_fired";
    static final String LOG_EVENT_RESOLVED = "alert_rule_resolved";
    static final String LOG_EVENT_REPEAT = "alert_rule_repeat";

    private final StructuredLogger structuredLogger;
    private final AlertRuleMetrics metrics;

    /**
     * 规则进入 FIRING 并写入 FIRING 历史时调用。
     */
    public void publishFired(final AlertRuleEntity rule, final BigDecimal value,
                             final LocalDateTime windowStart, final LocalDateTime windowEnd) {
        publish(rule, EVENT_FIRING, LOG_EVENT_FIRED, value, windowStart, windowEnd);
    }

    /**
     * 规则恢复（写入 RESOLVED 历史）时调用。
     */
    public void publishResolved(final AlertRuleEntity rule, final BigDecimal value,
                                final LocalDateTime windowStart, final LocalDateTime windowEnd) {
        publish(rule, EVENT_RESOLVED, LOG_EVENT_RESOLVED, value, windowStart, windowEnd);
    }

    /**
     * FIRING 规则在冷却到期后重复提醒（不写历史）时调用。
     */
    public void publishRepeat(final AlertRuleEntity rule, final BigDecimal value,
                              final LocalDateTime windowStart, final LocalDateTime windowEnd) {
        publish(rule, EVENT_REPEAT, LOG_EVENT_REPEAT, value, windowStart, windowEnd);
    }

    /**
     * 刷新规则当前状态 Gauge。
     */
    public void updateState(final AlertRuleEntity rule, final String state) {
        try {
            metrics.updateState(rule.getId(), rule.getSeverity(), state);
        } catch (RuntimeException ex) {
            log.warn("更新告警规则状态指标失败: ruleId={}, error={}", rule.getId(), ex.getMessage());
        }
    }

    /**
     * 规则删除时注销其状态 Gauge。
     */
    public void removeRule(final Long ruleId) {
        try {
            metrics.removeRule(ruleId);
        } catch (RuntimeException ex) {
            log.warn("注销告警规则状态指标失败: ruleId={}, error={}", ruleId, ex.getMessage());
        }
    }

    private void publish(final AlertRuleEntity rule, final String counterEvent, final String logEvent,
                         final BigDecimal value, final LocalDateTime windowStart, final LocalDateTime windowEnd) {
        try {
            metrics.recordEvent(rule.getId(), rule.getSeverity(), counterEvent);
        } catch (RuntimeException ex) {
            log.warn("记录告警规则事件指标失败: event={}, ruleId={}, error={}",
                    logEvent, rule.getId(), ex.getMessage());
        }
        try {
            structuredLogger.logBusinessEvent(logEvent, data(rule, value, windowStart, windowEnd), null);
        } catch (RuntimeException ex) {
            log.warn("记录告警规则业务事件日志失败: event={}, ruleId={}, error={}",
                    logEvent, rule.getId(), ex.getMessage());
        }
    }

    private static Map<String, Object> data(final AlertRuleEntity rule, final BigDecimal value,
                                            final LocalDateTime windowStart, final LocalDateTime windowEnd) {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("ruleId", rule.getId());
        data.put("ruleName", rule.getName());
        data.put("severity", rule.getSeverity());
        data.put("metric", rule.getMetric());
        data.put("value", value);
        data.put("threshold", rule.getThreshold());
        data.put("operator", rule.getOperator());
        data.put("windowSeconds", rule.getWindowSeconds());
        data.put("forSeconds", rule.getForSeconds());
        data.put("windowStart", formatTime(windowStart));
        data.put("windowEnd", formatTime(windowEnd));
        data.put("scopeType", rule.getScopeType());
        data.put("scopeValue", rule.getScopeValue());
        return data;
    }

    private static String formatTime(final LocalDateTime time) {
        return time == null ? null : time.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
}
