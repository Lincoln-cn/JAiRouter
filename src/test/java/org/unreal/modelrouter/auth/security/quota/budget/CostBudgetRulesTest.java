package org.unreal.modelrouter.auth.security.quota.budget;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.cost.PricingCurrencies;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 成本预算的纯函数：自然窗口、阈值分级与输入规则。
 *
 * <p>这些规则是 B1 的数据模型之前就能钉死的口径：窗口一律 {@code [start, end)}、
 * 分级用精确比较而非 6 位小数比率（{@code 79.9999999} 绝不能因为四舍五入变成 WARNING），
 * 金额与币种约束与 {@code DECIMAL(18,8)} / {@link PricingCurrencies} 白名单一致。</p>
 */
@DisplayName("成本预算纯函数（窗口 / 分级 / 校验规则）")
class CostBudgetRulesTest {

    @Nested
    @DisplayName("统计窗口：服务器默认时区的本地时间自然窗口")
    class Windows {

        @Test
        @DisplayName("DAILY：当天 00:00 起、次日 00:00 止（左闭右开）")
        void dailyWindow() {
            final CostBudgetWindow window = CostBudgetWindow.of(
                    CostBudgetPeriod.DAILY, LocalDateTime.of(2026, 12, 25, 15, 30, 12));

            assertEquals(LocalDateTime.of(2026, 12, 25, 0, 0), window.start());
            assertEquals(LocalDateTime.of(2026, 12, 26, 0, 0), window.end());
        }

        @Test
        @DisplayName("DAILY：午夜整点属于新的一天，前一日 23:59:59.999999999 仍属旧窗口")
        void dailyBoundary() {
            final CostBudgetWindow atMidnight = CostBudgetWindow.of(
                    CostBudgetPeriod.DAILY, LocalDateTime.of(2026, 12, 26, 0, 0));
            final CostBudgetWindow justBeforeMidnight = CostBudgetWindow.of(
                    CostBudgetPeriod.DAILY, LocalDateTime.of(2026, 12, 25, 23, 59, 59, 999_999_999));

            assertEquals(LocalDateTime.of(2026, 12, 26, 0, 0), atMidnight.start());
            assertEquals(LocalDateTime.of(2026, 12, 27, 0, 0), atMidnight.end());
            assertEquals(LocalDateTime.of(2026, 12, 25, 0, 0), justBeforeMidnight.start());
            assertEquals(LocalDateTime.of(2026, 12, 26, 0, 0), justBeforeMidnight.end());
        }

        @Test
        @DisplayName("MONTHLY：本月 1 日 00:00 起、下月 1 日 00:00 止，跨年正确")
        void monthlyWindowAcrossYear() {
            final CostBudgetWindow window = CostBudgetWindow.of(
                    CostBudgetPeriod.MONTHLY, LocalDateTime.of(2026, 12, 25, 15, 30));

            assertEquals(LocalDateTime.of(2026, 12, 1, 0, 0), window.start());
            assertEquals(LocalDateTime.of(2027, 1, 1, 0, 0), window.end());
        }

        @Test
        @DisplayName("MONTHLY：闰年二月窗口到 3 月 1 日，非闰年到 3 月 1 日")
        void monthlyFebruary() {
            final CostBudgetWindow leap = CostBudgetWindow.of(
                    CostBudgetPeriod.MONTHLY, LocalDateTime.of(2028, 2, 15, 12, 0));
            final CostBudgetWindow common = CostBudgetWindow.of(
                    CostBudgetPeriod.MONTHLY, LocalDateTime.of(2026, 2, 15, 12, 0));

            assertEquals(LocalDateTime.of(2028, 2, 1, 0, 0), leap.start());
            assertEquals(LocalDateTime.of(2028, 3, 1, 0, 0), leap.end());
            assertEquals(LocalDateTime.of(2026, 2, 1, 0, 0), common.start());
            assertEquals(LocalDateTime.of(2026, 3, 1, 0, 0), common.end());
        }

