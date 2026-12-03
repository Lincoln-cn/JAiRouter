package org.unreal.modelrouter.monitor.monitoring;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.PreDestroy;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.monitor.monitoring.alert.SlowQueryAlertProperties;
import org.unreal.modelrouter.monitor.monitoring.alert.SlowQueryAlertService;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCacheAndRetry;
import org.unreal.modelrouter.monitor.tracing.encryption.TracingEncryptionService;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;

import java.lang.reflect.Field;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * issue #1381：后台线程池必须有关闭钩子。
 * <p>
 * 每个类断言两点：shutdown() 挂着 {@code @PreDestroy}（容器关闭时会被调用），
 * 且调用后其内部 ScheduledExecutorService 进入 isShutdown()。
 * A/B：把任一类的 shutdown() 方法体改为空操作，对应断言转红。
 */
class BackgroundExecutorShutdownTest {

    @Test
    void metricsCacheAndRetry_shutdownTerminatesExecutor() throws Exception {
        assertPreDestroyAnnotated(MetricsCacheAndRetry.class);
        final MetricsCacheAndRetry target = new MetricsCacheAndRetry(new SimpleMeterRegistry());
        target.shutdown();
        assertExecutorShutdown(target, "retryExecutor");
    }

    @Test
    void metricsMemoryManager_shutdownTerminatesExecutor() throws Exception {
        assertPreDestroyAnnotated(MetricsMemoryManager.class);
        final MetricsMemoryManager target = new MetricsMemoryManager(new MonitoringProperties());
        target.shutdown();
        assertExecutorShutdown(target, "cleanupExecutor");
    }

    @Test
    void slowQueryAlertService_shutdownTerminatesExecutor() throws Exception {
        assertPreDestroyAnnotated(SlowQueryAlertService.class);
        final SlowQueryAlertService target = new SlowQueryAlertService(
                new MonitoringProperties(),
                new SlowQueryAlertProperties(),
                mock(StructuredLogger.class),
                new SimpleMeterRegistry());
        target.shutdown();
        assertExecutorShutdown(target, "scheduledExecutor");
    }

    @Test
    void tracingEncryptionService_shutdownTerminatesExecutor() throws Exception {
        assertPreDestroyAnnotated(TracingEncryptionService.class);
        final TracingEncryptionService target = new TracingEncryptionService(mock(StructuredLogger.class));
        target.shutdown();
        assertExecutorShutdown(target, "cleanupScheduler");
    }

    private void assertPreDestroyAnnotated(final Class<?> type) throws NoSuchMethodException {
        assertThat(type.getDeclaredMethod("shutdown").isAnnotationPresent(PreDestroy.class))
                .as("%s.shutdown() 必须挂 @PreDestroy，否则容器关闭时不会收口线程池", type.getSimpleName())
                .isTrue();
    }

    private void assertExecutorShutdown(final Object target, final String fieldName) throws ReflectiveOperationException {
        final Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        final ScheduledExecutorService executor = (ScheduledExecutorService) field.get(target);
        assertThat(executor.isShutdown())
                .as("%s.%s 调用 shutdown() 后必须 isShutdown()（#1381）",
                        target.getClass().getSimpleName(), fieldName)
                .isTrue();
    }
}
