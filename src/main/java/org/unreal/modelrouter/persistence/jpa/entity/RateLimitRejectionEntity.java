package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 限流/配额拒绝事件实体（v3.13.1 R，issue #2180，建表见 V34 迁移）。
 *
 * <p>一行 = 数据面一次 429 拒绝（异步批量写入，尽力而为，队列满会丢弃并计数）。
 * 字段与 V34 的 H2/PostgreSQL 迁移保持一致；{@code event_date}/{@code event_hour}
 * 由写入方按服务器时区从 {@code occurred_at} 派生，用于避免依赖数据库方言的分桶。</p>
 *
 * @author JAiRouter Team
 * @since 3.13.1
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "rate_limit_rejection", indexes = {
    @Index(name = "idx_rate_limit_rejection_occurred", columnList = "occurred_at"),
    @Index(name = "idx_rate_limit_rejection_user_time", columnList = "user_id, occurred_at"),
    @Index(name = "idx_rate_limit_rejection_key_time", columnList = "api_key_id, occurred_at"),
    @Index(name = "idx_rate_limit_rejection_bucket", columnList = "event_date, event_hour")
})
public class RateLimitRejectionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    @Column(name = "event_date", nullable = false, length = 10)
    private String eventDate;

    @Column(name = "event_hour", nullable = false)
    private Integer eventHour;

    @Column(name = "reason", nullable = false, length = 32)
    private String reason;

    @Column(name = "service_type", length = 32)
    private String serviceType;

    @Column(name = "model_name", length = 128)
    private String modelName;

    @Column(name = "api_key_id", length = 64)
    private String apiKeyId;

    @Column(name = "user_id", length = 128)
    private String userId;

    @Column(name = "quota_metric", length = 32)
    private String quotaMetric;

    @Column(name = "quota_window", length = 16)
    private String quotaWindow;
}