        @Test
        @DisplayName("窗口内包含起点、不含终点")
        void windowIsHalfOpen() {
            final CostBudgetWindow window = CostBudgetWindow.of(
                    CostBudgetPeriod.DAILY, LocalDateTime.of(2026, 12, 25, 8, 0));

            assertTrue(window.contains(window.start()), "起点属于 [start, end)");
            assertFalse(window.contains(window.start().minusNanos(1)), "起点前一纳秒不属于窗口");
            assertTrue(window.contains(window.end().minusNanos(1)), "终点前一纳秒仍属于窗口");
            assertFalse(window.contains(window.end()), "终点属于下一个窗口");
        }
    }

    @Nested
    @DisplayName("分级与比率：精确比较，不受 6 位小数舍入影响")
    class Grading {

        @Test
        @DisplayName("阈值边界：79.99 OK / 80 WARNING / 99.99 WARNING / 100 EXCEEDED")
        void boundaryValues() {
            final BigDecimal limit = new BigDecimal("100");

            assertEquals(CostBudgetLevel.OK, CostBudgetCalculator.level(new BigDecimal("79.99"), limit));
            assertEquals(CostBudgetLevel.WARNING, CostBudgetCalculator.level(new BigDecimal("80"), limit));
            assertEquals(CostBudgetLevel.WARNING, CostBudgetCalculator.level(new BigDecimal("99.99"), limit));
            assertEquals(CostBudgetLevel.EXCEEDED, CostBudgetCalculator.level(new BigDecimal("100"), limit));
        }

        @Test
        @DisplayName("精确比较：79.9999999 的 6 位舍入是 0.800000，但真值 < 80%，应为 OK")
        void roundingDoesNotPromoteLevel() {
            final BigDecimal spent = new BigDecimal("79.9999999");
            final BigDecimal limit = new BigDecimal("100");

            assertEquals(new BigDecimal("0.800000"), CostBudgetCalculator.utilizationRatio(spent, limit),
                    "6 位小数展示值（HALF_UP）");
            assertEquals(CostBudgetLevel.OK, CostBudgetCalculator.level(spent, limit),
                    "分级必须用精确比较，不能拿舍入后的比率判级");
        }

        @Test
        @DisplayName("0 元 OK；超支比率可大于 1 且仍为 EXCEEDED；spent 为空按 0")
        void zeroAndOverBudget() {
            final BigDecimal limit = new BigDecimal("100");

            assertEquals(CostBudgetLevel.OK, CostBudgetCalculator.level(BigDecimal.ZERO, limit));
            assertEquals(CostBudgetLevel.OK, CostBudgetCalculator.level(null, limit));
            assertEquals(CostBudgetLevel.EXCEEDED, CostBudgetCalculator.level(new BigDecimal("150"), limit));
            assertEquals(0, new BigDecimal("1.5").compareTo(
                    CostBudgetCalculator.utilizationRatio(new BigDecimal("150"), limit)));
            assertEquals(0, BigDecimal.ZERO.compareTo(
                    CostBudgetCalculator.utilizationRatio(new BigDecimal("150"), limit)
                            .subtract(new BigDecimal("1.5"))));
        }

        @Test
        @DisplayName("utilization_ratio 除法保留 6 位小数（HALF_UP）")
        void ratioScaleAndRounding() {
            assertEquals(new BigDecimal("0.333333"),
                    CostBudgetCalculator.utilizationRatio(BigDecimal.ONE, new BigDecimal("3")));
            assertEquals(new BigDecimal("0.500000"),
                    CostBudgetCalculator.utilizationRatio(new BigDecimal("50"), new BigDecimal("100")));
        }

        @Test
        @DisplayName("remaining = max(limit - spent, 0)，超支不为负、spent 为空按 0")
        void remainingIsClampedAtZero() {
            final BigDecimal limit = new BigDecimal("100");

            assertEquals(0, new BigDecimal("70").compareTo(
                    CostBudgetCalculator.remaining(new BigDecimal("30"), limit)));
            assertEquals(0, BigDecimal.ZERO.compareTo(
                    CostBudgetCalculator.remaining(new BigDecimal("130"), limit)));
            assertEquals(0, limit.compareTo(CostBudgetCalculator.remaining(null, limit)));
        }

