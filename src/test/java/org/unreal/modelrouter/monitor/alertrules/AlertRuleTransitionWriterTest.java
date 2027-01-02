package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleHistoryRepository;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleStateRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 告警状态迁移落库组件：CAS 成功/失败与历史写入的原子契约（v3.13 主题 A2，issue #2164）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AlertRuleTransitionWriter：CAS 守卫与历史写入")
class AlertRuleTransitionWriterTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 2, 12, 0, 0);

    @Mock
    private AlertRuleStateRepository stateRepository;

    @Mock
    private AlertRuleHistoryRepository historyRepository;

    @Mock
    private AlertRuleEventPublisher eventPublisher;

    private AlertRuleTransitionWriter writer;

    @BeforeEach
    void setUp() {
        writer = new AlertRuleTransitionWriter(stateRepository, historyRepository, eventPublisher);
    }

    private static AlertRuleEntity rule() {
        return AlertRuleEntity.builder()
                .id(1L).name("错误率过高").metric("ERROR_RATE").operator("GTE").threshold(new BigDecimal("10"))
                .windowSeconds(300).forSeconds(60).cooldownSeconds(300).severity("CRITICAL").enabled(true)
                .scopeType("MODEL").scopeValue("gpt-x").currency(null).build();
    }

    private static AlertRuleStateEntity state(final String stateName, final long version) {
        return AlertRuleStateEntity.builder().ruleId(1L).state(stateName).version(version).build();
    }

    @Test
    @DisplayName("评估迁移 CAS 成功且带 FIRING 历史 → 写历史并返回 true")
    void applyTransitionWritesHistoryOnCasSuccess() {
        AlertRuleStateEntity current = state("OK", 2L);
        AlertRuleStateMachine.HistoryEvent event =
                new AlertRuleStateMachine.HistoryEvent("FIRING", null, new BigDecimal("12.5"));
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "OK", 2L, "FIRING", null, NOW, NOW, new BigDecimal("12.5"),
                new BigDecimal("12.5"), NOW, 7L, event);
        when(stateRepository.compareAndSet(eq(1L), eq("OK"), eq(2L), eq("FIRING"), isNull(), eq(NOW),
                eq(NOW), eq(new BigDecimal("12.5")), eq(new BigDecimal("12.5")), eq(NOW), eq(7L)))
                .thenReturn(1);

        boolean applied = writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW);

        assertTrue(applied);
        ArgumentCaptor<AlertRuleHistoryEntity> captor = ArgumentCaptor.forClass(AlertRuleHistoryEntity.class);
        verify(historyRepository).save(captor.capture());
        AlertRuleHistoryEntity saved = captor.getValue();
        assertEquals(1L, saved.getRuleId());
        assertEquals("错误率过高", saved.getRuleName());
        assertEquals("CRITICAL", saved.getSeverity());
        assertEquals("ERROR_RATE", saved.getMetric());
        assertEquals("GTE", saved.getOperator());
        assertEquals(new BigDecimal("10"), saved.getThreshold());
        assertEquals(new BigDecimal("12.5"), saved.getMetricValue());
        assertEquals(300, saved.getWindowSeconds());
        assertEquals(60, saved.getForSeconds());
        assertEquals("MODEL", saved.getScopeType());
        assertEquals("gpt-x", saved.getScopeValue());
        assertNull(saved.getCurrency());
        assertEquals(NOW.minusSeconds(300), saved.getWindowStart());
        assertEquals(NOW, saved.getWindowEnd());
        assertEquals(NOW, saved.getOccurredAt());
        assertEquals("FIRING", saved.getEventType());
        assertNull(saved.getReason());
    }

    @Test
    @DisplayName("CAS 返回 0（并发冲突）→ 不写历史并返回 false")
    void applyTransitionSkipsHistoryOnCasFailure() {
        AlertRuleStateEntity current = state("FIRING", 5L);
        AlertRuleStateMachine.HistoryEvent event =
                new AlertRuleStateMachine.HistoryEvent("RESOLVED", "recovered", new BigDecimal("3"));
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "FIRING", 5L, "RESOLVED", null, null, NOW, new BigDecimal("3"),
                null, null, 1L, event);
        when(stateRepository.compareAndSet(eq(1L), eq("FIRING"), eq(5L), eq("RESOLVED"), isNull(), isNull(),
                eq(NOW), eq(new BigDecimal("3")), isNull(), isNull(), eq(1L)))
                .thenReturn(0);

        boolean applied = writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW);

        assertFalse(applied);
        verifyNoInteractions(historyRepository);
    }

    @Test
    @DisplayName("无历史事件的迁移 CAS 成功 → 不写历史并返回 true")
    void applyTransitionWithoutHistory() {
        AlertRuleStateEntity current = state("PENDING", 1L);
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "PENDING", 1L, "PENDING", NOW.minusSeconds(10), null, NOW, new BigDecimal("12"),
                null, null, 3L, null);
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        boolean applied = writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW);

        assertTrue(applied);
        verifyNoInteractions(historyRepository);
    }

    @Test
    @DisplayName("resolveFiring：FIRING → CAS 到 OK，写 RESOLVED 历史（用 lastValue，窗口 [occurredAt-window, occurredAt]）")
    void resolveFiringWritesHistoryAndResetsState() {
        AlertRuleStateEntity firing = state("FIRING", 4L);
        firing.setLastValue(new BigDecimal("15"));
        firing.setFiringValue(new BigDecimal("12"));
        when(stateRepository.compareAndSet(eq(1L), eq("FIRING"), eq(4L), eq("OK"), isNull(), isNull(),
                eq(NOW), isNull(), isNull(), isNull(), eq(0L)))
                .thenReturn(1);

        boolean resolved = writer.resolveFiring(rule(), firing, "rule_deleted", NOW);

        assertTrue(resolved);
        ArgumentCaptor<AlertRuleHistoryEntity> captor = ArgumentCaptor.forClass(AlertRuleHistoryEntity.class);
        verify(historyRepository).save(captor.capture());
        AlertRuleHistoryEntity saved = captor.getValue();
        assertEquals("RESOLVED", saved.getEventType());
        assertEquals("rule_deleted", saved.getReason());
        assertEquals(new BigDecimal("15"), saved.getMetricValue(), "优先使用最近一次评估值");
        assertEquals(NOW.minusSeconds(300), saved.getWindowStart());
        assertEquals(NOW, saved.getWindowEnd());
        assertEquals(NOW, saved.getOccurredAt());
    }

    @Test
    @DisplayName("resolveFiring：lastValue 为空时回退 firingValue，再回退 threshold")
    void resolveFiringValueFallbacks() {
        AlertRuleStateEntity firing = state("FIRING", 1L);
        firing.setFiringValue(new BigDecimal("12"));
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        writer.resolveFiring(rule(), firing, "rule_disabled", NOW);
        ArgumentCaptor<AlertRuleHistoryEntity> first = ArgumentCaptor.forClass(AlertRuleHistoryEntity.class);
        verify(historyRepository).save(first.capture());
        assertEquals(new BigDecimal("12"), first.getValue().getMetricValue());

        AlertRuleStateEntity empty = state("FIRING", 1L);
        writer.resolveFiring(rule(), empty, "rule_updated", NOW);
        ArgumentCaptor<AlertRuleHistoryEntity> all = ArgumentCaptor.forClass(AlertRuleHistoryEntity.class);
        verify(historyRepository, org.mockito.Mockito.times(2)).save(all.capture());
        assertEquals(new BigDecimal("10"), all.getAllValues().get(1).getMetricValue(), "两者都空时回退 threshold");
    }

    @Test
    @DisplayName("resolveFiring：非 FIRING 状态直接返回 false，不访问仓库")
    void resolveFiringNoopWhenNotFiring() {
        boolean resolved = writer.resolveFiring(rule(), state("PENDING", 1L), "rule_disabled", NOW);

        assertFalse(resolved);
        verifyNoInteractions(stateRepository, historyRepository);
    }

    @Test
    @DisplayName("resolveFiring：CAS 失败（已被并发恢复）→ 不写历史并返回 false")
    void resolveFiringCasFailure() {
        AlertRuleStateEntity firing = state("FIRING", 2L);
        firing.setLastValue(new BigDecimal("20"));
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(0);

        boolean resolved = writer.resolveFiring(rule(), firing, "rule_disabled", NOW);

        assertFalse(resolved);
        verify(historyRepository, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("CAS 成功且写入 FIRING 历史 → 发布 firing 事件并刷新 Gauge 为 FIRING")
    void applyTransitionPublishesFiredEvent() {
        AlertRuleStateEntity current = state("OK", 2L);
        AlertRuleStateMachine.HistoryEvent event =
                new AlertRuleStateMachine.HistoryEvent("FIRING", null, new BigDecimal("12.5"));
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "OK", 2L, "FIRING", null, NOW, NOW, new BigDecimal("12.5"),
                new BigDecimal("12.5"), NOW, 7L, event);
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW);

        verify(eventPublisher).publishFired(rule(), new BigDecimal("12.5"), NOW.minusSeconds(300), NOW);
        verify(eventPublisher).updateState(rule(), "FIRING");
    }

    @Test
    @DisplayName("CAS 成功且写入 RESOLVED 历史 → 发布 resolved 事件并刷新 Gauge 为 RESOLVED")
    void applyTransitionPublishesResolvedEvent() {
        AlertRuleStateEntity current = state("FIRING", 5L);
        AlertRuleStateMachine.HistoryEvent event =
                new AlertRuleStateMachine.HistoryEvent("RESOLVED", "recovered", new BigDecimal("3"));
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "FIRING", 5L, "RESOLVED", null, null, NOW, new BigDecimal("3"),
                null, null, 1L, event);
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW);

        verify(eventPublisher).publishResolved(rule(), new BigDecimal("3"), NOW.minusSeconds(300), NOW);
        verify(eventPublisher).updateState(rule(), "RESOLVED");
    }

    @Test
    @DisplayName("FIRING 状态只更新 lastNotifiedAt（无历史）→ 发布 repeat 事件")
    void applyTransitionPublishesRepeat() {
        AlertRuleStateEntity current = state("FIRING", 5L);
        current.setLastNotifiedAt(NOW.minusSeconds(300));
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "FIRING", 5L, "FIRING", null, NOW.minusSeconds(600), NOW, new BigDecimal("12"),
                new BigDecimal("12"), NOW, 7L, null);
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW);

        verify(eventPublisher).publishRepeat(rule(), new BigDecimal("12"), NOW.minusSeconds(300), NOW);
        verify(eventPublisher).updateState(rule(), "FIRING");
        verifyNoInteractions(historyRepository);
    }

    @Test
    @DisplayName("FIRING 且通知时间未变化（冷却未到）→ 不发布 repeat")
    void applyTransitionSkipsRepeatWhenNotNotified() {
        AlertRuleStateEntity current = state("FIRING", 5L);
        current.setLastNotifiedAt(NOW);
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "FIRING", 5L, "FIRING", null, NOW.minusSeconds(600), NOW, new BigDecimal("12"),
                new BigDecimal("12"), NOW, 7L, null);
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW);

        verify(eventPublisher).updateState(rule(), "FIRING");
        verify(eventPublisher, never()).publishRepeat(any(), any(), any(), any());
    }

    @Test
    @DisplayName("CAS 失败 → 不发布任何事件、不刷新 Gauge")
    void casFailureDoesNotPublish() {
        AlertRuleStateEntity current = state("OK", 2L);
        AlertRuleStateMachine.HistoryEvent event =
                new AlertRuleStateMachine.HistoryEvent("FIRING", null, new BigDecimal("12.5"));
        AlertRuleStateMachine.Transition transition = new AlertRuleStateMachine.Transition(
                "OK", 2L, "FIRING", null, NOW, NOW, new BigDecimal("12.5"),
                new BigDecimal("12.5"), NOW, 7L, event);
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(0);

        assertFalse(writer.applyTransition(rule(), current, transition, NOW.minusSeconds(300), NOW, NOW));

        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("resolveFiring 成功 → 发布 resolved 事件并把 Gauge 刷新为 OK")
    void resolveFiringPublishesResolved() {
        AlertRuleStateEntity firing = state("FIRING", 4L);
        firing.setLastValue(new BigDecimal("15"));
        when(stateRepository.compareAndSet(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        writer.resolveFiring(rule(), firing, "rule_disabled", NOW);

        verify(eventPublisher).publishResolved(rule(), new BigDecimal("15"), NOW.minusSeconds(300), NOW);
        verify(eventPublisher).updateState(rule(), "OK");
    }
}
