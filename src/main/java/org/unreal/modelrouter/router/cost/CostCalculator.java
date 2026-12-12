package org.unreal.modelrouter.router.cost;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 按 token 用量与单价折算成本。
 *
 * <p>两个约定：</p>
 * <ul>
 *   <li><b>无价格 = 无成本</b>：{@code price == null} 时返回 {@code null}，而不是 0 —— 0 会被
 *       聚合当成「这个模型免费」，{@code null} 才能表达「没配价格、算不出来」。</li>
 *   <li><b>固定 8 位小数</b>：避免不同调用点各自的 scale 让 {@code SUM} 累积出差异。</li>
 * </ul>
 *
 * @author JAiRouter Team
 */
public final class CostCalculator {

    /** 单价单位的分母：每百万 token。 */
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);

    /** 金额保留的小数位。 */
    public static final int COST_SCALE = 8;

    private CostCalculator() {
    }

    /**
     * 计算一次调用的成本。
     *
     * @param promptTokens     输入 token 数；{@code null} 或负数按 0 处理
     * @param completionTokens 输出 token 数；{@code null} 或负数按 0 处理
     * @param price            生效价格；{@code null} 表示没有价格
     * @return 成本；无价格时返回 {@code null}
     */
    public static BigDecimal compute(Long promptTokens, Long completionTokens, ModelPrice price) {
        if (price == null) {
            return null;
        }
        final long prompt = normalize(promptTokens);
        final long completion = normalize(completionTokens);

        final BigDecimal inputCost = BigDecimal.valueOf(prompt)
                .multiply(price.inputPricePerMillion())
                .divide(ONE_MILLION, COST_SCALE, RoundingMode.HALF_UP);
        final BigDecimal outputCost = BigDecimal.valueOf(completion)
                .multiply(price.outputPricePerMillion())
                .divide(ONE_MILLION, COST_SCALE, RoundingMode.HALF_UP);
        return inputCost.add(outputCost).setScale(COST_SCALE, RoundingMode.HALF_UP);
    }

    private static long normalize(final Long tokens) {
        return tokens == null || tokens < 0 ? 0L : tokens;
    }
}
