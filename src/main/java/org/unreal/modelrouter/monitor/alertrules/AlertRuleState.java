package org.unreal.modelrouter.monitor.alertrules;

/**
 * 自定义告警规则运行态的状态机取值（v3.13 主题 A2，issue #2164）。
 *
 * <p>取值持久化在 {@code alert_rule_state.state}，大小写敏感，一律用枚举名。</p>
 */
public enum AlertRuleState {

    /** 正常：条件未成立。 */
    OK,

    /** 待触发：条件成立但未满 {@code for_seconds}。 */
    PENDING,

    /** 告警中：条件成立且持续满 {@code for_seconds}。 */
    FIRING,

    /** 已恢复：触发后回落到条件不成立；下一轮评估仍不成立时归位为 OK。 */
    RESOLVED
}
