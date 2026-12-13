package org.unreal.modelrouter.router.cost;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 价格表币种白名单。
 *
 * <p>用量成本按 {@code cost_currency} 分桶聚合（{@code TokenUsageRepository.sumCostByCurrency}），
 * 未登记的币种会在报表里形成散列桶，与供应商账单也对不上。因此写入端点与配置导入都只接受这里列出的
 * ISO 4217 币种；留空按 {@link #DEFAULT}。
 */
public final class PricingCurrencies {

    /** 留空时的默认币种。 */
    public static final String DEFAULT = "USD";

    /** 支持的币种，顺序即前端下拉顺序。 */
    public static final Set<String> SUPPORTED = orderedSet("USD", "CNY", "EUR", "JPY", "GBP");

    private PricingCurrencies() {
    }

    /**
     * 归一币种：去空白、转大写；留空按 {@link #DEFAULT}。
     *
     * @param currency 原始输入，可为 {@code null}
     * @return 归一后的币种，永不为 {@code null}
     */
    public static String normalize(final String currency) {
        if (currency == null || currency.trim().isEmpty()) {
            return DEFAULT;
        }
        return currency.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 归一后的币种是否在白名单内。
     *
     * @param normalized 已 {@link #normalize(String)} 的币种
     * @return 在白名单内返回 {@code true}
     */
    public static boolean isSupported(final String normalized) {
        return normalized != null && SUPPORTED.contains(normalized);
    }

    private static Set<String> orderedSet(final String... values) {
        final Set<String> set = new LinkedHashSet<>();
        for (final String value : values) {
            set.add(value);
        }
        return Collections.unmodifiableSet(set);
    }
}
