package org.unreal.modelrouter.persistence.store.persistence.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.persistence.store.persistence.StatePersistenceService;
import org.unreal.modelrouter.router.loadbalancer.impl.LeastConnectionsLoadBalancer;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #1674：负载均衡器状态恢复的语义守卫。
 *
 * <p>持久化快照里的连接计数是「停机那一刻」的旧值。重启后真实在途连接已归零，
 * 若把旧值套回去，最少连接选择器会长期偏向当时负载低的实例 ⇒ 制造新的错误。
 * 本类守护的契约 = <b>恢复动作成功，但陈旧计数被丢弃</b>。
 */
class LoadBalancerStateRestoreSemanticsTest {

    @Test
    @DisplayName("恢复时丢弃持久化的连接计数，计数器从 0 重建")
    void restoreDiscardsStaleConnectionCounts() {
        final StatePersistenceService persistenceService = mock(StatePersistenceService.class);
        when(persistenceService.load(any(), anyString())).thenReturn(Mono.just(Map.of(
                "strategy", "leastconnections",
                "timestamp", 1700000000000L,
                "connectionCounts", Map.of("inst-a", 42L, "inst-b", 7L))));

        final LoadBalancerStatePersistenceAdapter adapter = new LoadBalancerStatePersistenceAdapter();
        ReflectionTestUtils.setField(adapter, "persistenceService", persistenceService);

        final LeastConnectionsLoadBalancer loadBalancer = new LeastConnectionsLoadBalancer();

        final Boolean restored = adapter.restoreLoadBalancerState(
                ModelServiceRegistry.ServiceType.chat, loadBalancer).block();

        assertTrue(Boolean.TRUE.equals(restored), "恢复动作应成功");
        final Map<String, AtomicLong> counts = connectionCountsOf(loadBalancer);
        assertTrue(counts.isEmpty(), "旧连接计数不得被套回，计数器应为空并从 0 重建");
    }

    @Test
    @DisplayName("快照为空时恢复返回 false，不抛异常")
    void restoreReturnsFalseWhenNoSnapshot() {
        final StatePersistenceService persistenceService = mock(StatePersistenceService.class);
        when(persistenceService.load(any(), anyString())).thenReturn(Mono.just(Map.of()));

        final LoadBalancerStatePersistenceAdapter adapter = new LoadBalancerStatePersistenceAdapter();
        ReflectionTestUtils.setField(adapter, "persistenceService", persistenceService);

        final Boolean restored = adapter.restoreLoadBalancerState(
                ModelServiceRegistry.ServiceType.chat, new LeastConnectionsLoadBalancer()).block();

        assertFalse(Boolean.TRUE.equals(restored));
    }

    @SuppressWarnings("unchecked")
    private Map<String, AtomicLong> connectionCountsOf(final LeastConnectionsLoadBalancer loadBalancer) {
        final Object field = ReflectionTestUtils.getField(loadBalancer, "connectionCounts");
        return field instanceof Map<?, ?> map ? (Map<String, AtomicLong>) map : Map.of();
    }
}
