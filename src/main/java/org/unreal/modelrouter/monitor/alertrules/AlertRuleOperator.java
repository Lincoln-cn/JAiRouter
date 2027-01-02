package org.unreal.modelrouter.monitor.alertrules;

import java.util.Locale;

/**
 * 告警规则的比较操作符（v3.13 主题 A1）。
 */
public enum AlertRuleOperator {

    GT(">"),
    GTE(">="),
    LT("<"),
    LTE("<=");

    private final String symbol;

    AlertRuleOperator(final String symbol) {
        this.symbol = symbol;
    }

    public String getSymbol() {
        return symbol;
    }

    /**
     * 解析操作符名（去空白、转大写）；非法返回 {@code null}。
     */
    public static AlertRuleOperator fromString(final String raw) {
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
