package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 告警规则状态机纯函数测试（v3.13 主题 A2，issue #2164）。
 */
@DisplayName("AlertRuleStateMachine：迁移表、for/cooldown 与无样本语义")
class AlertRuleStateMachineTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 2, 12, 0, 0);

    private static AlertRuleEntity.AlertRuleEntityBuilder rule(final String operator, final BigDecimal threshold) {
        return AlertRuleEntity.builder()
                .id(1L).name("r1").metric("ERROR_RATE").operator(operator)
                .threshold(threshold).windowSeconds(300).forSeconds(0).cooldownSeconds(0)
                .severity("WARNING").enabled(true).scopeType("GLOBAL");
    }

    private static AlertRuleStateEntity state(final String stateName) {
        return AlertRuleStateEntity.builder().ruleId(1L).state(stateName).version(3L).build();
    }

    @Test
    @DisplayName("OK + 条件满足 + for_seconds=0 → 立即 FIRING，写 FIRING 历史并设通知时间")
    void okToFiringImmediatelyWhenForZero() {
        AlertRuleStateEntity current = state("OK");
        AlertRuleStateMachine.Transition t =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).build(),
                        current, new BigDecimal("20"), 5L, NOW);

        assertEquals("OK", t.expectedState());
        assertEquals(3L, t.expectedVersion());
        assertEquals("FIRING", t.state());
        assertEquals(NOW, t.firingSince());
        assertEquals(new BigDecimal("20"), t.firingValue());
        assertEquals(NOW, t.lastNotifiedAt());
        assertEquals(new BigDecimal("20"), t.lastValue());
        assertEquals(5L, t.lastSampleCount());
        assertEquals(NOW, t.lastEvaluatedAt());
        assertNull(t.pendingSince());
        assertNotNull(t.history());
        assertEquals("FIRING", t.history().eventType());
        assertNull(t.history().reason());
        assertEquals(new BigDecimal("20"), t.history().metricValue());
    }

    @Test
    @DisplayName("OK + 条件满足 + for_seconds>0 → PENDING，写 pendingSince，不写历史")
    void okToPendingWhenForPositive() {
        AlertRuleStateEntity current = state("OK");
        AlertRuleStateMachine.Transition t =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).forSeconds(60).build(),
                        current, new BigDecimal("20"), 5L, NOW);

        assertEquals("PENDING", t.state());
        assertEquals(NOW, t.pendingSince());
        assertNull(t.firingSince());
        assertNull(t.lastNotifiedAt());
        assertNull(t.history());
        assertEquals(new BigDecimal("20"), t.lastValue());
    }

    @Test
    @DisplayName("PENDING 未满 for_seconds 保持 PENDING；满时转 FIRING")
    void pendingWaitsForDuration() {
        AlertRuleEntity rule = rule("GT", new BigDecimal("10")).forSeconds(60).build();
        AlertRuleStateEntity pending = state("PENDING");
        pending.setPendingSince(NOW.minusSeconds(30));

        AlertRuleStateMachine.Transition early =
                AlertRuleStateMachine.evaluate(rule, pending, new BigDecimal("20"), 5L, NOW);
        assertEquals("PENDING", early.state());
        assertEquals(NOW.minusSeconds(30), early.pendingSince());
        assertNull(early.firingSince());
        assertNull(early.lastNotifiedAt());
        assertNull(early.history());

        pending.setPendingSince(NOW.minusSeconds(60));
        AlertRuleStateMachine.Transition due =
                AlertRuleStateMachine.evaluate(rule, pending, new BigDecimal("20"), 5L, NOW);
        assertEquals("FIRING", due.state());
        assertNull(due.pendingSince());
        assertEquals(NOW, due.firingSince());
        assertEquals(NOW, due.lastNotifiedAt());
        assertNotNull(due.history());
        assertEquals("FIRING", due.history().eventType());
    }

    @Test
    @DisplayName("PENDING 条件不再满足 → 回 OK 并清空字段，不写历史")
    void pendingConditionFalseResetsToOk() {
        AlertRuleStateEntity pending = state("PENDING");
        pending.setPendingSince(NOW.minusSeconds(30));

        AlertRuleStateMachine.Transition t =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).forSeconds(60).build(),
                        pending, new BigDecimal("5"), 5L, NOW);

        assertEquals("OK", t.state());
        assertNull(t.pendingSince());
        assertNull(t.firingSince());
        assertNull(t.firingValue());
        assertNull(t.lastNotifiedAt());
        assertNull(t.history());
    }

    @Test
    @DisplayName("FIRING 仍满足：保持 FIRING，cooldown 内不刷新通知时间，冷却到期刷新")
    void firingStaysAndRespectsCooldown() {
        AlertRuleEntity rule = rule("GT", new BigDecimal("10")).cooldownSeconds(60).build();
        AlertRuleStateEntity firing = state("FIRING");
        firing.setFiringSince(NOW.minusSeconds(300));
        firing.setFiringValue(new BigDecimal("15"));
        firing.setLastNotifiedAt(NOW.minusSeconds(30));

        AlertRuleStateMachine.Transition within =
                AlertRuleStateMachine.evaluate(rule, firing, new BigDecimal("20"), 5L, NOW);
        assertEquals("FIRING", within.state());
        assertEquals(NOW.minusSeconds(300), within.firingSince(), "firingSince 保留首次进入时间");
        assertEquals(new BigDecimal("15"), within.firingValue(), "firingValue 保留首次触发值");
        assertEquals(NOW.minusSeconds(30), within.lastNotifiedAt(), "冷却内不刷新通知时间");
        assertNull(within.history());

        firing.setLastNotifiedAt(NOW.minusSeconds(60));
        AlertRuleStateMachine.Transition afterCooldown =
                AlertRuleStateMachine.evaluate(rule, firing, new BigDecimal("20"), 5L, NOW);
        assertEquals("FIRING", afterCooldown.state());
        assertEquals(NOW, afterCooldown.lastNotifiedAt(), "冷却到期刷新通知时间");
        assertNull(afterCooldown.history(), "持续 FIRING 不重复写历史");
    }

    @Test
    @DisplayName("FIRING 条件不再满足 → RESOLVED，写 recovered 历史并清空")
    void firingConditionFalseResolves() {
        AlertRuleStateEntity firing = state("FIRING");
        firing.setFiringSince(NOW.minusSeconds(300));
        firing.setLastNotifiedAt(NOW.minusSeconds(300));

        AlertRuleStateMachine.Transition t =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).build(),
                        firing, new BigDecimal("5"), 5L, NOW);

        assertEquals("RESOLVED", t.state());
        assertNull(t.pendingSince());
        assertNull(t.firingSince());
        assertNull(t.firingValue());
        assertNull(t.lastNotifiedAt());
        assertNotNull(t.history());
        assertEquals("RESOLVED", t.history().eventType());
        assertEquals("recovered", t.history().reason());
        assertEquals(new BigDecimal("5"), t.history().metricValue());
    }

    @Test
    @DisplayName("RESOLVED 再次满足：for=0 直接 FIRING，for>0 走 PENDING；否则回 OK")
    void resolvedRestarts() {
        AlertRuleStateEntity resolved = state("RESOLVED");

        AlertRuleStateMachine.Transition firing =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).build(),
                        resolved, new BigDecimal("20"), 5L, NOW);
        assertEquals("FIRING", firing.state());
        assertEquals("FIRING", firing.history().eventType());

        AlertRuleStateEntity resolved2 = state("RESOLVED");
        AlertRuleStateMachine.Transition pending =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).forSeconds(30).build(),
                        resolved2, new BigDecimal("20"), 5L, NOW);
        assertEquals("PENDING", pending.state());
        assertEquals(NOW, pending.pendingSince());
        assertNull(pending.history());

        AlertRuleStateMachine.Transition ok =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).build(),
                        state("RESOLVED"), new BigDecimal("5"), 5L, NOW);
        assertEquals("OK", ok.state());
        assertNull(ok.history());
    }

    @Test
    @DisplayName("无样本：状态保持、lastValue 置空、lastSampleCount=0，不产生历史")
    void noSamplesKeepsState() {
        AlertRuleStateEntity firing = state("FIRING");
        firing.setFiringSince(NOW.minusSeconds(100));
        firing.setFiringValue(new BigDecimal("15"));
        firing.setLastNotifiedAt(NOW.minusSeconds(100));

        AlertRuleStateMachine.Transition t =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).build(),
                        firing, null, 0L, NOW);
        assertEquals("FIRING", t.state());
        assertEquals(NOW.minusSeconds(100), t.firingSince());
        assertEquals(new BigDecimal("15"), t.firingValue());
        assertNull(t.lastValue());
        assertEquals(0L, t.lastSampleCount());
        assertNull(t.history());

        AlertRuleStateMachine.Transition countZero =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).build(),
                        state("OK"), new BigDecimal("20"), 0L, NOW);
        assertEquals("OK", countZero.state());
        assertNull(countZero.history());
        assertNull(countZero.lastValue());
    }

    @Test
    @DisplayName("比较符 GT/GTE/LT/LTE 语义正确")
    void operators() {
        AlertRuleStateEntity ok = state("OK");
        assertTrue(isFiring("GT", "10", "11"));
        assertFalse(isFiring("GT", "10", "10"));
        assertTrue(isFiring("GTE", "10", "10"));
        assertFalse(isFiring("LT", "10", "10"));
        assertTrue(isFiring("LT", "10", "9"));
        assertTrue(isFiring("LTE", "10", "10"));
        assertFalse(isFiring("LTE", "10", "11"));
        assertEquals("OK", AlertRuleStateMachine.evaluate(
                rule("GT", new BigDecimal("10")).build(), ok, new BigDecimal("10"), 1L, NOW).state());
    }

    private static boolean isFiring(final String operator, final String threshold, final String value) {
        AlertRuleStateMachine.Transition t = AlertRuleStateMachine.evaluate(
                rule(operator, new BigDecimal(threshold)).build(),
                state("OK"), new BigDecimal(value), 1L, NOW);
        return "FIRING".equals(t.state());
    }

    @Test
    @DisplayName("state/version 为 null 时按 OK/0 处理；未知操作符或空阈值抛 IllegalStateException")
    void nullDefaultsAndInvalidDefinition() {
        AlertRuleStateEntity blank = AlertRuleStateEntity.builder().ruleId(1L).build();
        AlertRuleStateMachine.Transition t =
                AlertRuleStateMachine.evaluate(rule("GT", new BigDecimal("10")).build(),
                        blank, new BigDecimal("20"), 1L, NOW);
        assertEquals("OK", t.expectedState());
        assertEquals(0L, t.expectedVersion());
        assertEquals("FIRING", t.state());

        assertThrows(IllegalStateException.class, () -> AlertRuleStateMachine.evaluate(
                rule("BOGUS", BigDecimal.ONE).build(), state("OK"), BigDecimal.TEN, 1L, NOW));
        assertThrows(IllegalStateException.class, () -> AlertRuleStateMachine.evaluate(
                rule("GT", null).build(), state("OK"), BigDecimal.TEN, 1L, NOW));
    }

    @Test
    @DisplayName("for/cooldown 负数或 null 归一为 0")
    void durationHelpersClamp() {
        assertEquals(0, AlertRuleStateMachine.forSeconds(rule("GT", BigDecimal.ONE).forSeconds(null).build()));
        assertEquals(0, AlertRuleStateMachine.forSeconds(rule("GT", BigDecimal.ONE).forSeconds(-5).build()));
        assertEquals(0, AlertRuleStateMachine.cooldownSeconds(rule("GT", BigDecimal.ONE).cooldownSeconds(null).build()));
        assertEquals(0, AlertRuleStateMachine.cooldownSeconds(rule("GT", BigDecimal.ONE).cooldownSeconds(-1).build()));
    }
}
