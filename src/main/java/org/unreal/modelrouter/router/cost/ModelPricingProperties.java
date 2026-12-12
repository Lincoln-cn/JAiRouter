package org.unreal.modelrouter.router.cost;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 模型价格配置（{@code jairouter.cost.pricing.*}）。
 *
 * <p>启动时把这里的条目导入 {@code model_pricing} 表，之后每次用量写入就按「发生时间当时生效
 * 的价格」算成本。不配任何条目时表为空，所有用量的成本都是 {@code NULL}（未知），统计接口的
 * {@code byCostCurrency} 也会是空列表 —— 这是「没开成本」的预期形态，不是故障。</p>
 *
 * <p><b>改价纪律</b>：唯一键是 {@code provider + modelName + effectiveFrom}。同键重复导入只
 * 覆盖价格；要让改价不追溯历史，必须同时给出新的 {@code effective-from}。只改单价而不改生效
 * 时间，等于覆写那条基线价格的金额，历史成本会跟着变。</p>
 *
 * @author JAiRouter Team
 */
@Data
@Component
@ConfigurationProperties(prefix = "jairouter.cost.pricing")
public class ModelPricingProperties {

    /**
     * 价格条目。为空表示不从配置导入任何价格。
     */
    private List<PriceEntry> models = new ArrayList<>();

    /**
     * 一条模型价格。
     */
    @Data
    public static class PriceEntry {

        /** 供应商（如 openai）。 */
        private String provider;

        /** 模型名（如 gpt-4o）。 */
        private String modelName;

        /** 输入单价，每百万 token。 */
        private BigDecimal inputPerMillion;

        /** 输出单价，每百万 token。 */
        private BigDecimal outputPerMillion;

        /** 币种（ISO 4217），默认 USD。 */
        private String currency = "USD";

        /**
         * 生效时间。留空表示「基线价格」（从很早以前就有效）。
         *
         * <p>改价时给出新时间即可新增一档，历史用量仍按旧价格计算。</p>
         */
        private LocalDateTime effectiveFrom;
    }
}
