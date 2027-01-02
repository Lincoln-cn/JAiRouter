package org.unreal.modelrouter.monitor.alertrules;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleHistoryRepository;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleStateRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 自定义告警规则状态迁移的落库组件（v3.13 主题 A2，issue #2164）。
 *
 * <p>把「条件更新状态行 → 条件更新成功才写历史」收在一个事务里；状态更新使用
 * {@code WHERE state = :expected AND version = :expectedVersion} 的 CAS，冲突（返回 0）
 * 时放弃历史写入，由下一次评估重新读取状态。禁用/删除/条件变更时的 RESOLVED 落库
 * 也走同一个 CAS。CAS 成功后（A3，issue #2165）按迁移结果输出结构化日志/Prometheus 事件，
 * 并刷新规则状态 Gauge；出口异常被 {@link AlertRuleEventPublisher} 兜底，不影响事务。</p>
 */
@Component
@RequiredArgsConstructor
public class AlertRuleTransitionWriter {

    private final AlertRuleStateRepository stateRepository;
    private final AlertRuleHistoryRepository historyRepository;
    private final AlertRuleEventPublisher eventPublisher;

    /**
     * 应用一次评估迁移。
     *
     * @return true 表示 CAS 成功（若迁移带历史则已写入）；false 表示状态已被其他写入方改过
     */
    @Transactional
    public boolean applyTransition(final AlertRuleEntity ruleSnapshot,
                                   final AlertRuleStateEntity state,
                                   final AlertRuleStateMachine.Transition transition,
                                   final LocalDateTime windowStart,
                                   final LocalDateTime windowEnd,
                                   final LocalDateTime occurredAt) {
        final int updated = stateRepository.compareAndSet(
                state.getRuleId(),
                transition.expectedState(),
                transition.expectedVersion(),
                transition.state(),
                transition.pendingSince(),
                transition.firingSince(),
                transition.lastEvaluatedAt(),
                transition.lastValue(),
                transition.firingValue(),
                transition.lastNotifiedAt(),
                transition.lastSampleCount());
        if (updated == 0) {
            return false;
        }
        if (transition.history() != null) {
            final AlertRuleHistoryEntity saved = history(ruleSnapshot, transition.history(),
                    windowStart, windowEnd, occurredAt);
            historyRepository.save(saved);
            if (AlertRuleState.FIRING.name().equals(transition.history().eventType())) {
                eventPublisher.publishFired(ruleSnapshot, saved.getMetricValue(),
                        saved.getWindowStart(), saved.getWindowEnd());
            } else if (AlertRuleState.RESOLVED.name().equals(transition.history().eventType())) {
                eventPublisher.publishResolved(ruleSnapshot, saved.getMetricValue(),
                        saved.getWindowStart(), saved.getWindowEnd());
            }
        } else if (isRepeat(state, transition)) {
            eventPublisher.publishRepeat(ruleSnapshot, repeatValue(ruleSnapshot, transition),
                    windowStart, windowEnd);
        }
        eventPublisher.updateState(ruleSnapshot, transition.state());
        return true;
    }

    /**
     * 重复提醒的识别：状态机在 FIRING + 条件成立 + 冷却到期时只更新 lastNotifiedAt
     * （state 仍为 FIRING、history 为 null），不与迁移共用历史事件。
     */
    private static boolean isRepeat(final AlertRuleStateEntity state,
                                    final AlertRuleStateMachine.Transition transition) {
        return transition.history() == null
                && AlertRuleState.FIRING.name().equals(transition.expectedState())
                && AlertRuleState.FIRING.name().equals(transition.state())
                && transition.lastNotifiedAt() != null
                && (state == null || !Objects.equals(state.getLastNotifiedAt(), transition.lastNotifiedAt()));
    }

    private static BigDecimal repeatValue(final AlertRuleEntity ruleSnapshot,
                                          final AlertRuleStateMachine.Transition transition) {
        if (transition.lastValue() != null) {
            return transition.lastValue();
        }
        return ruleSnapshot.getThreshold() == null ? BigDecimal.ZERO : ruleSnapshot.getThreshold();
    }

    /**
     * 生命周期操作（禁用/删除/条件变更）使 FIRING 规则归位时写一次 RESOLVED 历史，
     * 并把状态行重置为 OK（清空 pending/firing/通知时间戳）。
     *
     * @param reason rule_disabled / rule_updated / rule_deleted
     * @return true 表示写入了恢复历史
     */
    @Transactional
    public boolean resolveFiring(final AlertRuleEntity ruleSnapshot,
                                 final AlertRuleStateEntity state,
                                 final String reason,
                                 final LocalDateTime occurredAt) {
        if (state == null || !AlertRuleState.FIRING.name().equals(state.getState())) {
            return false;
        }
        final int windowSeconds = ruleSnapshot.getWindowSeconds() == null
                ? 0
                : Math.max(0, ruleSnapshot.getWindowSeconds());
        final LocalDateTime windowStart = occurredAt.minusSeconds(windowSeconds);
        final BigDecimal value = resolveValue(ruleSnapshot, state);
        final AlertRuleStateMachine.HistoryEvent event = new AlertRuleStateMachine.HistoryEvent(
                AlertRuleState.RESOLVED.name(), reason, value);
        final int updated = stateRepository.compareAndSet(
                state.getRuleId(),
                AlertRuleState.FIRING.name(),
                state.getVersion() == null ? 0L : state.getVersion(),
                AlertRuleState.OK.name(),
                null, null, occurredAt, null, null, null, 0L);
        if (updated == 0) {
            return false;
        }
        final AlertRuleHistoryEntity saved = history(ruleSnapshot, event, windowStart, occurredAt, occurredAt);
        historyRepository.save(saved);
        eventPublisher.publishResolved(ruleSnapshot, saved.getMetricValue(),
                saved.getWindowStart(), saved.getWindowEnd());
        eventPublisher.updateState(ruleSnapshot, AlertRuleState.OK.name());
        return true;
    }

    private static BigDecimal resolveValue(final AlertRuleEntity ruleSnapshot,
                                           final AlertRuleStateEntity state) {
        if (state.getLastValue() != null) {
            return state.getLastValue();
        }
        if (state.getFiringValue() != null) {
            return state.getFiringValue();
        }
        return ruleSnapshot.getThreshold() == null ? BigDecimal.ZERO : ruleSnapshot.getThreshold();
    }

    private static AlertRuleHistoryEntity history(final AlertRuleEntity rule,
                                                  final AlertRuleStateMachine.HistoryEvent event,
                                                  final LocalDateTime windowStart,
                                                  final LocalDateTime windowEnd,
                                                  final LocalDateTime occurredAt) {
        BigDecimal value = event.metricValue();
        if (value == null) {
            value = rule.getThreshold();
        }
        if (value == null) {
            value = BigDecimal.ZERO;
        }
        return AlertRuleHistoryEntity.builder()
                .ruleId(rule.getId())
                .ruleName(rule.getName())
                .severity(rule.getSeverity())
                .metric(rule.getMetric())
                .operator(rule.getOperator())
                .threshold(rule.getThreshold())
                .metricValue(value)
                .windowSeconds(rule.getWindowSeconds() == null ? 0 : rule.getWindowSeconds())
                .forSeconds(rule.getForSeconds() == null ? 0 : rule.getForSeconds())
                .scopeType(rule.getScopeType())
                .scopeValue(rule.getScopeValue())
                .currency(rule.getCurrency())
                .windowStart(windowStart)
                .windowEnd(windowEnd)
                .occurredAt(occurredAt)
                .eventType(event.eventType())
                .reason(event.reason())
                .build();
    }
}
