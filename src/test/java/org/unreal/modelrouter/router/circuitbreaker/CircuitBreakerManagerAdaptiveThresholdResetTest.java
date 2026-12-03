package org.unreal.modelrouter.router.circuitbreaker;

import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

import java.lang.reflect.Field;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1383：自适应阈值缓存必须与熔断器同生命周期。
 * <p>
 * 原实现 resetCircuitBreaker 只移除主 map，adaptiveFailureThresholds 残留旧阈值，
 * 实例 ID 复用时新熔断器会带上旧自适应阈值。A/B：去掉 resetCircuitBreaker 里的
 * adaptiveFailureThresholds.remove(key)，阈值断言与 map 断言转红。
 */
class CircuitBreakerManagerAdaptiveThresholdResetTest {

    private CircuitBreakerManager newManager() {
        final ModelRouterProperties properties = new ModelRouterProperties();
        properties.getCircuitBreaker().setFailureThreshold(5);
        properties.getCircuitBreaker().setTimeout(60000L);
        properties.getCircuitBreaker().setSuccessThreshold(2);
        final CircuitBreakerManager manager = new CircuitBreakerManager();
        manager.initialize(properties);
        return manager;
    }

    private int failureThreshold(final CircuitBreaker breaker) {
        final Map<String, Object> detail = ((LockFreeCircuitBreaker) breaker).getStateDetail();
        return ((Number) detail.get("failureThreshold")).intValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Integer> adaptiveThresholds(final CircuitBreakerManager manager) throws ReflectiveOperationException {
        final Field field = CircuitBreakerManager.class.getDeclaredField("adaptiveFailureThresholds");
        field.setAccessible(true);
        return (Map<String, Integer>) field.get(manager);
    }

    @Test
    void resetCircuitBreaker_clearsAdaptiveThresholdAndRebuildsDefault() throws Exception {
        final CircuitBreakerManager manager = newManager();
        final String key = "inst-reused";

        final CircuitBreaker original = manager.getCircuitBreaker(key, null);
        assertThat(failureThreshold(original)).isEqualTo(5);
        manager.updateFailureThreshold(key, null, 3);
        assertThat(failureThreshold(original)).isEqualTo(3);

        manager.resetCircuitBreaker(key, null);

        assertThat(adaptiveThresholds(manager))
                .as("reset 后自适应阈值不得残留（#1383）")
                .doesNotContainKey(key);

        final CircuitBreaker rebuilt = manager.getCircuitBreaker(key, null);
        assertThat(rebuilt).isNotSameAs(original);
        assertThat(failureThreshold(rebuilt))
                .as("实例 ID 复用重建后必须用配置默认阈值，而非旧自适应阈值（#1383）")
                .isEqualTo(5);
    }

    @Test
    void resetCircuitBreakerInPlace_keepsAdaptiveThreshold() {
        final CircuitBreakerManager manager = newManager();
        final String key = "inst-manual";

        final CircuitBreaker breaker = manager.getCircuitBreaker(key, null);
        manager.updateFailureThreshold(key, null, 3);
        manager.resetCircuitBreakerInPlace(key);

        assertThat(manager.getCircuitBreaker(key, null)).isSameAs(breaker);
        assertThat(failureThreshold(breaker))
                .as("手动重置只清计数，不动判定基准（刻意语义）")
                .isEqualTo(3);
    }

    @Test
    void clearAllCircuitBreakers_clearsAdaptiveThresholds() throws Exception {
        final CircuitBreakerManager manager = newManager();
        manager.updateFailureThreshold("inst-a", null, 3);
        manager.updateFailureThreshold("inst-b", null, 4);

        manager.clearAllCircuitBreakers();

        assertThat(adaptiveThresholds(manager)).isEmpty();
        assertThat(failureThreshold(manager.getCircuitBreaker("inst-a", null)))
                .as("clearAll 后重建必须用配置默认阈值")
                .isEqualTo(5);
    }
}
