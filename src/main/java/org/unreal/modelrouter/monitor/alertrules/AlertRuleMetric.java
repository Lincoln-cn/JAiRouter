package org.unreal.modelrouter.monitor.alertrules;

import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricDefinition;

import java.util.Locale;

/**
 * 告警规则可用指标白名单 v1（v3.13 主题 A1，issue #2163）。
 *
 * <p>与 Theme B 业务指标目录共用口径：每一项都映射到
 * {@link BusinessMetricDefinition}，名称、单位、真源、聚合、保留期与说明从该目录派生，
 * 不在此重复定义。</p>
 */
public enum AlertRuleMetric {

    REQUEST_COUNT(BusinessMetricDefinition.REQUEST_COUNT),
    ERROR_RATE(BusinessMetricDefinition.ERROR_RATE),
    LATENCY_AVG_MS(BusinessMetricDefinition.LATENCY_AVG_MS),
    TOKEN_TOTAL(BusinessMetricDefinition.TOTAL_TOKENS),
    COST_AMOUNT(BusinessMetricDefinition.COST_AMOUNT);

    private final BusinessMetricDefinition definition;

    AlertRuleMetric(final BusinessMetricDefinition definition) {
        this.definition = definition;
    }

    public BusinessMetricDefinition getDefinition() {
        return definition;
    }

    public boolean requiresCurrency() {
        return definition.isRequiresCurrency();
    }

    /**
     * 解析指标名（去空白、转大写）；非法返回 {@code null}。
     */
    public static AlertRuleMetric fromString(final String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException ex) {
            return null;
        }
    }
}
