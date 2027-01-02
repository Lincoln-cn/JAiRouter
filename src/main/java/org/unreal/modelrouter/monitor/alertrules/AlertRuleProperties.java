package org.unreal.modelrouter.monitor.alertrules;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 自定义告警规则配置（v3.13 主题 A1，issue #2163）。
 *
 * <p>对应 {@code config/monitor/alert-rules.yml} 的
 * {@code jairouter.monitoring.alert-rules} 前缀。{@code max-rules} 由 A1 的创建接口消费；
 * {@code enabled}/{@code evaluation-interval-seconds} 供 A2 评估调度消费，
 * {@code history-retention-days} 供 A3 清理调度消费（见 issue #2164 / #2165）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "jairouter.monitoring.alert-rules")
public class AlertRuleProperties {

    /** 评估调度总开关（规则 CRUD 不受影响）。 */
    private boolean enabled = true;

    /** 评估间隔（秒），[10, 300]。 */
    private int evaluationIntervalSeconds = 30;

    /** 规则数量上限，[1, 1000]。 */
    private int maxRules = 200;

    /** 告警历史保留天数，[1, 3650]。 */
    private int historyRetentionDays = 90;
}
