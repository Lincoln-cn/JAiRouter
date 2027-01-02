package org.unreal.modelrouter.monitor.alertrules;

import java.util.Locale;

/**
 * 告警规则的严重度（v3.13 主题 A1）。
 */
public enum AlertRuleSeverity {

    INFO,
    WARNING,
    CRITICAL;

    /**
     * 解析严重度名（去空白、转大写）；非法返回 {@code null}。
     */
    public static AlertRuleSeverity fromString(final String raw) {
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
