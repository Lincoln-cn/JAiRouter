package org.unreal.modelrouter.router.cost;

import org.unreal.modelrouter.persistence.jpa.entity.ModelPricingEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 管理面价格视图：在 {@link ModelPrice} 的单价快照之外带上行标识与生效时间。
 *
 * <p>为什么不让 {@link ModelPrice} 直接带上这些字段：{@code ModelPrice} 会被塞进
 * Caffeine 缓存参与查价，缓存键是 provider+model；把 id 与 effectiveFrom 放进去会让
 * 「同一组合多条历史」在缓存里变得含混。管理面另用本视图。</p>
 *
 * @param id                    行 id
 * @param provider              供应商
 * @param modelName             模型名
 * @param inputPricePerMillion  输入每百万 token 单价
 * @param outputPricePerMillion 输出每百万 token 单价
 * @param currency              币种
 * @param effectiveFrom         生效时间
 * @param enabled               是否参与查价
 */
public record ModelPricingView(
        Long id,
        String provider,
        String modelName,
        BigDecimal inputPricePerMillion,
        BigDecimal outputPricePerMillion,
        String currency,
        LocalDateTime effectiveFrom,
        boolean enabled) {

    /**
     * 从实体构造视图。
     *
     * @param entity 价格行
     * @return 视图
     */
    public static ModelPricingView of(final ModelPricingEntity entity) {
        return new ModelPricingView(
                entity.getId(),
                entity.getProvider(),
                entity.getModelName(),
                entity.getInputPricePerMillion(),
                entity.getOutputPricePerMillion(),
                entity.getCurrency(),
                entity.getEffectiveFrom(),
                entity.isEnabled());
    }
}
