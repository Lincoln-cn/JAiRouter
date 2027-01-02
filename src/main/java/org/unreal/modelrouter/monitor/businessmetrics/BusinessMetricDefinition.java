package org.unreal.modelrouter.monitor.businessmetrics;

import lombok.Getter;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 业务指标目录（v3.13 B1，issue #2159）。
 *
 * <p>API 目录、后续告警规则白名单与文档口径均以本枚举为唯一权威。
 * 每个指标声明真源表、单位、是否需要币种以及计算公式（供目录展示）。</p>
 */
@Getter
public enum BusinessMetricDefinition {

    REQUEST_COUNT(
            "request_count",
            "请求量",
            "requests",
            BusinessMetricSource.CALL_HISTORY,
            false,
            false,
            "COUNT(*)",
            "api_call_history 窗口内的请求行数；不含限流/配额拒绝"),

    SUCCESS_RATE(
            "success_rate",
            "成功率",
            "percent",
            BusinessMetricSource.CALL_HISTORY,
            false,
            false,
            "SUM(CASE WHEN is_success THEN 1 ELSE 0 END) / COUNT(*) * 100",
            "分母为 0 时返回 null"),

    ERROR_RATE(
            "error_rate",
            "错误率",
            "percent",
            BusinessMetricSource.CALL_HISTORY,
            false,
            false,
            "SUM(CASE WHEN NOT is_success THEN 1 ELSE 0 END) / COUNT(*) * 100",
            "分母为 0 时返回 null"),

    ERROR_COUNT(
            "error_count",
            "错误数",
            "requests",
            BusinessMetricSource.CALL_HISTORY,
            false,
            false,
            "SUM(CASE WHEN NOT is_success THEN 1 ELSE 0 END)",
            "is_success=false 的请求行数"),

    LATENCY_AVG_MS(
            "latency_avg_ms",
            "平均延迟",
            "ms",
            BusinessMetricSource.CALL_HISTORY,
            false,
            false,
            "AVG(response_time_ms)",
            "无样本或全为 null 时返回 null；不提供分位"),

    PROMPT_TOKENS(
            "prompt_tokens",
            "输入 Token",
            "tokens",
            BusinessMetricSource.TOKEN_USAGE,
            false,
            false,
            "SUM(prompt_tokens)",
            "来自 token_usage 记录"),

    COMPLETION_TOKENS(
            "completion_tokens",
            "输出 Token",
            "tokens",
            BusinessMetricSource.TOKEN_USAGE,
            false,
            false,
            "SUM(completion_tokens)",
            "来自 token_usage 记录"),

    TOTAL_TOKENS(
            "total_tokens",
            "总 Token",
            "tokens",
            BusinessMetricSource.TOKEN_USAGE,
            false,
            false,
            "SUM(total_tokens)",
            "含 estimated=true 的估算值"),

    COST_AMOUNT(
            "cost_amount",
            "成本",
            "currency",
            BusinessMetricSource.TOKEN_USAGE,
            true,
            false,
            "SUM(cost_amount) WHERE cost_currency = :currency",
            "必须指定 currency；不换算汇率；未定价（cost_amount 为 null）不计入"),

    COST_PER_REQUEST(
            "cost_per_request",
            "单次请求成本",
            "currency/request",
            BusinessMetricSource.TOKEN_USAGE,
            true,
            true,
            "SUM(cost_amount) / COUNT(*) WHERE cost_currency = :currency",
            "COUNT(*) 为同币种已定价的 token_usage 行数；分母为 0 时返回 null"),

    COST_PER_1K_TOKENS(
            "cost_per_1k_tokens",
            "每千 Token 成本",
            "currency/1k_tokens",
            BusinessMetricSource.TOKEN_USAGE,
            true,
            true,
            "SUM(cost_amount) / SUM(total_tokens) * 1000 WHERE cost_currency = :currency",
            "分母为同币种已定价行的 total_tokens 之和；分母为 0 时返回 null");

    private static final List<String> DIMENSIONS =
            List.of("serviceType", "model", "provider", "apiKeyId", "userId");

    private static final Map<String, BusinessMetricDefinition> BY_KEY = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(BusinessMetricDefinition::getKey, Function.identity()));

    private final String key;
    private final String name;
    private final String unit;
    private final BusinessMetricSource source;
    private final boolean requiresCurrency;
    private final boolean derived;
    private final String expression;
    private final String note;

    BusinessMetricDefinition(final String key,
                             final String name,
                             final String unit,
                             final BusinessMetricSource source,
                             final boolean requiresCurrency,
                             final boolean derived,
                             final String expression,
                             final String note) {
        this.key = key;
        this.name = name;
        this.unit = unit;
        this.source = source;
        this.requiresCurrency = requiresCurrency;
        this.derived = derived;
        this.expression = expression;
        this.note = note;
    }

    public List<String> getDimensions() {
        return DIMENSIONS;
    }

    /**
     * 按指标 key 查找（大小写敏感，与 API 一致）。
     */
    public static BusinessMetricDefinition fromKey(final String key) {
        return key == null ? null : BY_KEY.get(key.trim().toLowerCase(Locale.ROOT));
    }
}
