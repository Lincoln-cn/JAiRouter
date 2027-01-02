package org.unreal.modelrouter.monitor.rejection;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 限流拒绝统计配置（v3.13.1 R，issue #2180）。
 *
 * <p>默认值与 {@code config/monitor/rejection-stats.yml} 一致：
 * enabled=true、query-timeout-ms=10000、buffer-size=10000、batch-size=100、
 * retention-days=30（可配置，保留期同时是查询跨度上限）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "jairouter.monitoring.rejection-stats")
public class RejectionStatsProperties {

    /** 统计/查询/写入总开关；关闭时 recorder 不接收事件、查询接口返回 503。 */
    private boolean enabled = true;

    /** 查询超时（毫秒）；超时返回 503。 */
    private long queryTimeoutMs = 10000L;

    /** 异步写入有界队列容量。 */
    private int bufferSize = 10000;

    /** 批量写入的批大小。 */
    private int batchSize = 100;

    /** 事件保留天数（默认 30，同时是查询跨度上限）。 */
    private int retentionDays = 30;
}
