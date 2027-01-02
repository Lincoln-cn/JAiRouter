package org.unreal.modelrouter.monitor.rejection;

import java.util.Locale;
import java.util.Optional;

/**
 * 限流/配额拒绝原因（v3.13.1 R，issue #2180）。
 *
 * <p>九个取值对应数据面 {@code /v1/**} 的九类 429 拒绝；写入方与查询方共用本枚举，
 * 避免字符串漂移。{@link #parse(String)} 供查询过滤参数解析（大小写不敏感）。</p>
 */
public enum RejectionReason {

    /** 并发租约被占满（ServiceRequestHandler 并发限制器）。 */
    CONCURRENCY_LIMIT,
    /** API Key 每分钟请求数超限。 */
    API_KEY_MINUTE_LIMIT,
    /** 终端用户每分钟请求数超限。 */
    END_USER_LIMIT,
    /** 全局（服务类型维度）限流超限。 */
    GLOBAL_LIMIT,
    /** 客户端 IP 维度限流超限。 */
    CLIENT_IP_LIMIT,
    /** 限流规则引擎命中。 */
    RULE_LIMIT,
    /** 服务级限流超限。 */
    SERVICE_LIMIT,
    /** 实例级限流 / 所有实例均被限流。 */
    INSTANCE_LIMIT,
    /** API Key 配额（日请求 / 日 Token）超限。 */
    QUOTA_LIMIT;

    /**
     * 大小写不敏感解析；空值或未知值返回 {@link Optional#empty()}。
     */
    public static Optional<RejectionReason> parse(final String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(valueOf(raw.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
