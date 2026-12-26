package org.unreal.modelrouter.monitor.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.unreal.modelrouter.common.serializer.BigDecimalPlainStringSerializer;
import tools.jackson.databind.annotation.JsonSerialize;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 成本报表 DTO（v3.11 阶段 2 · #2058）。
 *
 * <p>按币种分别汇总，不做跨币种合计；已定价行与未定价行分开统计，
 * {@code unpriced*} 表示用量存在但无法算出金额的部分。{@code byCurrency} 为空
 * 表示时间窗内没有可定价的用量，不等同于成本为 0。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public final class CostReportDTO {

    /** 统计窗口开始（含）。 */
    private LocalDateTime startTime;

    /** 统计窗口结束（含）。 */
    private LocalDateTime endTime;

    /** 按币种分组的成本与用量，币种按字典序升序。 */
    @JsonProperty("byCurrency")
    private List<CurrencyCost> byCurrency;

    /** 无法计算成本的用量记录条数。 */
    @JsonProperty("unpricedRequestCount")
    private Long unpricedRequestCount;

    /** 无法计算成本的用量 token 总数。 */
    @JsonProperty("unpricedTotalTokens")
    private Long unpricedTotalTokens;

    /** 本人视图是否因达到行数上限而截断（全局视图恒为 false）。 */
    @JsonProperty("truncated")
    private Boolean truncated;

    /**
     * 单一币种的汇总项。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class CurrencyCost {

        /** 币种代码（大写）。 */
        @JsonProperty("currency")
        private String currency;

        /** 该币种已定价用量的金额合计。 */
        @JsonProperty("totalCost")
        @JsonSerialize(using = BigDecimalPlainStringSerializer.class)
        private BigDecimal totalCost;

        /** 该币种已定价用量记录条数。 */
        @JsonProperty("requestCount")
        private Long requestCount;

        /** 该币种已定价用量 token 总数。 */
        @JsonProperty("totalTokens")
        private Long totalTokens;
    }
}
