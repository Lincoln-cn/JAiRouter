package org.unreal.modelrouter.auth.security.quota.budget;

import org.unreal.modelrouter.router.cost.PricingCurrencies;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;

/**
 * 成本预算的输入规则（与 {@code cost_budget} 表约束一一对应）。
 */
public final class CostBudgetRules {

    /** GLOBAL 范围的 {@code scope_id} 约定值：唯一约束需要非空列，全局没有具体对象。 */
    public static final String GLOBAL_SCOPE_ID = "*";

    /** {@code limit_amount DECIMAL(18,8)} 允许的小数位。 */
    public static final int MAX_AMOUNT_SCALE = 8;

    /** {@code DECIMAL(18,8)} 允许的整数位（18 − 8 = 10）。 */
    public static final int MAX_AMOUNT_INTEGER_DIGITS = 10;

    /** 与价格表同源的币种白名单，顺序即前端下拉顺序。 */
    public static final Set<String> SUPPORTED_CURRENCIES = PricingCurrencies.SUPPORTED;

    private CostBudgetRules() {
    }

    /**
     * 归一币种：去空白、转大写；空白/null 返回 {@code null}。
     *
     * <p>与 {@link PricingCurrencies#normalize(String)} 的区别：预算没有「留空按 USD」的语义，
     * 缺省币种会被明确拒绝而不是被静默当成 USD。</p>
     */
    public static String normalizeCurrency(final String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * @param raw 原始币种
     * @return 归一后是否在白名单内
     */
    public static boolean isSupportedCurrency(final String raw) {
        final String normalized = normalizeCurrency(raw);
        return normalized != null && SUPPORTED_CURRENCIES.contains(normalized);
    }

    /**
     * 限额金额校验：必须 &gt; 0、最多 8 位小数，且能放进 {@code DECIMAL(18,8)}。
     *
     * @param amount 限额金额
     * @return 合法返回 {@code true}
     */
    public static boolean isValidAmount(final BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            return false;
        }
        if (amount.scale() > MAX_AMOUNT_SCALE) {
            return false;
        }
        return (long) amount.precision() - amount.scale() <= MAX_AMOUNT_INTEGER_DIGITS;
    }
}
