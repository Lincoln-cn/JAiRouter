package org.unreal.modelrouter.monitor.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Token 使用量统计 DTO
 * 用于 Token 使用量统计 API 的数据传输
 *
 * <p>成本字段口径（v3.11 主题 B）：{@code byCostCurrency} 只包含金额与币种均有值的已定价用量，
 * 按原始币种分组，不换汇也不给出跨币种合计。统计接口的时间窗两端均为闭区间；未定价用量的
 * 单独计数、成本报表的分币种用量明细与 {@code truncated} 标记见同包的 {@link CostReportDTO}。
 * 成本预算以 {@code token_usage} 为权威来源，按左闭右开窗口实时汇总已用金额（另见预算服务）。</p>
 *
 * @author JAiRouter Team
 * @since 1.9.5
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public final class TokenUsageStatisticsDTO {

    /**
     * 统计开始时间
     */
    private LocalDateTime startTime;

    /**
     * 统计结束时间
     */
    private LocalDateTime endTime;

    /**
     * 总请求次数
     */
    @JsonProperty("totalRequests")
    private Long totalRequests;

    /**
     * 成功请求次数
     */
    @JsonProperty("successfulRequests")
    private Long successfulRequests;

    /**
     * 失败请求次数
     */
    @JsonProperty("failedRequests")
    private Long failedRequests;

    /**
     * 总 token 使用量
     */
    @JsonProperty("totalTokens")
    private Long totalTokens;

    /**
     * 总输入 token 数
     */
    @JsonProperty("totalPromptTokens")
    private Long totalPromptTokens;

    /**
     * 总输出 token 数
     */
    @JsonProperty("totalCompletionTokens")
    private Long totalCompletionTokens;

    /**
     * 平均响应时间 (毫秒)
     */
    @JsonProperty("avgResponseTimeMs")
    private Double avgResponseTimeMs;

    /**
     * 成功率
     */
    @JsonProperty("successRate")
    private Double successRate;

    /**
     * 按模型统计
     */
    @JsonProperty("byModel")
    private List<ModelTokenStats> byModel;

    /**
     * 按服务类型统计
     */
    @JsonProperty("byServiceType")
    private List<ServiceTypeStats> byServiceType;

    /**
     * 按提供商统计
     */
    @JsonProperty("byProvider")
    private List<ProviderStats> byProvider;

    /**
     * 按日期统计
     */
    @JsonProperty("byDay")
    private List<DailyStats> byDay;

    /**
     * 按周统计
     */
    @JsonProperty("byWeek")
    private List<WeeklyStats> byWeek;

    /**
     * 按月统计
     */
    @JsonProperty("byMonth")
    private List<MonthlyStats> byMonth;

    /**
     * 按小时统计
     */
    @JsonProperty("byHour")
    private List<HourlyStats> byHour;

    /**
     * 按 API Key 统计（可选）
     */
    @JsonProperty("byApiKey")
    private List<ApiKeyStats> byApiKey;

    /**
     * 按用户统计（可选）
     */
    @JsonProperty("byUser")
    private List<UserStats> byUser;
    /**
     * 成本统计（按币种分组）。
     *
     * <p>只有配置了价格的模型才产生金额，所以这里可能为空列表 —— 空表示「这段时间里没有
     * 任何一条用量算得出成本」，不等于「成本为 0」。也不给跨币种的单一总额：不同币种的
     * 金额相加没有意义。</p>
     *
     * <p>本字段是原有的轻量成本汇总，每个币种只带 {@code totalCost}，未定价用量不在此列表中；
     * 需要记录条数、token 数、未定价计数或受限范围的截断状态时，请使用成本报表接口
     * （见 {@link CostReportDTO}）。</p>
     */
    private List<CostByCurrencyStats> byCostCurrency;

    /**
     * 模型 Token 统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class ModelTokenStats {
        private String modelName;
        private Long totalTokens;
        private Long promptTokens;
        private Long completionTokens;
        private Long requestCount;
        private Double avgTokensPerRequest;
    }

    /**
     * 服务类型统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class ServiceTypeStats {
        private String serviceType;
        private Long totalTokens;
        private Long promptTokens;
        private Long completionTokens;
        private Long requestCount;
    }

    /**
     * 提供商统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class ProviderStats {
        private String provider;
        private Long totalTokens;
        private Long requestCount;
    }

    /**
     * 日统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class DailyStats {
        private String date;
        private Long totalTokens;
        private Long promptTokens;
        private Long completionTokens;
        private Long requestCount;
    }

    /**
     * 周统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class WeeklyStats {
        private Integer year;
        private Integer week;
        private Long totalTokens;
        private Long promptTokens;
        private Long completionTokens;
        private Long requestCount;
        private String weekLabel; // 格式化后的周标签，如 "2026-W16"
    }

    /**
     * 月统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class MonthlyStats {
        private Integer year;
        private Integer month;
        private Long totalTokens;
        private Long promptTokens;
        private Long completionTokens;
        private Long requestCount;
        private String monthLabel; // 格式化后的月标签，如 "2026-04"
    }

    /**
     * 小时统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class HourlyStats {
        private Integer hour;
        private Long totalTokens;
        private Long requestCount;
        private String hourLabel; // 格式化后的小时标签，如 "08:00"
    }

    /**
     * API Key 统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class ApiKeyStats {
        private String apiKeyId;
        private Long totalTokens;
        private Long requestCount;
    }

    /**
     * 用户统计
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class UserStats {
        private String userId;
        private Long totalTokens;
        private Long requestCount;
    }

    /**
     * 按币种的成本汇总（仅已定价用量；金额与币种任一缺失的用量不计入）。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static final class CostByCurrencyStats {
        /** 币种（ISO 4217，如 USD、CNY） */
        private String currency;
        /** 该币种下的已定价成本合计（不跨币种相加或换算） */
        private java.math.BigDecimal totalCost;
    }
}
