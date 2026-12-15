package org.unreal.modelrouter.router.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.cluster.ClusterEventBus;
import org.unreal.modelrouter.router.model.TagsHeaderProperties;
import reactor.core.publisher.Flux;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link TagsHeaderConfigSyncService} 测试（issue #1776）.
 *
 * <p>覆盖：从存储应用较新快照、相同或更旧快照跳过、写后广播、订阅通道名。</p>
 */
@DisplayName("TagsHeaderConfigSyncService 测试")
class TagsHeaderConfigSyncServiceTest {

    private TagsHeaderConfigStore store;
    private TagsHeaderProperties properties;
    private ClusterEventBus clusterEventBus;
    private TagsHeaderConfigSyncService service;

    @BeforeEach
    void setUp() {
        store = mock(TagsHeaderConfigStore.class);
        properties = new TagsHeaderProperties();
        clusterEventBus = mock(ClusterEventBus.class);
        when(clusterEventBus.subscribe(anyString())).thenReturn(Flux.empty());
        service = new TagsHeaderConfigSyncService(store, properties, clusterEventBus);
    }

    @Test
    @DisplayName("存储里有更新时覆盖内存并记录水位")
    void pullAppliesNewerSnapshot() {
        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 100L, "admin")));

        service.pullFromStore();

        assertFalse(properties.isEnabled());
        assertEquals("app-", properties.getAllowedPrefix());
        assertEquals(100L, service.getAppliedUpdatedAt());
    }

    @Test
    @DisplayName("内容变了就必须应用，即使写入方时钟落后（#1806）")
    void pullAppliesChangedContentWithOlderWallClock() {
        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 1_000L, "admin")));
        service.pullFromStore();

        // 另一副本时钟慢了：写入时间戳比本副本水位小，但配置确实变了
        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(true, "x-", 900L, "ops")));
        service.pullFromStore();

        assertTrue(properties.isEnabled());
        assertEquals("x-", properties.getAllowedPrefix());
        assertEquals(900L, service.getAppliedUpdatedAt());
    }

    @Test
    @DisplayName("内容相同且时间戳未前进时跳过")
    void pullSkipsIdenticalContentWithOlderOrSameTimestamp() {
        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 1_000L, "admin")));
        service.pullFromStore();

        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 900L, "admin")));
        service.pullFromStore();
        assertEquals(1_000L, service.getAppliedUpdatedAt());

        when(store.load()).thenReturn(Optional.of(
                new TagsHeaderConfigStore.Snapshot(false, "app-", 1_000L, "admin")));
        service.pullFromStore();
        assertEquals(1_000L, service.getAppliedUpdatedAt());
    }

    @Test
    @DisplayName("存储无记录时不动内存，水位保持 -1")
    void pullWithoutRecordLeavesDefaults() {
        when(store.load()).thenReturn(Optional.empty());

        service.pullFromStore();

        assertTrue(properties.isEnabled());
        assertEquals("x-", properties.getAllowedPrefix());
        assertEquals(-1L, service.getAppliedUpdatedAt());
    }

    @Test
    @DisplayName("写后广播固定通道，payload 为空 JSON")
    void publishChangedUsesChannel() {
        service.publishChanged();

        verify(clusterEventBus).publish(TagsHeaderConfigSyncService.CHANNEL, "{}");
    }

    @Test
    @DisplayName("订阅固定通道；总线未启用时是空流也不报错")
    void subscribeUsesChannel() {
        service.subscribeClusterEvents();

        verify(clusterEventBus).subscribe(TagsHeaderConfigSyncService.CHANNEL);
        verify(store, never()).load();
    }

    @Test
    @DisplayName("#1895: 集群事件回调在 boundedElastic 线程执行")
    void subscribeCallbackRunsOnBoundedElastic() throws Exception {
        when(clusterEventBus.subscribe(anyString()))
                .thenReturn(Flux.just(new ClusterEventBus.ClusterEvent("other", "{}")));
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> threadName = new AtomicReference<>();
        when(store.load()).thenAnswer(invocation -> {
            threadName.set(Thread.currentThread().getName());
            latch.countDown();
            return Optional.empty();
        });

        service.subscribeClusterEvents();

        assertTrue(latch.await(2, TimeUnit.SECONDS), "事件回调未执行");
        assertTrue(threadName.get().startsWith("boundedElastic"),
                "回调应运行在 boundedElastic 线程，实际：" + threadName.get());
        service.unsubscribeClusterEvents();
    }

    @Test
    @DisplayName("#1824: 轮询间隔被钳到 1 秒下限")
    void pollIntervalHasLowerBound() {
        assertEquals(1_000L, TagsHeaderConfigSyncService.effectivePollIntervalMs(0));
        assertEquals(1_000L, TagsHeaderConfigSyncService.effectivePollIntervalMs(10));
        assertEquals(1_000L, TagsHeaderConfigSyncService.effectivePollIntervalMs(-5));
        assertEquals(15_000L, TagsHeaderConfigSyncService.effectivePollIntervalMs(15_000));
    }
}
