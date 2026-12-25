package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Token 使用量统计实体类
 * 记录每次 AI 模型调用的 token 使用情况
 *
 * @author JAiRouter Team
 * @since 1.9.5
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "token_usage", indexes = {
    @Index(name = "idx_token_usage_model", columnList = "model_name"),
    @Index(name = "idx_token_usage_service_type", columnList = "service_type"),
    @Index(name = "idx_token_usage_occurred_at", columnList = "occurred_at"),
    @Index(name = "idx_token_usage_api_key", columnList = "api_key_id"),
    @Index(name = "idx_token_usage_trace_id", columnList = "trace_id"),
    // 与 h2/V27 的用户维度聚合索引保持一致（#1535）；实体与基线脚本必须逐项相等，见 H2BaselineMatchesEntityModelTest
    @Index(name = "idx_token_usage_user_time", columnList = "user_id, occurred_at"),
    // v3.11 B1：成本预算按「GLOBAL=币种+窗口」「API_KEY=Key+币种+窗口」聚合（V32）
    @Index(name = "idx_token_usage_api_key_occurred", columnList = "api_key_id, occurred_at"),
    @Index(name = "idx_token_usage_currency_occurred", columnList = "cost_currency, occurred_at")
})
public class TokenUsageEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 追踪 ID
     */
    @Column(name = "trace_id", length = 100)
    private String traceId;

    /**
     * 服务类型，取 {@code ServiceType.name()}（chat, embedding, rerank, tts, stt, imgGen, imgEdit），
     * 与 call_history.serviceType 同口径（#1369 修复前硬编码 "CHAT"，历史行仍为 "CHAT"，需按此分界统计）
     */
    @Column(name = "service_type", nullable = false, length = 50)
    private String serviceType;

    /**
     * 模型名称
     */
    @Column(name = "model_name", nullable = false, length = 255)
    private String modelName;

    /**
     * 模型提供商/适配器类型 (gpustack, ollama, vllm 等)
     */
    @Column(name = "provider", length = 100)
    private String provider;

    /**
     * 实例名称
     */
    @Column(name = "instance_name", length = 255)
    private String instanceName;

    /**
     * 实例基础 URL
     */
    @Column(name = "instance_url", length = 500)
    private String instanceUrl;

    /**
     * 输入 token 数 (prompt tokens)
     */
    @Column(name = "prompt_tokens")
    @Builder.Default
    private Long promptTokens = 0L;

    /**
     * 输出 token 数 (completion tokens)
     */
    @Column(name = "completion_tokens")
    @Builder.Default
    private Long completionTokens = 0L;

    /**
     * 总 token 数
     */
    @Column(name = "total_tokens", nullable = false)
    @Builder.Default
    private Long totalTokens = 0L;

    /**
     * token 用量是否为估算值（#1386）。
     *
     * <p>后端未提供 usage 时网关按文本估算（中文 2 字/token、英文 4 字/token），
     * 此时为 {@code true}；上游实报 usage 时为 {@code false}。默认 {@code false}。
     * V24 迁移之前落库的行一律按 {@code false} 处理（当时无此口径）。</p>
     */
    @Column(name = "estimated", nullable = false)
    @Builder.Default
    private boolean estimated = false;

    /**
     * 本次调用的成本金额。
     *
     * <p>写入时按「发生时间当时生效的价格」算定并落库，查询时不再回算 —— 改价不追溯历史。
     * 为 {@code null} 表示该模型没有配置价格、算不出来，与 {@code 0}（真的免费）区分开。
     */
    @Column(name = "cost_amount", precision = 18, scale = 8)
    private BigDecimal costAmount;

    /**
     * 成本币种（ISO 4217，如 USD、CNY）；无价格时为 {@code null}。
     */
    @Column(name = "cost_currency", length = 8)
    private String costCurrency;

    /**
     * API Key ID (如果使用了 API Key 认证)
     */
    @Column(name = "api_key_id", length = 255)
    private String apiKeyId;

    /**
     * 用户 ID (如果已认证)
     */
    @Column(name = "user_id", length = 255)
    private String userId;

    /**
     * 客户端 IP
     */
    @Column(name = "client_ip", length = 50)
    private String clientIp;

    /**
     * 请求是否成功
     */
    @Column(name = "is_success")
    private Boolean isSuccess;

    /**
     * 错误代码（如果失败）
     */
    @Column(name = "error_code", length = 100)
    private String errorCode;

    /**
     * 错误消息（如果失败）
     */
    @Column(name = "error_message", length = 1000)
    private String errorMessage;

    /**
     * 响应时间 (毫秒)
     */
    @Column(name = "response_time_ms")
    private Long responseTimeMs;

    /**
     * 请求时间
     */
    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    /**
     * 创建时间
     */
    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /**
     * 星期 (用于按周统计，0-6，0 表示周日)
     */
    @Column(name = "day_of_week")
    private Integer dayOfWeek;

    /**
     * 周数 (用于按周统计，ISO-8601 周数：周一为首日、首周含 1 月 4 日=「第一天最少 4 天」，
     * 跨年周边的日期可能属于上一年的第 52/53 周)
     */
    @Column(name = "week_of_year")
    private Integer weekOfYear;

    /**
     * 月份 (用于按月统计，1-12)
     */
    @Column(name = "month_num")
    private Integer month;

    /**
     * 年份
     */
    @Column(name = "year_num")
    private Integer year;

    /**
     * 日期 (用于按日统计，格式：YYYY-MM-DD)
     */
    @Column(name = "usage_date", length = 10)
    private String usageDate;

    /**
     * 小时 (0-23，用于按小时统计)
     */
    @Column(name = "hour_num")
    private Integer hour;

    /**
     * 元数据（JSON 格式，存储额外信息）
     */
    @Column(name = "metadata", columnDefinition = "TEXT")
    private String metadata;

    /**
     * 在保存前自动设置时间相关字段
     */
    @PrePersist
    public void prePersist() {
        if (occurredAt == null) {
            occurredAt = LocalDateTime.now();
        }
        if (dayOfWeek == null) {
            dayOfWeek = occurredAt.getDayOfWeek().getValue() % 7; // 0=周日
        }
        if (weekOfYear == null) {
            // ISO-8601 周（WeekFields.ISO：周一为首日、首周最少 4 天）。
            // 不用 WeekFields.of(Locale.CHINA)：实测其 firstDayOfWeek=SUNDAY、minimalDaysInFirstWeek=1
            // （2027-01-01 会被算成 2027-W1，而 ISO 属 2026-W53），与 ISO 口径不等价，故一律以 WeekFields.ISO 为准。
            weekOfYear = occurredAt.get(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear());
        }
        if (month == null) {
            month = occurredAt.getMonthValue();
        }
        if (year == null) {
            year = occurredAt.getYear();
        }
        if (usageDate == null) {
            usageDate = occurredAt.toLocalDate().toString();
        }
        if (hour == null) {
            hour = occurredAt.getHour();
        }
    }
}
