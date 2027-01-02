package org.unreal.modelrouter.monitor.businessmetrics;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 业务指标查询配置（v3.13 B1，issue #2159）。
 *
 * <p>前缀 {@code jairouter.monitoring.business-metrics}。仅在
 * {@code org.unreal.modelrouter} 的 {@code @ConfigurationPropertiesScan} 范围之外，
 * 因此显式标注 {@link Component}（与 {@code TokenUsageRetentionProperties} 同做法）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "jairouter.monitoring.business-metrics")
public class BusinessMetricsProperties {

    /** 端点总开关；关闭时查询端点返回 503 SERVICE_NOT_AVAILABLE。 */
    private boolean enabled = true;

    /** 单次查询超时（毫秒），超时返回 503 SERVICE_NOT_AVAILABLE。 */
    private int queryTimeoutMs = 10000;

    /** 允许的最大时间跨度（天）；小于等于 0 表示不限制。 */
    private int maxRangeDays = 90;

    /** 单次请求允许查询的最大指标数；小于等于 0 表示不限制。 */
    private int maxMetrics = 11;
}
