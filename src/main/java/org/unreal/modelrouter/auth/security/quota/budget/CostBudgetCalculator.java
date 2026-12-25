package org.unreal.modelrouter.auth.security.quota.budget;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * 成本预算的纯计算：已用比例、剩余额度与状态级别。
 *
 * <p>分级用精确比较（{@code spent * 100} 与 {@code limit * 80 / 100}），不使用
 * {@link #utilizationRatio} 的 6 位舍入值；否则 {@code 79.9999999 / 100} 会被舍入成
 * {@code 0.800000} 而误报 WARNING。</p>
 */
public final class CostBudgetCalculator {

    /** WARNING 阈值（百分比整数）。 */
    public static final int WARNING_PERCENT = 80;

    /** EXCEEDED 阈值（百分比整数）。 */
    public static final int EXCEEDED_PERCENT = 100;

    /** {@code utilization_ratio} 的小数位。 */
    public static final int RATIO_SCALE = 6;

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private CostBudgetCalculator() {
    }

    /**
     * 无用量行的 {@code SUM(cost_amount)} 会是 {@code null}，统一按 0 处理。
     */
    public static BigDecimal spentOrZero(final BigDecimal spent) {
        return spent == null ? BigDecimal.ZERO : spent;
    }

    /**
     * 按精确比较给出状态级别。
     *
     * @param spent 窗口内已发生成本（可为 null，按 0 处理）
     * @param limit 限额（必须 &gt; 0）
     * @return {@link CostBudgetLevel#OK} / {@link CostBudgetLevel#WARNING} / {@link CostBudgetLevel#EXCEEDED}
     */
    public static CostBudgetLevel level(final BigDecimal spent, final BigDecimal limit) {
        requirePositiveLimit(limit);
        final BigDecimal used = spentOrZero(spent);
        if (used.compareTo(limit) >= 0) {
            return CostBudgetLevel.EXCEEDED;
        }
        if (used.multiply(HUNDRED).compareTo(limit.multiply(BigDecimal.valueOf(WARNING_PERCENT))) >= 0) {
            return CostBudgetLevel.WARNING;
        }
        return CostBudgetLevel.OK;
    }

    /**
     * 已用比例，保留 6 位小数（HALF_UP）。只用于展示，不用于分级。
     */
    public static BigDecimal utilizationRatio(final BigDecimal spent, final BigDecimal limit) {
        requirePositiveLimit(limit);
        return spentOrZero(spent).divide(limit, RATIO_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 剩余额度 = max(limit − spent, 0)；超支不会出现负数。
     */
    public static BigDecimal remaining(final BigDecimal spent, final BigDecimal limit) {
        requirePositiveLimit(limit);
        return limit.subtract(spentOrZero(spent)).max(BigDecimal.ZERO);
    }

    private static void requirePositiveLimit(final BigDecimal limit) {
        Objects.requireNonNull(limit, "limit");
        if (limit.signum() <= 0) {
            throw new IllegalArgumentException("limit must be > 0");
        }
    }
}
