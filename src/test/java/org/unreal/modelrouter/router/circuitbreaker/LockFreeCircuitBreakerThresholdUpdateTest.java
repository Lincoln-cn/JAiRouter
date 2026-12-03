package org.unreal.modelrouter.router.circuitbreaker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 熔断阈值的运行时更新（#1367 后续，多副本共享阈值）。
 *
 * <p>回归的是「改阈值只能重建熔断器」这个旧前提：重建会清零失败计数，阈值收敛的那一刻
 * 「已累计的失败」凭空消失。本类钉住 {@link LockFreeCircuitBreaker#setFailureThreshold(int)}
 * 的三条契约：阈值就地换新、失败计数与状态不丢、非法值不受理。</p>
 */
class LockFreeCircuitBreakerThresholdUpdateTest {

    private static final String INSTANCE = "inst-threshold-update";

    private static LockFreeCircuitBreaker newBreaker(final int failureThreshold) {
        return new LockFreeCircuitBreaker(INSTANCE, failureThreshold, 60000L, 2);
    }

    private static int intValue(final LockFreeCircuitBreaker breaker, final String field) {
        return ((Number) breaker.getStateDetail().get(field)).intValue();
    }

    @Test
    @DisplayName("THU-001: setFailureThreshold 换上新阈值，已累计的失败计数原样保留")
    void updatesThresholdWithoutDroppingFailureCount() {
        final LockFreeCircuitBreaker breaker = newBreaker(5);
        breaker.onFailure();
        breaker.onFailure();

        breaker.setFailureThreshold(8);

        assertEquals(8, intValue(breaker, "failureThreshold"), "阈值应已就地换新");
        assertEquals(2, intValue(breaker, "failureCount"), "失败计数不该被清零");
    }

    @Test
    @DisplayName("THU-002: 阈值收紧后立刻按新基准判定，已累计的失败不再拿宽限")
    void tightenedThresholdAppliesToAccumulatedFailures() {
        final LockFreeCircuitBreaker breaker = newBreaker(5);
        breaker.onFailure();
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(), "阈值 5 时两次失败还不该打开");

        // 收紧到 2：已累计的两次失败正好顶到新阈值，下一次失败即熔断
        breaker.setFailureThreshold(2);
        assertEquals(2, intValue(breaker, "failureCount"), "收紧阈值不得清掉已累计的失败");

        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(),
                "阈值收紧到 2 后累计 3 次失败应当熔断（若实现把计数清零了，这里会仍是 CLOSED）");
    }

    @Test
    @DisplayName("THU-003: 阈值不变时静默返回，计数不动")
    void sameThresholdKeepsCounters() {
        final LockFreeCircuitBreaker breaker = newBreaker(5);
        breaker.onFailure();

        breaker.setFailureThreshold(5);

        assertEquals(5, intValue(breaker, "failureThreshold"));
        assertEquals(1, intValue(breaker, "failureCount"));
    }

    @Test
    @DisplayName("THU-004: 非法阈值（0 / 负数）被忽略，阈值与计数都不受影响")
    void rejectsNonPositiveThreshold() {
        final LockFreeCircuitBreaker breaker = newBreaker(5);
        breaker.onFailure();

        breaker.setFailureThreshold(0);
        breaker.setFailureThreshold(-3);

        assertEquals(5, intValue(breaker, "failureThreshold"), "非法值不该覆盖原阈值");
        assertEquals(1, intValue(breaker, "failureCount"));
    }

    @Test
    @DisplayName("THU-005: 换阈值不改熔断状态（打开中的熔断器不被顺手关上）")
    void updateKeepsState() {
        final LockFreeCircuitBreaker breaker = newBreaker(2);
        breaker.onFailure();
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());

        breaker.setFailureThreshold(10);

        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(), "换阈值不该顺手把状态改掉");
    }
}
