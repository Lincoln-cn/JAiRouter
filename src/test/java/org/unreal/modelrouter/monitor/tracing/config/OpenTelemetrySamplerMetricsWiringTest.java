package org.unreal.modelrouter.monitor.tracing.config;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.sampler.MetricsRecordingSampler;
import org.unreal.modelrouter.monitor.tracing.sampler.SamplingStrategyManager;

@DisplayName("#2139 OpenTelemetry 采样器指标接线")
class OpenTelemetrySamplerMetricsWiringTest {

    @Test
    void wrapsParentBasedSamplerWithMetricsRecordingSampler() {
        TracingConfiguration config = new TracingConfiguration();
        config.getSampling().setRatio(0.25);
        SamplingStrategyManager manager = new SamplingStrategyManager(config);
        manager.init();
        OpenTelemetryAutoConfiguration configuration =
            new OpenTelemetryAutoConfiguration(config, manager, new MockEnvironment());
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        ReflectionTestUtils.setField(configuration, "metricsCollector", metricsCollector);

        Sampler sampler = configuration.otelSampler();

        assertInstanceOf(MetricsRecordingSampler.class, sampler);
        sampler.shouldSample(Context.root(), "0123456789abcdef0123456789abcdef", "op", SpanKind.SERVER,
            Attributes.empty(), List.of());
        verify(metricsCollector).recordTraceSampling(eq(0.25), anyBoolean());
    }
}
