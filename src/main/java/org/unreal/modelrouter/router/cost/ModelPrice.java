package org.unreal.modelrouter.router.cost;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 一个模型在某个时间点生效的价格快照。
 *
 * <p>单价语义为「每百万 token」，与厂商报价口径一致；{@link #currency()} 是 ISO 4217 币种码。</p>
 *
 * @param inputPricePerMillion  输入（prompt）每百万 token 单价
 * @param outputPricePerMillion 输出（completion）每百万 token 单价
 * @param currency              币种
 * @author JAiRouter Team
 */
public record ModelPrice(
        BigDecimal inputPricePerMillion,
        BigDecimal outputPricePerMillion,
        String currency) {

    /**
     * 紧凑构造器：价格与币种不允许缺失，缺失应当表现为「没有价格」而不是「价格为 0」。
     */
    public ModelPrice {
        Objects.requireNonNull(inputPricePerMillion, "inputPricePerMillion");
        Objects.requireNonNull(outputPricePerMillion, "outputPricePerMillion");
        Objects.requireNonNull(currency, "currency");
        if (inputPricePerMillion.signum() < 0 || outputPricePerMillion.signum() < 0) {
            throw new IllegalArgumentException("价格不能为负");
        }
    }
}
