package org.unreal.modelrouter.monitor.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.health.contributor.Health;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.unreal.modelrouter.monitor.tracing.TracingService;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.config.TracingPerformanceConfig;
import org.unreal.modelrouter.monitor.tracing.performance.TracingPerformanceMonitor;
import org.unreal.modelrouter.monitor.tracing.sampler.SamplingStrategyManager;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * TracingController 单元测试
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TracingControllerTest {

    @Mock
    private TracingService tracingService;

    @Mock
    private TracingConfiguration tracingConfiguration;

    @Mock
    private TracingPerformanceMonitor performanceMonitor;

    @Mock
    private SamplingStrategyManager samplingStrategyManager;

    @InjectMocks
    private TracingController controller;

    private void setupDefaultMocks() {
        lenient().when(tracingConfiguration.isEnabled()).thenReturn(true);
        lenient().when(tracingConfiguration.getServiceName()).thenReturn("test-service");
        lenient().when(tracingConfiguration.getServiceVersion()).thenReturn("1.0.0");
        lenient().when(tracingConfiguration.getServiceNamespace()).thenReturn("default");

        TracingConfiguration.OpenTelemetryConfig otelConfig = mock(TracingConfiguration.OpenTelemetryConfig.class);
        TracingConfiguration.OpenTelemetryConfig.SdkConfig sdkConfig = mock(TracingConfiguration.OpenTelemetryConfig.SdkConfig.class);
        when(otelConfig.isEnabled()).thenReturn(true);
        when(sdkConfig.isDisabled()).thenReturn(false);
        lenient().when(tracingConfiguration.getOpenTelemetry()).thenReturn(otelConfig);
        lenient().when(otelConfig.getSdk()).thenReturn(sdkConfig);

        TracingConfiguration.SamplingConfig samplingConfig = mock(TracingConfiguration.SamplingConfig.class);
        TracingConfiguration.SamplingConfig.AdaptiveConfig adaptiveConfig = mock(TracingConfiguration.SamplingConfig.AdaptiveConfig.class);
        when(samplingConfig.getRatio()).thenReturn(1.0);
        when(adaptiveConfig.isEnabled()).thenReturn(false);
        when(samplingConfig.getAdaptive()).thenReturn(adaptiveConfig);
        when(samplingConfig.getServiceRatios()).thenReturn(new HashMap<>());
        when(samplingConfig.getAlwaysSample()).thenReturn(java.util.List.of());
        when(samplingConfig.getNeverSample()).thenReturn(java.util.List.of());
        lenient().when(tracingConfiguration.getSampling()).thenReturn(samplingConfig);

        TracingConfiguration.ExporterConfig exporterConfig = mock(TracingConfiguration.ExporterConfig.class);
        TracingConfiguration.ExporterConfig.LoggingExporterConfig loggingExporterConfig = mock(TracingConfiguration.ExporterConfig.LoggingExporterConfig.class);
        when(exporterConfig.getType()).thenReturn("otlp");
        when(loggingExporterConfig.isEnabled()).thenReturn(true);
        lenient().when(tracingConfiguration.getExporter()).thenReturn(exporterConfig);
        lenient().when(exporterConfig.getLogging()).thenReturn(loggingExporterConfig);

        TracingPerformanceConfig performanceConfig = mock(TracingPerformanceConfig.class);
        TracingPerformanceConfig.ThreadPoolConfig threadPoolConfig = mock(TracingPerformanceConfig.ThreadPoolConfig.class);
        TracingPerformanceConfig.BufferConfig bufferConfig = mock(TracingPerformanceConfig.BufferConfig.class);
        TracingPerformanceConfig.MemoryConfig memoryConfig = mock(TracingPerformanceConfig.MemoryConfig.class);
        when(performanceConfig.isAsyncProcessing()).thenReturn(true);
        when(threadPoolConfig.getCoreSize()).thenReturn(4);
        when(bufferConfig.getSize()).thenReturn(1000);
        when(memoryConfig.getMemoryLimitMb()).thenReturn(256);
        lenient().when(tracingConfiguration.getPerformance()).thenReturn(performanceConfig);
        lenient().when(performanceConfig.getThreadPool()).thenReturn(threadPoolConfig);
        lenient().when(performanceConfig.getBuffer()).thenReturn(bufferConfig);
        lenient().when(performanceConfig.getMemory()).thenReturn(memoryConfig);
    }

    @Nested
    @DisplayName("获取追踪系统状态测试")
    class GetTracingStatusTests {

        @Test
        @DisplayName("获取成功")
        void getSuccess() {
            setupDefaultMocks();

            StepVerifier.create(controller.getTracingStatus())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert response.getBody() != null;
                        assert Boolean.TRUE.equals(response.getBody().get("enabled"));
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("获取追踪系统健康状态测试")
    class GetTracingHealthTests {

        @Test
        @DisplayName("获取成功")
        void getSuccess() {
            Health health = Health.up().build();
            when(performanceMonitor.health()).thenReturn(health);

            StepVerifier.create(controller.getTracingHealth())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert response.getBody() != null;
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("获取追踪配置测试")
    class GetTracingConfigurationTests {

        @Test
        @DisplayName("获取成功")
        void getSuccess() {
            setupDefaultMocks();

            StepVerifier.create(controller.getTracingConfiguration())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert response.getBody() != null;
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("更新追踪配置测试")
    class UpdateTracingConfigurationTests {

        @Test
        @DisplayName("更新成功")
        void updateSuccess() {
            setupDefaultMocks();
            TracingConfiguration newConfig = mock(TracingConfiguration.class);
            TracingConfiguration.SamplingConfig samplingConfig = mock(TracingConfiguration.SamplingConfig.class);
            when(newConfig.getSampling()).thenReturn(samplingConfig);
            when(newConfig.getLogging()).thenReturn(null);
            when(newConfig.getPerformance()).thenReturn(null);
            when(newConfig.getExporter()).thenReturn(null);
            when(newConfig.getMonitoring()).thenReturn(null);

            StepVerifier.create(controller.updateTracingConfiguration(newConfig))
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert response.getBody() != null;
                        assert "追踪配置更新成功".equals(response.getBody().get("message"));
                    })
                    .verifyComplete();

            verify(samplingStrategyManager).updateSamplingConfiguration(any());
        }

        @Test
        @DisplayName("更新失败：响应体不回显异常原文")
        void updateFailureDoesNotEchoExceptionDetail() {
            setupDefaultMocks();
            TracingConfiguration newConfig = mock(TracingConfiguration.class);
            TracingConfiguration.SamplingConfig samplingConfig = mock(TracingConfiguration.SamplingConfig.class);
            when(newConfig.getSampling()).thenReturn(samplingConfig);
            when(newConfig.getLogging()).thenReturn(null);
            when(newConfig.getPerformance()).thenReturn(null);
            when(newConfig.getExporter()).thenReturn(null);
            when(newConfig.getMonitoring()).thenReturn(null);
            doThrow(new RuntimeException("java.sql.SQLException: 连接失败 jdbc:postgresql://db.internal:5432/prod?password=s3cret"))
                    .when(samplingStrategyManager).updateSamplingConfiguration(any());

            StepVerifier.create(controller.updateTracingConfiguration(newConfig))
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 400;
                        assert response.getBody() != null;
                        String error = String.valueOf(response.getBody().get("error"));
                        assert "配置更新失败".equals(error) : "应返回固定文案，实际: " + error;
                        assert !error.contains("jdbc") && !error.contains("s3cret")
                                : "不得回显异常原文: " + error;
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("刷新采样策略测试")
    class RefreshSamplingStrategyTests {

        @Test
        @DisplayName("刷新成功")
        void refreshSuccess() {
            setupDefaultMocks();

            StepVerifier.create(controller.refreshSamplingStrategy())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert "采样策略已刷新".equals(response.getBody().get("message"));
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("刷新失败：响应体不回显异常原文")
        void refreshFailureDoesNotEchoExceptionDetail() {
            setupDefaultMocks();
            doThrow(new RuntimeException("java.sql.SQLException: 连接失败 jdbc:postgresql://db.internal:5432/prod?password=s3cret"))
                    .when(samplingStrategyManager).updateSamplingConfiguration(any());

            StepVerifier.create(controller.refreshSamplingStrategy())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 500;
                        String error = String.valueOf(response.getBody().get("error"));
                        assert "刷新失败".equals(error) : "应返回固定文案，实际: " + error;
                        assert !error.contains("jdbc") && !error.contains("s3cret")
                                : "不得回显异常原文: " + error;
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("获取追踪统计信息测试")
    class GetTracingStatsTests {

        @Test
        @DisplayName("获取成功")
        void getSuccess() {
            setupDefaultMocks();
            Map<String, Object> stats = new HashMap<>();
            stats.put("totalTraces", 100L);
            when(tracingService.getPerformanceStats()).thenReturn(Mono.just(stats));

            StepVerifier.create(controller.getTracingStats())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert response.getBody() != null;
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("启用/禁用追踪测试")
    class EnableDisableTracingTests {

        @Test
        @DisplayName("启用追踪成功")
        void enableSuccess() {
            StepVerifier.create(controller.enableTracing())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert "enabled".equals(response.getBody().get("status"));
                    })
                    .verifyComplete();

            verify(tracingConfiguration).setEnabled(true);
        }

        @Test
        @DisplayName("禁用追踪成功")
        void disableSuccess() {
            StepVerifier.create(controller.disableTracing())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert "disabled".equals(response.getBody().get("status"));
                    })
                    .verifyComplete();

            verify(tracingConfiguration).setEnabled(false);
        }
    }

    @Nested
    @DisplayName("清理追踪缓存测试")
    class ClearTracingCacheTests {

        @Test
        @DisplayName("清理成功")
        void clearSuccess() {
            when(tracingService.triggerPerformanceOptimization()).thenReturn(Mono.empty());

            StepVerifier.create(controller.clearTracingCache())
                    .assertNext(response -> {
                        assert response.getStatusCode().value() == 200;
                        assert "追踪缓存清理已触发".equals(response.getBody().get("message"));
                    })
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("占位导出端点已下线（#2012）")
    class PlaceholderExportRemovedTests {

        @Test
        @DisplayName("TracingController 不再注册 GET /export，占位导出方法已删除")
        void placeholderExportEndpointRemoved() {
            final boolean hasExportMapping = Arrays.stream(TracingController.class.getDeclaredMethods())
                    .flatMap(method -> {
                        final GetMapping get = method.getAnnotation(GetMapping.class);
                        final PostMapping post = method.getAnnotation(PostMapping.class);
                        final Stream<String> getPaths = get == null ? Stream.empty()
                                : Stream.concat(Arrays.stream(get.value()), Arrays.stream(get.path()));
                        final Stream<String> postPaths = post == null ? Stream.empty()
                                : Stream.concat(Arrays.stream(post.value()), Arrays.stream(post.path()));
                        return Stream.concat(getPaths, postPaths);
                    })
                    .anyMatch("/export"::equals);
            assertFalse(hasExportMapping, "TracingController 不应再注册 /export（占位导出端点已随 #2012 下线）");

            final boolean hasPlaceholderMethod = Arrays.stream(TracingController.class.getDeclaredMethods())
                    .anyMatch(method -> "exportTracingData".equals(method.getName()));
            assertFalse(hasPlaceholderMethod, "占位导出方法 exportTracingData 应已删除");
        }
    }
}
