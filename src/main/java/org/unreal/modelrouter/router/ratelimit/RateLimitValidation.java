package org.unreal.modelrouter.router.ratelimit;

import org.unreal.modelrouter.config.core.ConfigurationValidator;

import java.util.Locale;

/**
 * 运行时限流配置校验（#2022）。
 *
 * <p>写配置接口与管理器防御共用同一判定：启用配置必须使用工厂支持的算法、
 * {@link org.unreal.modelrouter.router.ratelimit.ScopedRateLimiterWrapper} 能识别的
 * scope，并满足容量/速率（以及 warm-up 的预热期）要求。禁用配置不在此校验范围。</p>
 */
public final class RateLimitValidation {

    private RateLimitValidation() {
    }

    /**
     * 返回启用配置中第一个不可用于运行时限流器的字段名；合法时返回 {@code null}。
     */
    public static String firstInvalidField(final RateLimitConfig config) {
        if (config == null) {
            return "config";
        }
        final String algorithm = config.getAlgorithm();
        if (algorithm == null || !ConfigurationValidator.SUPPORTED_RATE_LIMIT_ALGORITHMS
                .contains(algorithm.toLowerCase(Locale.ROOT))) {
            return "algorithm";
        }
        if (config.getCapacity() <= 0) {
            return "capacity";
        }
        if (config.getRate() <= 0) {
            return "rate";
        }
        // ScopedRateLimiterWrapper 的 switch 区分大小写，这里必须拒绝非规范值，
        // 不能只看非空，否则大写 service 会静默落入 default 单桶。
        final String scope = config.getScope();
        if (scope == null || !ConfigurationValidator.SUPPORTED_RATE_LIMIT_SCOPES.contains(scope)) {
            return "scope";
        }
        if ("warm-up".equalsIgnoreCase(algorithm) && config.getWarmUpPeriod() <= 0) {
            return "warmUpPeriod";
        }
        return null;
    }
}
