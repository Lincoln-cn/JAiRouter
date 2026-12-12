package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 模型价格实体（成本归属第 1 步）。
 *
 * <p>一个模型可以有多行：改价时不覆写旧行，而是插入一行新的 {@code effectiveFrom}，
 * 查价时按用量发生时间取「当时生效」的那一档。这样历史成本可复现，也不会因为
 * 一次调价把上个月的账重算成新价格。</p>
 *
 * <p>单价语义：每 <b>一百万 token</b> 的价格，与主流厂商的报价口径一致；
 * 计算时按实际 token 数折算，见 {@code CostCalculator}。</p>
 *
 * @author JAiRouter Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "model_pricing",
    uniqueConstraints = @UniqueConstraint(
        name = "uk_model_pricing_provider_model_effective",
        columnNames = {"provider", "model_name", "effective_from"}),
    indexes = {
        @Index(name = "idx_model_pricing_lookup", columnList = "provider, model_name, effective_from")
    })
public class ModelPricingEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 供应商（如 openai、anthropic、deepseek）。大小写不敏感匹配。
     */
    @Column(name = "provider", nullable = false, length = 100)
    private String provider;

    /**
     * 模型名（如 gpt-4o、claude-3-5-sonnet）。大小写不敏感匹配。
     */
    @Column(name = "model_name", nullable = false, length = 255)
    private String modelName;

    /**
     * 输入（prompt）单价，每百万 token。
     */
    @Column(name = "input_price_per_million", nullable = false, precision = 18, scale = 8)
    private BigDecimal inputPricePerMillion;

    /**
     * 输出（completion）单价，每百万 token。
     */
    @Column(name = "output_price_per_million", nullable = false, precision = 18, scale = 8)
    private BigDecimal outputPricePerMillion;

    /**
     * 币种（ISO 4217，如 USD、CNY）。同一模型的不同价格行不要求同币种。
     */
    @Column(name = "currency", nullable = false, length = 8)
    private String currency;

    /**
     * 该价格从何时生效。查价时取 {@code effectiveFrom <= 用量时间} 中最新的一行。
     */
    @Column(name = "effective_from", nullable = false)
    private LocalDateTime effectiveFrom;

    /**
     * 是否启用。停用某行等价于「这个价格从现在起不再被选中」，历史行本身仍保留。
     */
    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
