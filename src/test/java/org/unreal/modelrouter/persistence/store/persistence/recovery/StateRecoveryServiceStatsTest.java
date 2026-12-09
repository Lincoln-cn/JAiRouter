package org.unreal.modelrouter.persistence.store.persistence.recovery;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.persistence.store.persistence.adapter.CircuitBreakerStatePersistenceAdapter;
import org.unreal.modelrouter.persistence.store.persistence.adapter.LoadBalancerStatePersistenceAdapter;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 启动恢复统计的诚实性（#1662 第 5 条）.
 *
 * <p>此前 {@code doOnTerminate} 无条件把 {@code success} 置 true，失败也报成功，
 * 运维从统计里看不出恢复失败。现在按失败计数与信号类型判定。</p>
 */
class StateRecoveryServiceStatsTest {

    private final StateRecoveryService service = new StateRecoveryService();
    private final CircuitBreakerStatePersistenceAdapter cbAdapter =
            mock(CircuitBreakerStatePersistenceAdapter.class);
    private final LoadBalancerStatePersistenceAdapter lbAdapter =
            mock(LoadBalancerStatePersistenceAdapter.class);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "circuitBreakerManager", mock(CircuitBreakerManager.class));
        ReflectionTestUtils.setField(service, "loadBalancerManager", mock(LoadBalancerManager.class));
        ReflectionTestUtils.setField(service, "properties", mock(ModelRouterProperties.class));
        ReflectionTestUtils.setField(service, "cbPersistenceAdapter", cbAdapter);
        ReflectionTestUtils.setField(service, "lbPersistenceAdapter", lbAdapter);
    }

    @Test
    @DisplayName("没有可恢复状态：成功")
    void emptyRecoverySucceeds() {
        when(cbAdapter.getAllCircuitBreakerInstanceIds()).thenReturn(Mono.just(List.of()));
        when(lbAdapter.getAllLoadBalancerStates()).thenReturn(Mono.just(Map.of()));

        StateRecoveryService.RecoveryStatistics stats = service.performAutomaticRecovery().block();

        assertThat(stats).isNotNull();
        assertThat(stats.success).isTrue();
        assertThat(stats.cbStatesFailed + stats.lbStatesFailed).isZero();
        assertThat(stats.durationMs).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("有条目但恢复失败：success=false 且失败计数可见")
    void failedRecoveryIsReported() {
        // 有实例 id，但配置里没有 URL 映射 ⇒ 每个都计入 failed
        when(cbAdapter.getAllCircuitBreakerInstanceIds()).thenReturn(Mono.just(List.of("cb-1", "cb-2")));
        when(lbAdapter.getAllLoadBalancerStates()).thenReturn(Mono.just(Map.of()));

        StateRecoveryService.RecoveryStatistics stats = service.performAutomaticRecovery().block();

        assertThat(stats).isNotNull();
        assertThat(stats.success).isFalse();
        assertThat(stats.cbStatesFailed).isEqualTo(2);
    }
}
