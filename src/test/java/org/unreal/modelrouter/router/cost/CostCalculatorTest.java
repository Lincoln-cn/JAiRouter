package org.unreal.modelrouter.router.cost;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 成本折算口径的单元测试。
 *
 * <p>重点守两件事：无价格必须返回 {@code null}（而不是 0），以及金额的 scale 固定。</p>
 */
class CostCalculatorTest {

    private static final ModelPrice PRICE = new ModelPrice(
            new BigDecimal("3.00"), new BigDecimal("15.00"), "USD");

    @Test
    @DisplayName("按每百万 token 折算：100 万输入 + 50 万输出")
    void computesByMillionTokens() {
        final BigDecimal cost = CostCalculator.compute(1_000_000L, 500_000L, PRICE);

        // 1_000_000/1e6*3.00 + 500_000/1e6*15.00 = 3.00 + 7.50
        assertThat(cost).isEqualByComparingTo("10.5");
        assertThat(cost.scale()).isEqualTo(CostCalculator.COST_SCALE);
    }

    @Test
    @DisplayName("小额用量按比例折算，不因整数除法丢精度")
    void keepsFractionalCostForSmallUsage() {
        final BigDecimal cost = CostCalculator.compute(1_000L, 1_000L, PRICE);

        // 1000/1e6*3.00 = 0.003；1000/1e6*15.00 = 0.015
        assertThat(cost).isEqualByComparingTo("0.018");
    }

    @Test
    @DisplayName("没有价格时返回 null，而不是 0")
    void returnsNullWhenPriceMissing() {
        assertThat(CostCalculator.compute(1_000L, 1_000L, null)).isNull();
    }

    @Test
    @DisplayName("token 数为 null 或负数时按 0 计，不抛异常")
    void treatsNullAndNegativeTokensAsZero() {
        assertThat(CostCalculator.compute(null, null, PRICE)).isEqualByComparingTo("0");
        assertThat(CostCalculator.compute(-5L, 500_000L, PRICE)).isEqualByComparingTo("7.5");
    }

    @Test
    @DisplayName("零价模型算出来是 0，与「无价格」区分开")
    void zeroPriceIsDistinctFromMissingPrice() {
        final ModelPrice free = new ModelPrice(BigDecimal.ZERO, BigDecimal.ZERO, "USD");

        assertThat(CostCalculator.compute(1_000_000L, 0L, free)).isEqualByComparingTo("0");
        assertThat(CostCalculator.compute(1_000_000L, 0L, null)).isNull();
    }
}
