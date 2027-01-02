package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 告警规则校验器矩阵（v3.13 主题 A1，issue #2163）。
 */
@DisplayName("AlertRuleValidator：字段校验与归一")
class AlertRuleValidatorTest {

    private final AlertRuleValidator validator = new AlertRuleValidator();

    private static AlertRuleRequest request(final String metric, final String operator, final String threshold,
                                             final String severity, final String scopeType, final String scopeValue,
                                             final String currency) {
        return new AlertRuleRequest("重试率过高", " 描述 ", metric, operator,
                threshold == null ? null : new BigDecimal(threshold), null, null, severity, scopeType, scopeValue,
                null, currency, null);
    }

    private static AlertRuleRequest validGlobal() {
        return request("ERROR_RATE", "GT", "10", "WARNING", "GLOBAL", null, null);
    }

    private static void assertInvalid(final AlertRuleRequest request, final String messagePart) {
        final ApiException ex = assertThrows(ApiException.class, () -> new AlertRuleValidator().normalize(request));
        assertEquals(ErrorCode.INVALID_PARAM.code(), ex.getErrorCode());
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        if (messagePart != null) {
            org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains(messagePart),
                    "消息应包含 " + messagePart + "，实际: " + ex.getMessage());
        }
    }

    @Test
    @DisplayName("合法规则 → 归一字段与默认值（window=300, for=0, cooldown=0, name trim）")
    void normalizeAppliesDefaults() {
        final AlertRuleValidator.Normalized n = validator.normalize(validGlobal());

        assertEquals("重试率过高", n.name());
        assertEquals("描述", n.description());
        assertEquals(AlertRuleMetric.ERROR_RATE, n.metric());
        assertEquals(AlertRuleOperator.GT, n.operator());
        assertEquals(new BigDecimal("10"), n.threshold());
        assertEquals(300, n.windowSeconds());
        assertEquals(0, n.forSeconds());
        assertEquals(0, n.cooldownSeconds());
        assertEquals(AlertRuleSeverity.WARNING, n.severity());
        assertEquals(AlertRuleScopeType.GLOBAL, n.scopeType());
        assertNull(n.scopeValue());
        assertNull(n.currency());
    }

    @Test
    @DisplayName("枚举大小写不敏感、币种转大写，description 空白归一为 null")
    void normalizeCoercesCaseAndBlankDescription() {
        final AlertRuleRequest req = new AlertRuleRequest("  成本告警 ", "   ",
                "cost_amount", "gte", new BigDecimal("1.5"), 60, 60, "critical",
                "api_key", " key-1 ", 10, "usd", null);

        final AlertRuleValidator.Normalized n = validator.normalize(req);

        assertEquals("成本告警", n.name());
        assertNull(n.description());
        assertEquals(AlertRuleMetric.COST_AMOUNT, n.metric());
        assertEquals(AlertRuleOperator.GTE, n.operator());
        assertEquals(AlertRuleSeverity.CRITICAL, n.severity());
        assertEquals(AlertRuleScopeType.API_KEY, n.scopeType());
        assertEquals("key-1", n.scopeValue());
        assertEquals("USD", n.currency());
        assertEquals(60, n.windowSeconds());
    }

    @Test
    @DisplayName("空请求体 / 名称必填与长度 / 描述长度")
    void nameAndDescriptionBounds() {
        assertInvalid(null, "请求体");

        assertInvalid(new AlertRuleRequest(" ", null, "ERROR_RATE", "GT", BigDecimal.ONE, null, null, "INFO",
                "GLOBAL", null, null, null, null), "name");
        assertInvalid(new AlertRuleRequest("x".repeat(129), null, "ERROR_RATE", "GT", BigDecimal.ONE, null, null,
                "INFO", "GLOBAL", null, null, null, null), "name");
        assertInvalid(new AlertRuleRequest("ok", "x".repeat(513), "ERROR_RATE", "GT", BigDecimal.ONE, null, null,
                "INFO", "GLOBAL", null, null, null, null), "description");

        // 边界恰好合法
        final AlertRuleValidator.Normalized n = validator.normalize(new AlertRuleRequest("x".repeat(128),
                "x".repeat(512), "ERROR_RATE", "GT", BigDecimal.ONE, null, null, "INFO", "GLOBAL", null, null, null,
                null));
        assertEquals(128, n.name().length());
        assertEquals(512, n.description().length());
    }

    @Test
    @DisplayName("未知 metric / operator / severity / scopeType → 400")
    void unknownEnumNamesRejected() {
        assertInvalid(request("NO_SUCH_METRIC", "GT", "1", "INFO", "GLOBAL", null, null), "不支持的指标");
        assertInvalid(request("ERROR_RATE", "NEQ", "1", "INFO", "GLOBAL", null, null), "不支持的操作符");
        assertInvalid(request("ERROR_RATE", "GT", "1", "PAGE", "GLOBAL", null, null), "不支持的严重度");
        assertInvalid(request("ERROR_RATE", "GT", "1", "INFO", "TENANT", null, null), "不支持的范围类型");
        assertInvalid(request("", "GT", "1", "INFO", "GLOBAL", null, null), "metric");
        assertInvalid(request("ERROR_RATE", " ", "1", "INFO", "GLOBAL", null, null), "operator");
    }

    @Test
    @DisplayName("不支持的指标名不被悄悄接受（白名单只有 5 项）")
    void metricWhitelistHasFiveEntries() {
        assertEquals(5, AlertRuleMetric.values().length);
        assertInvalid(request("SUCCESS_RATE", "GT", "1", "INFO", "GLOBAL", null, null), "不支持的指标");
        assertInvalid(request("TOTAL_TOKENS", "GT", "1", "INFO", "GLOBAL", null, null), "不支持的指标");
    }

    @Test
    @DisplayName("threshold 必填；ERROR_RATE ∈ [0,100]；COST_AMOUNT ≥ 0；其他指标不限")
    void thresholdBounds() {
        assertInvalid(request("ERROR_RATE", "GT", null, "INFO", "GLOBAL", null, null), "threshold");
        assertInvalid(request("ERROR_RATE", "GT", "-0.01", "INFO", "GLOBAL", null, null), "ERROR_RATE");
        assertInvalid(request("ERROR_RATE", "GT", "100.01", "INFO", "GLOBAL", null, null), "ERROR_RATE");
        assertInvalid(request("COST_AMOUNT", "GTE", "-1", "INFO", "GLOBAL", null, "USD"), "COST_AMOUNT");

        // 边界合法
        validator.validate(request("ERROR_RATE", "GT", "0", "INFO", "GLOBAL", null, null));
        validator.validate(request("ERROR_RATE", "GT", "100", "INFO", "GLOBAL", null, null));
        validator.validate(request("COST_AMOUNT", "GTE", "0", "INFO", "GLOBAL", null, "USD"));
        // 其他指标阈值不设上下界（设计 §4.1：仅 ERROR_RATE 与 COST_AMOUNT 有特殊约束）
        validator.validate(request("LATENCY_AVG_MS", "GT", "-5", "INFO", "GLOBAL", null, null));
    }

    @Test
    @DisplayName("scopeType 与 scopeValue：GLOBAL 必须为空，其余必须非空且 ≤128")
    void scopeValidation() {
        assertInvalid(request("ERROR_RATE", "GT", "1", "INFO", "GLOBAL", "x", null), "scopeValue 必须为空");
        assertInvalid(request("ERROR_RATE", "GT", "1", "INFO", "MODEL", null, null), "scopeValue 不能为空");
        assertInvalid(request("ERROR_RATE", "GT", "1", "INFO", "MODEL", "  ", null), "scopeValue 不能为空");
        assertInvalid(request("ERROR_RATE", "GT", "1", "INFO", "MODEL", "x".repeat(129), null), "scopeValue");
        validator.validate(request("ERROR_RATE", "GT", "1", "INFO", "SERVICE_TYPE", "chat", null));
        validator.validate(request("ERROR_RATE", "GT", "1", "INFO", "PROVIDER", "openai", null));
        validator.validate(request("ERROR_RATE", "GT", "1", "INFO", "MODEL", "x".repeat(128), null));
    }

    @Test
    @DisplayName("currency 仅 COST_AMOUNT 必填且在白名单，其他指标不得携带")
    void currencyValidation() {
        assertInvalid(request("COST_AMOUNT", "GT", "1", "INFO", "GLOBAL", null, null), "currency");
        assertInvalid(request("COST_AMOUNT", "GT", "1", "INFO", "GLOBAL", null, "BTC"), "currency");
        assertInvalid(request("ERROR_RATE", "GT", "1", "INFO", "GLOBAL", null, "USD"), "currency");

        validator.validate(request("COST_AMOUNT", "GT", "1", "INFO", "GLOBAL", null, "USD"));
        validator.validate(request("COST_AMOUNT", "GT", "1", "INFO", "GLOBAL", null, "cny"));
        validator.validate(request("COST_AMOUNT", "GT", "1", "INFO", "GLOBAL", null, "EUR"));
        validator.validate(request("COST_AMOUNT", "GT", "1", "INFO", "GLOBAL", null, "JPY"));
        validator.validate(request("COST_AMOUNT", "GT", "1", "INFO", "GLOBAL", null, "GBP"));
    }

    @Nested
    @DisplayName("时长范围")
    class DurationBounds {

        @Test
        @DisplayName("windowSeconds：默认 300，允许 [60, 86400]")
        void windowBounds() {
            final AlertRuleRequest base = validGlobal();
            assertInvalid(new AlertRuleRequest(base.name(), null, base.metric(), base.operator(), base.threshold(),
                    59, null, base.severity(), base.scopeType(), null, null, null, null), "windowSeconds");
            assertInvalid(new AlertRuleRequest(base.name(), null, base.metric(), base.operator(), base.threshold(),
                    86401, null, base.severity(), base.scopeType(), null, null, null, null), "windowSeconds");

            AlertRuleValidator.Normalized low = validator.normalize(new AlertRuleRequest(base.name(), null,
                    base.metric(), base.operator(), base.threshold(), 60, null, base.severity(), base.scopeType(),
                    null, null, null, null));
            AlertRuleValidator.Normalized high = validator.normalize(new AlertRuleRequest(base.name(), null,
                    base.metric(), base.operator(), base.threshold(), 86400, null, base.severity(),
                    base.scopeType(), null, null, null, null));
            assertEquals(60, low.windowSeconds());
            assertEquals(86400, high.windowSeconds());
        }

        @Test
        @DisplayName("forSeconds / cooldownSeconds：默认 0，允许 [0, 86400]")
        void forAndCooldownBounds() {
            final AlertRuleRequest base = validGlobal();
            assertInvalid(new AlertRuleRequest(base.name(), null, base.metric(), base.operator(), base.threshold(),
                    null, -1, base.severity(), base.scopeType(), null, null, null, null), "forSeconds");
            assertInvalid(new AlertRuleRequest(base.name(), null, base.metric(), base.operator(), base.threshold(),
                    null, 86401, base.severity(), base.scopeType(), null, null, null, null), "forSeconds");
            assertInvalid(new AlertRuleRequest(base.name(), null, base.metric(), base.operator(), base.threshold(),
                    null, null, base.severity(), base.scopeType(), null, -1, null, null), "cooldownSeconds");
            assertInvalid(new AlertRuleRequest(base.name(), null, base.metric(), base.operator(), base.threshold(),
                    null, null, base.severity(), base.scopeType(), null, 86401, null, null), "cooldownSeconds");

            final AlertRuleValidator.Normalized high = validator.normalize(new AlertRuleRequest(base.name(), null,
                    base.metric(), base.operator(), base.threshold(), null, 86400, base.severity(),
                    base.scopeType(), null, 86400, null, null));
            assertEquals(86400, high.forSeconds());
            assertEquals(86400, high.cooldownSeconds());
            assertEquals(300, high.windowSeconds());
        }
    }
}
