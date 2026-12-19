package org.unreal.modelrouter.monitor.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.monitor.monitoring.metrics.SseConnectionMetrics;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceConfigEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import reactor.core.Disposable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1996：手动 SSE 推送的快照开销与线程语义。
 *
 * <p>无订阅者时不应为一次无人接收的推送做全量快照查询；有订阅者时快照生成不应
 * 阻塞在健康检查（通知调用方）线程上。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HealthStatusSseManualPushTest {

    @Mock
    private ServiceStateManager serviceStateManager;

    @Mock
    private ServiceInstanceRepository serviceInstanceRepository;

    @Mock
    private ServiceConfigRepository serviceConfigRepository;

    @Mock
    private SseConnectionMetrics sseConnectionMetrics;

    private HealthStatusSseController controller;

    @BeforeEach
    void setUp() {
        controller = new HealthStatusSseController();
        ReflectionTestUtils.setField(controller, "serviceStateManager", serviceStateManager);
        ReflectionTestUtils.setField(controller, "serviceInstanceRepository", serviceInstanceRepository);
        ReflectionTestUtils.setField(controller, "serviceConfigRepository", serviceConfigRepository);
        ReflectionTestUtils.setField(controller, "sseConnectionMetrics", sseConnectionMetrics);
        when(sseConnectionMetrics.track(any(), anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        // 周期事件推迟到测试窗口之外，确保断言只看到手动事件
        ReflectionTestUtils.setField(controller, "streamIntervalMs", 60_000L);
        when(serviceStateManager.getAllInstanceHealthStatus()).thenReturn(Map.of());
    }

    @Test
    @DisplayName("1996-003: 无订阅者时手动通知不查库、不生成快照")
    void notifyWithoutSubscriberSkipsSnapshot() throws Exception {
        controller.streamHealthStatus();

        controller.notifyHealthStatusChange();

        sleep(200L);
        assertEquals(0L, controller.snapshotComputations());
        verify(serviceInstanceRepository, never()).findAll();
    }

    @Test
    @DisplayName("1996-004: 有订阅者时手动推送带上最新数据库健康状态")
    void manualPushCarriesFreshDatabaseState() throws Exception {
        final ServiceInstanceEntity instance = mock(ServiceInstanceEntity.class);
        when(instance.getServiceConfigId()).thenReturn(10L);
        when(instance.getInstanceId()).thenReturn("inst-1");
        when(instance.getInstanceName()).thenReturn("inst-1");
        when(instance.getHealthStatus()).thenReturn("HEALTHY");
        when(serviceInstanceRepository.findAll()).thenReturn(List.of(instance));

        final ServiceConfigEntity config = mock(ServiceConfigEntity.class);
        when(config.getId()).thenReturn(10L);
        when(config.getServiceType()).thenReturn("chat");
        when(serviceConfigRepository.findAllById(any())).thenReturn(List.of(config));

        final List<ServerSentEvent<String>> received = new CopyOnWriteArrayList<>();
        final Disposable subscription = controller.streamHealthStatus().subscribe(received::add);
        try {
            controller.notifyHealthStatusChange();

            awaitTrue(() -> !received.isEmpty(), 3_000L);
            assertEquals("health-update", received.get(0).event());
            assertNotNull(received.get(0).data());
            assertTrue(received.get(0).data().contains("\"chat:inst-1\":true"), received.get(0).data());
        } finally {
            subscription.dispose();
        }

        awaitTrue(() -> activeSubscribers() == 0, 3_000L);
        final long computations = controller.snapshotComputations();
        controller.notifyHealthStatusChange();
        sleep(200L);
        assertEquals(computations, controller.snapshotComputations(), "取消订阅后不应再生成快照");
        verify(serviceInstanceRepository, times(1)).findAll();
    }

    @Test
    @DisplayName("1996-005: 手动快照在 boundedElastic 线程生成，不占用通知调用线程")
    void manualSnapshotRunsOffCallerThread() throws Exception {
        final AtomicReference<String> snapshotThread = new AtomicReference<>();
        when(serviceInstanceRepository.findAll()).thenAnswer(invocation -> {
            snapshotThread.set(Thread.currentThread().getName());
            return List.of();
        });

        final List<ServerSentEvent<String>> received = new CopyOnWriteArrayList<>();
        final Disposable subscription = controller.streamHealthStatus().subscribe(received::add);
        try {
            final String callerThread = Thread.currentThread().getName();
            final long before = controller.snapshotComputations();
            controller.notifyHealthStatusChange();

            awaitTrue(() -> !received.isEmpty(), 3_000L);
            assertNotNull(snapshotThread.get());
            assertNotEquals(callerThread, snapshotThread.get(), "快照不应在通知调用线程上同步生成");
            assertEquals(before + 1, controller.snapshotComputations());
        } finally {
            subscription.dispose();
        }
    }

    private int activeSubscribers() {
        final AtomicInteger counter = (AtomicInteger) ReflectionTestUtils.getField(controller, "activeSubscribers");
        return counter == null ? -1 : counter.get();
    }

    private static void awaitTrue(final BooleanSupplier condition, final long timeoutMs) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertTrue(condition.getAsBoolean(), "条件在 " + timeoutMs + "ms 内未满足");
    }

    private static void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
