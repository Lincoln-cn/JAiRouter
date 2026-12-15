package org.unreal.modelrouter.router.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.cluster.ClusterEventBus;
import org.unreal.modelrouter.common.cluster.ClusterEventBus.ClusterEvent;
import org.unreal.modelrouter.router.model.TagsHeaderProperties;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #1808：标签头配置的跨副本事件链此前只有「订阅通道名 / 广播通道名」两条字符串断言，
 * 真正的「另一个副本发布 → 订阅方立即重读并应用」与「订阅出错时退化为轮询」没有任何覆盖。
 *
 * <p>这里用一个共享 {@link Sinks.Many} 模拟 Redis 广播，两个副本各持一个
 * {@link ClusterEventBus} 视图（按 instance 名过滤自事件），走一遍真实事件链。</p>
 */
@DisplayName("标签头配置跨副本事件链（#1808）")
class TagsHeaderConfigSyncEventChainTest {

    private TagsHeaderConfigStore store;
    private TagsHeaderProperties replicaBProperties;
    private TagsHeaderConfigSyncService replicaB;

    private Sinks.Many<ClusterEventBus.ClusterEvent> sink;
    private ClusterEventBus replicaABus;

    @BeforeEach
    void setUp() {
        store = mock(TagsHeaderConfigStore.class);
        replicaBProperties = new TagsHeaderProperties();
        sink = Sinks.many().multicast().onBackpressureBuffer();
        replicaABus = new FakeBus("replica-a", sink);
        replicaB = new TagsHeaderConfigSyncService(store, replicaBProperties, new FakeBus("replica-b", sink));
    }

    @Test
    @DisplayName("TAG-SYNC-001: 另一副本广播后订阅方立即重读并应用")
    void clusterEventTriggersImmediatePull() throws Exception {
        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 100L, "admin")));
        replicaB.subscribeClusterEvents();

        replicaABus.publish(TagsHeaderConfigSyncService.CHANNEL, "{}");

        // #1895 起事件回调在 boundedElastic 线程执行，等待重读完成后再断言
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (replicaB.getAppliedUpdatedAt() != 100L && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        assertFalse(replicaBProperties.isEnabled());
        assertEquals("app-", replicaBProperties.getAllowedPrefix());
        assertEquals(100L, replicaB.getAppliedUpdatedAt());
    }

    @Test
    @DisplayName("TAG-SYNC-002: 本副本自己的事件被过滤，不触发重读")
    void ownEventIsIgnored() {
        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 100L, "admin")));
        final ClusterEventBus ownBus = new FakeBus("replica-b", sink);
        final TagsHeaderConfigSyncService own = new TagsHeaderConfigSyncService(store, replicaBProperties, ownBus);
        own.subscribeClusterEvents();

        ownBus.publish(TagsHeaderConfigSyncService.CHANNEL, "{}");

        assertTrue(replicaBProperties.isEnabled());
        assertEquals("x-", replicaBProperties.getAllowedPrefix());
    }

    @Test
    @DisplayName("TAG-SYNC-003: 订阅流报错不退订、不抛出，轮询仍可兜底")
    void subscriptionErrorIsContained() {
        final ClusterEventBus broken = mock(ClusterEventBus.class);
        when(broken.subscribe(TagsHeaderConfigSyncService.CHANNEL))
                .thenReturn(Flux.error(new IllegalStateException("redis down")));
        final TagsHeaderConfigSyncService service =
                new TagsHeaderConfigSyncService(store, replicaBProperties, broken);

        service.subscribeClusterEvents();
        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 100L, "admin")));

        service.poll();

        assertFalse(replicaBProperties.isEnabled());
    }

    /** 共享 sink、按副本名过滤自事件的最小 ClusterEventBus 实现。 */
    private static final class FakeBus implements ClusterEventBus {

        private final String instance;
        private final Sinks.Many<ClusterEvent> sink;

        private FakeBus(final String instance, final Sinks.Many<ClusterEvent> sink) {
            this.instance = instance;
            this.sink = sink;
        }

        @Override
        public void publish(final String channel, final String payload) {
            sink.tryEmitNext(new ClusterEvent(instance, payload));
        }

        @Override
        public Flux<ClusterEvent> subscribe(final String channel) {
            return sink.asFlux().filter(event -> !instance.equals(event.sourceInstance()));
        }

        @Override
        public boolean isClusterWide() {
            return true;
        }
    }
}