        @Test
        @DisplayName("spentOrZero 把无用量行的 null SUM 归一为 0")
        void spentOrZero() {
            assertEquals(0, BigDecimal.ZERO.compareTo(CostBudgetCalculator.spentOrZero(null)));
            assertEquals(0, new BigDecimal("1.25").compareTo(
                    CostBudgetCalculator.spentOrZero(new BigDecimal("1.25"))));
        }
    }

    @Nested
    @DisplayName("输入校验规则")
    class Validation {

        @Test
        @DisplayName("币种白名单与 PricingCurrencies 同源：USD/CNY/EUR/JPY/GBP")
        void currenciesFollowPricingWhitelist() {
            assertEquals(PricingCurrencies.SUPPORTED, CostBudgetRules.SUPPORTED_CURRENCIES);
            assertTrue(CostBudgetRules.SUPPORTED_CURRENCIES.containsAll(
                    java.util.List.of("USD", "CNY", "EUR", "JPY", "GBP")));
            assertTrue(CostBudgetRules.isSupportedCurrency(" usd "), "归一后在白名单内");
            assertTrue(CostBudgetRules.isSupportedCurrency("CNY"));
        }

        @Test
        @DisplayName("币种去空白转大写；空/非白名单不合法")
        void currencyNormalizationAndRejection() {
            assertEquals("JPY", CostBudgetRules.normalizeCurrency(" jpy "));
            assertNull(CostBudgetRules.normalizeCurrency("   "));
            assertNull(CostBudgetRules.normalizeCurrency(null));
            assertFalse(CostBudgetRules.isSupportedCurrency("AUD"));
            assertFalse(CostBudgetRules.isSupportedCurrency("BTC"));
            assertFalse(CostBudgetRules.isSupportedCurrency(" "));
            assertFalse(CostBudgetRules.isSupportedCurrency(null));
        }

        @Test
        @DisplayName("金额必须 > 0、最多 8 位小数，且能放进 DECIMAL(18,8)")
        void amountRules() {
            assertTrue(CostBudgetRules.isValidAmount(new BigDecimal("0.01")));
            assertTrue(CostBudgetRules.isValidAmount(new BigDecimal("0.12345678")), "8 位小数可以");
            assertTrue(CostBudgetRules.isValidAmount(new BigDecimal("9999999999.99999999")),
                    "DECIMAL(18,8) 上限：10 位整数 + 8 位小数");
            assertFalse(CostBudgetRules.isValidAmount(BigDecimal.ZERO), "0 不允许作限额");
            assertFalse(CostBudgetRules.isValidAmount(new BigDecimal("-1")), "负数不允许");
            assertFalse(CostBudgetRules.isValidAmount(null));
            assertFalse(CostBudgetRules.isValidAmount(new BigDecimal("0.123456789")), "9 位小数超出精度");
            assertFalse(CostBudgetRules.isValidAmount(new BigDecimal("1.123456789")), "9 位小数超出精度");
            assertFalse(CostBudgetRules.isValidAmount(new BigDecimal("10000000000")),
                    "11 位整数放不进 DECIMAL(18,8)");
        }

        @Test
        @DisplayName("scope / period 枚举在 3.11 只有 GLOBAL|API_KEY、DAILY|MONTHLY")
        void enumValues() {
            assertEquals(java.util.List.of(CostBudgetScopeType.GLOBAL, CostBudgetScopeType.API_KEY),
                    java.util.Arrays.asList(CostBudgetScopeType.values()));
            assertEquals(java.util.List.of(CostBudgetPeriod.DAILY, CostBudgetPeriod.MONTHLY),
                    java.util.Arrays.asList(CostBudgetPeriod.values()));
            assertEquals(java.util.List.of(CostBudgetLevel.OK, CostBudgetLevel.WARNING, CostBudgetLevel.EXCEEDED),
                    java.util.Arrays.asList(CostBudgetLevel.values()));
            assertEquals("*", CostBudgetRules.GLOBAL_SCOPE_ID);
            assertEquals(8, CostBudgetRules.MAX_AMOUNT_SCALE);
        }
    }
}
