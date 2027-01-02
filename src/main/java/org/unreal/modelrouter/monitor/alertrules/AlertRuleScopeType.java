package org.unreal.modelrouter.monitor.alertrules;

import java.util.Locale;

/**
 * 告警规则的作用范围类型（v3.13 主题 A1）。
 *
 * <p>{@link #GLOBAL} 时 {@code scope_value} 必须为 null；其余类型必须为非空字符串
 * （软引用，不校验该值是否已存在）。</p>
 */
public enum AlertRuleScopeType {

    GLOBAL,
    API_KEY,
    MODEL,
    PROVIDER,
    SERVICE_TYPE;

    /**
     * 解析范围类型名（去空白、转大写）；非法返回 {@code null}。
     */
    public static AlertRuleScopeType fromString(final String raw) {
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
