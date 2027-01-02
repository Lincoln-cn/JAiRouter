package org.unreal.modelrouter.monitor.alertrules;

import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.router.cost.PricingCurrencies;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * 告警规则服务端校验与归一（v3.13 主题 A1，issue #2163）。
 *
 * <p>{@link #normalize(AlertRuleRequest)} 是唯一的归一入口：所有枚举字段去空白并转大写，
 * 缺省时长字段补默认值，非法输入抛 {@link ApiException}（400 {@code INVALID_PARAM}）。
 * 禁用任何表达式/脚本：{@code metric}/{@code operator}/{@code severity}/{@code scopeType}
 * 只能取枚举名，{@code threshold} 只能是大数字面量。规则名唯一的预检依赖仓库，
 * 由服务层负责。</p>
 */
@Component
public class AlertRuleValidator {

    static final int NAME_MAX_LENGTH = 128;
    static final int DESCRIPTION_MAX_LENGTH = 512;
    static final int SCOPE_VALUE_MAX_LENGTH = 128;
    static final int DEFAULT_WINDOW_SECONDS = 300;
    static final int WINDOW_SECONDS_MIN = 60;
    static final int WINDOW_SECONDS_MAX = 86_400;
    static final int FOR_SECONDS_MIN = 0;
    static final int FOR_SECONDS_MAX = 86_400;
    static final int COOLDOWN_SECONDS_MIN = 0;
    static final int COOLDOWN_SECONDS_MAX = 86_400;
    private static final BigDecimal ERROR_RATE_MAX = new BigDecimal("100");

    /**
     * 归一化后的规则字段（全部通过校验）。
     */
    public record Normalized(
            String name,
            String description,
            AlertRuleMetric metric,
            AlertRuleOperator operator,
            BigDecimal threshold,
            int windowSeconds,
            int forSeconds,
            AlertRuleSeverity severity,
            AlertRuleScopeType scopeType,
            String scopeValue,
            int cooldownSeconds,
            String currency) {
    }

    /**
     * 校验并归一请求字段；任何非法输入抛 400 {@code INVALID_PARAM}，消息说明具体字段。
     */
    public Normalized normalize(final AlertRuleRequest request) {
        if (request == null) {
            throw invalid("请求体不能为空");
        }

        final String name = trimToNull(request.name());
        if (name == null) {
            throw invalid("name 不能为空");
        }
        if (name.length() > NAME_MAX_LENGTH) {
            throw invalid("name 长度不能超过 " + NAME_MAX_LENGTH);
        }

        String description = trimToNull(request.description());
        if (description != null && description.length() > DESCRIPTION_MAX_LENGTH) {
            throw invalid("description 长度不能超过 " + DESCRIPTION_MAX_LENGTH);
        }

        final AlertRuleMetric metric = parseMetric(request.metric());
        final AlertRuleOperator operator = parseOperator(request.operator());
        final BigDecimal threshold = request.threshold();
        if (threshold == null) {
            throw invalid("threshold 不能为空");
        }
        validateThreshold(metric, threshold);

        final AlertRuleSeverity severity = parseSeverity(request.severity());
        final AlertRuleScopeType scopeType = parseScopeType(request.scopeType());
        final String scopeValue = trimToNull(request.scopeValue());
        if (scopeType == AlertRuleScopeType.GLOBAL) {
            if (scopeValue != null) {
                throw invalid("GLOBAL 范围的 scopeValue 必须为空");
            }
        } else {
            if (scopeValue == null) {
                throw invalid("scopeType 为 " + scopeType.name() + " 时 scopeValue 不能为空");
            }
            if (scopeValue.length() > SCOPE_VALUE_MAX_LENGTH) {
                throw invalid("scopeValue 长度不能超过 " + SCOPE_VALUE_MAX_LENGTH);
            }
        }

        String currency = trimToNull(request.currency());
        if (metric.requiresCurrency()) {
            if (currency == null) {
                throw invalid("COST_AMOUNT 指标必须指定 currency");
            }
            currency = currency.toUpperCase(Locale.ROOT);
            if (!PricingCurrencies.SUPPORTED.contains(currency)) {
                throw invalid("currency 必须属于 " + PricingCurrencies.SUPPORTED);
            }
        } else if (currency != null) {
            throw invalid("非 COST_AMOUNT 指标不能指定 currency");
        }

        final int windowSeconds = request.windowSeconds() == null ? DEFAULT_WINDOW_SECONDS : request.windowSeconds();
        if (windowSeconds < WINDOW_SECONDS_MIN || windowSeconds > WINDOW_SECONDS_MAX) {
            throw invalid("windowSeconds 必须在 [" + WINDOW_SECONDS_MIN + ", " + WINDOW_SECONDS_MAX + "] 之间");
        }
        final int forSeconds = request.forSeconds() == null ? 0 : request.forSeconds();
        if (forSeconds < FOR_SECONDS_MIN || forSeconds > FOR_SECONDS_MAX) {
            throw invalid("forSeconds 必须在 [" + FOR_SECONDS_MIN + ", " + FOR_SECONDS_MAX + "] 之间");
        }
        final int cooldownSeconds = request.cooldownSeconds() == null ? 0 : request.cooldownSeconds();
        if (cooldownSeconds < COOLDOWN_SECONDS_MIN || cooldownSeconds > COOLDOWN_SECONDS_MAX) {
            throw invalid("cooldownSeconds 必须在 [" + COOLDOWN_SECONDS_MIN + ", " + COOLDOWN_SECONDS_MAX + "] 之间");
        }

        return new Normalized(name, description, metric, operator, threshold, windowSeconds, forSeconds,
                severity, scopeType, scopeValue, cooldownSeconds, currency);
    }

    /**
     * 仅做校验、不返回归一结果（测试与需要判定的调用方用）。
     */
    public void validate(final AlertRuleRequest request) {
        normalize(request);
    }

    private AlertRuleMetric parseMetric(final String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid("metric 不能为空");
        }
        final AlertRuleMetric metric = AlertRuleMetric.fromString(raw);
        if (metric == null) {
            throw invalid("不支持的指标: " + raw);
        }
        return metric;
    }

    private AlertRuleOperator parseOperator(final String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid("operator 不能为空");
        }
        final AlertRuleOperator operator = AlertRuleOperator.fromString(raw);
        if (operator == null) {
            throw invalid("不支持的操作符: " + raw);
        }
        return operator;
    }

    private AlertRuleSeverity parseSeverity(final String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid("severity 不能为空");
        }
        final AlertRuleSeverity severity = AlertRuleSeverity.fromString(raw);
        if (severity == null) {
            throw invalid("不支持的严重度: " + raw);
        }
        return severity;
    }

    private AlertRuleScopeType parseScopeType(final String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid("scopeType 不能为空");
        }
        final AlertRuleScopeType scopeType = AlertRuleScopeType.fromString(raw);
        if (scopeType == null) {
            throw invalid("不支持的范围类型: " + raw);
        }
        return scopeType;
    }

    private void validateThreshold(final AlertRuleMetric metric, final BigDecimal threshold) {
        if (metric == AlertRuleMetric.ERROR_RATE
                && (threshold.compareTo(BigDecimal.ZERO) < 0 || threshold.compareTo(ERROR_RATE_MAX) > 0)) {
            throw invalid("ERROR_RATE 阈值必须在 [0, 100] 之间");
        }
        if (metric == AlertRuleMetric.COST_AMOUNT && threshold.compareTo(BigDecimal.ZERO) < 0) {
            throw invalid("COST_AMOUNT 阈值不能为负");
        }
    }

    private static String trimToNull(final String raw) {
        if (raw == null) {
            return null;
        }
        final String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static ApiException invalid(final String message) {
        return ApiException.of(ErrorCode.INVALID_PARAM.code(), message);
    }
}
