package org.unreal.modelrouter.monitor.alertrules;

import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 自定义告警规则状态机（v3.13 主题 A2，issue #2164）。
 *
 * <p>纯函数：输入当前状态行、本轮样本值与时间，输出要条件更新的目标状态与（若发生）
 * 一条历史的规格。不访问数据库、不产出通知（通知与指标增量归 A3）。</p>
 *
 * <p>状态迁移规则见 {@code innerdoc/02-架构与设计/v3.13-A-自定义告警规则设计.md} §4.3：
 * OK→PENDING / FIRING、PENDING→FIRING / OK、FIRING→FIRING / RESOLVED、RESOLVED→OK / FIRING；
 * 无样本（{@code sampleCount == 0} 或值为 null）时只更新 lastEvaluatedAt 与 lastValue=null，
 * 不触发也不恢复。</p>
 */
public final class AlertRuleStateMachine {

    private AlertRuleStateMachine() {
    }

    /**
     * 一次状态迁移要落库的一条历史。{@code eventType} 为 FIRING / RESOLVED；
     * {@code reason} 仅恢复类事件有值。
     */
    public record HistoryEvent(String eventType, String reason, BigDecimal metricValue) {
    }

    /**
     * 条件更新（CAS）的目标值。{@code expectedState/expectedVersion} 来自读取时的状态行，
     * 用于 {@code UPDATE ... WHERE state = :expectedState AND version = :expectedVersion}。
     */
    public record Transition(
            String expectedState,
            long expectedVersion,
            String state,
            LocalDateTime pendingSince,
            LocalDateTime firingSince,
            LocalDateTime lastEvaluatedAt,
            BigDecimal lastValue,
            BigDecimal firingValue,
            LocalDateTime lastNotifiedAt,
            long lastSampleCount,
            HistoryEvent history) {
    }

    /**
     * 评估一条规则的一次状态迁移。
     *
     * @param rule        规则定义（读取 metric/operator/threshold/for_seconds/cooldown_seconds）
     * @param current     当前状态行（非 null；state 为 null 视为 OK，version 为 null 视为 0）
     * @param value       本轮窗口样本值；无样本时可为 null
     * @param sampleCount 本轮窗口样本数
     * @param now         本轮评估时间（也是迁移发生时间）
     */
    public static Transition evaluate(final AlertRuleEntity rule,
                                      final AlertRuleStateEntity current,
                                      final BigDecimal value,
                                      final long sampleCount,
                                      final LocalDateTime now) {
        final String expectedState = current.getState() == null
                ? AlertRuleState.OK.name()
                : current.getState();
        final long expectedVersion = current.getVersion() == null ? 0L : current.getVersion();
        String state = expectedState;
        LocalDateTime pendingSince = current.getPendingSince();
        LocalDateTime firingSince = current.getFiringSince();
        BigDecimal firingValue = current.getFiringValue();
        LocalDateTime lastNotifiedAt = current.getLastNotifiedAt();
        BigDecimal lastValue = null;
        long lastSampleCount = 0L;
        HistoryEvent history = null;

        if (sampleCount > 0 && value != null) {
            lastValue = value;
            lastSampleCount = sampleCount;
            final boolean conditionMet = conditionMet(rule, value);
            if (AlertRuleState.PENDING.name().equals(expectedState)) {
                if (conditionMet) {
                    final LocalDateTime since = pendingSince == null ? now : pendingSince;
                    if (!now.isBefore(since.plusSeconds(forSeconds(rule)))) {
                        state = AlertRuleState.FIRING.name();
                        pendingSince = null;
                        firingSince = now;
                        firingValue = value;
                        lastNotifiedAt = now;
                        history = new HistoryEvent(AlertRuleState.FIRING.name(), null, value);
                    } else {
                        pendingSince = since;
                        firingSince = null;
                        firingValue = null;
                        lastNotifiedAt = null;
                    }
                } else {
                    state = AlertRuleState.OK.name();
                    pendingSince = null;
                    firingSince = null;
                    firingValue = null;
                    lastNotifiedAt = null;
                }
            } else if (AlertRuleState.FIRING.name().equals(expectedState)) {
                if (conditionMet) {
                    if (firingSince == null) {
                        firingSince = now;
                    }
                    if (firingValue == null) {
                        firingValue = value;
                    }
                    final int cooldown = cooldownSeconds(rule);
                    if (cooldown > 0
                            && (lastNotifiedAt == null
                                || !now.isBefore(lastNotifiedAt.plusSeconds(cooldown)))) {
                        lastNotifiedAt = now;
                    }
                } else {
                    state = AlertRuleState.RESOLVED.name();
                    pendingSince = null;
                    firingSince = null;
                    firingValue = null;
                    lastNotifiedAt = null;
                    history = new HistoryEvent(AlertRuleState.RESOLVED.name(), "recovered", value);
                }
            } else {
                // OK / RESOLVED / 未知取值按 OK 处理
                pendingSince = null;
                firingSince = null;
                firingValue = null;
                lastNotifiedAt = null;
                if (conditionMet) {
                    if (forSeconds(rule) <= 0) {
                        state = AlertRuleState.FIRING.name();
                        firingSince = now;
                        firingValue = value;
                        lastNotifiedAt = now;
                        history = new HistoryEvent(AlertRuleState.FIRING.name(), null, value);
                    } else {
                        state = AlertRuleState.PENDING.name();
                        pendingSince = now;
                    }
                } else {
                    state = AlertRuleState.OK.name();
                }
            }
        }

        return new Transition(expectedState, expectedVersion, state, pendingSince, firingSince,
                now, lastValue, firingValue, lastNotifiedAt, lastSampleCount, history);
    }

    private static boolean conditionMet(final AlertRuleEntity rule, final BigDecimal value) {
        final AlertRuleOperator operator = AlertRuleOperator.fromString(rule.getOperator());
        if (operator == null) {
            throw new IllegalStateException("未知比较符: " + rule.getOperator());
        }
        final BigDecimal threshold = rule.getThreshold();
        if (threshold == null) {
            throw new IllegalStateException("告警阈值不能为空");
        }
        final int cmp = value.compareTo(threshold);
        return switch (operator) {
            case GT -> cmp > 0;
            case GTE -> cmp >= 0;
            case LT -> cmp < 0;
            case LTE -> cmp <= 0;
        };
    }

    static int forSeconds(final AlertRuleEntity rule) {
        final Integer v = rule.getForSeconds();
        return v == null ? 0 : Math.max(0, v);
    }

    static int cooldownSeconds(final AlertRuleEntity rule) {
        final Integer v = rule.getCooldownSeconds();
        return v == null ? 0 : Math.max(0, v);
    }
}
