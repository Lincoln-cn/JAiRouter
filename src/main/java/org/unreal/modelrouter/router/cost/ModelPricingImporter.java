package org.unreal.modelrouter.router.cost;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * 启动时把 {@code jairouter.cost.pricing.models} 导入价格表。
 *
 * <p>放在 {@link ApplicationReadyEvent}：此时数据库与迁移都已就绪。导入失败只打日志、不阻断
 * 启动 —— 成本算不出来是「分析数据缺失」，不应该让网关起不来。</p>
 *
 * <p>幂等性由 {@link ModelPricingService#upsert} 的唯一键保证：重复启动不会新增重复行；
 * 多副本同时启动时的唯一键竞争按「已存在即可」处理。</p>
 *
 * @author JAiRouter Team
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ModelPricingImporter {

    private final ModelPricingProperties properties;

    private final ModelPricingService pricingService;

    /**
     * 导入配置中的价格条目。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void importConfiguredPrices() {
        final List<ModelPricingProperties.PriceEntry> entries = properties.getModels();
        if (entries == null || entries.isEmpty()) {
            log.info("未配置 jairouter.cost.pricing.models，跳过价格导入（用量成本将保持为空）");
            return;
        }

        int imported = 0;
        int skipped = 0;
        for (ModelPricingProperties.PriceEntry entry : entries) {
            if (!isUsable(entry)) {
                skipped++;
                log.warn("价格条目缺字段，跳过：provider={}, model={}", entry.getProvider(), entry.getModelName());
                continue;
            }
            final String currency = PricingCurrencies.normalize(entry.getCurrency());
            if (!PricingCurrencies.isSupported(currency)) {
                skipped++;
                log.warn("价格条目币种不受支持，跳过：provider={}, model={}, currency={}",
                        entry.getProvider(), entry.getModelName(), entry.getCurrency());
                continue;
            }
            try {
                pricingService.upsert(entry.getProvider(), entry.getModelName(),
                        entry.getInputPerMillion(), entry.getOutputPerMillion(),
                        currency,
                        entry.getEffectiveFrom());
                imported++;
            } catch (RuntimeException e) {
                // 多副本同时启动时可能撞唯一键；也可能整表不可写。
                skipped++;
                log.warn("价格条目导入失败，跳过：provider={}, model={}, error={}",
                        entry.getProvider(), entry.getModelName(), e.getMessage());
            }
        }
        log.info("价格导入完成：成功 {} 条，跳过 {} 条", imported, skipped);
    }

    private boolean isUsable(final ModelPricingProperties.PriceEntry entry) {
        return entry != null
                && Objects.nonNull(entry.getProvider()) && !entry.getProvider().isBlank()
                && Objects.nonNull(entry.getModelName()) && !entry.getModelName().isBlank()
                && isNonNegative(entry.getInputPerMillion())
                && isNonNegative(entry.getOutputPerMillion());
    }

    private boolean isNonNegative(final BigDecimal value) {
        return value != null && value.signum() >= 0;
    }
}
