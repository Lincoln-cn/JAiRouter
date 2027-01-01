package org.unreal.modelrouter.monitor.tracing.sampler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;

@DisplayName("#2139 采样指标采集装饰器")
class MetricsRecordingSamplerTest {

    private static final String TRACE_ID = "0123456789abcdef0123456789abcdef";

    private SamplingResult sample(Sampler delegate, MetricsCollector metricsCollector) {
        MetricsRecordingSampler sampler =
            new MetricsRecordingSampler(delegate, () -> 0.25, metricsCollector);
        return sampler.shouldSample(Context.root(), TRACE_ID, "op", SpanKind.SERVER, Attributes.empty(), List.of());
    }

    @Test
    void recordsRecordAndSampleAsSampledWithConfiguredRate() {
        Sampler delegate = mock(Sampler.class);
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        when(delegate.shouldSample(any(), anyString(), anyString(), any(SpanKind.class), any(Attributes.class),
            anyList())).thenReturn(SamplingResult.recordAndSample());
        when(delegate.getDescription()).thenReturn("delegate-description");

        MetricsRecordingSampler sampler =
            new MetricsRecordingSampler(delegate, () -> 0.25, metricsCollector);
        SamplingResult result =
            sampler.shouldSample(Context.root(), TRACE_ID, "op", SpanKind.SERVER, Attributes.empty(), List.of());

        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, result.getDecision());
        verify(metricsCollector).recordTraceSampling(0.25, true);
        assertEquals("delegate-description", sampler.getDescription());
    }

    @Test
    void recordsDropAsNotSampled() {
        Sampler delegate = mock(Sampler.class);
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        when(delegate.shouldSample(any(), anyString(), anyString(), any(SpanKind.class), any(Attributes.class),
            anyList())).thenReturn(SamplingResult.drop());

        SamplingResult result = sample(delegate, metricsCollector);

        assertEquals(SamplingDecision.DROP, result.getDecision());
        verify(metricsCollector).recordTraceSampling(0.25, false);
    }

    @Test
    void recordsRecordOnlyAsNotSampled() {
        Sampler delegate = mock(Sampler.class);
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        when(delegate.shouldSample(any(), anyString(), anyString(), any(SpanKind.class), any(Attributes.class),
            anyList())).thenReturn(SamplingResult.recordOnly());

        SamplingResult result = sample(delegate, metricsCollector);

        assertEquals(SamplingDecision.RECORD_ONLY, result.getDecision());
        verify(metricsCollector).recordTraceSampling(0.25, false);
    }

    @Test
    void metricsExceptionDoesNotChangeSamplingDecision() {
        Sampler delegate = mock(Sampler.class);
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        when(delegate.shouldSample(any(), anyString(), anyString(), any(SpanKind.class), any(Attributes.class),
            anyList())).thenReturn(SamplingResult.recordAndSample());
        doThrow(new RuntimeException("metrics down"))
            .when(metricsCollector).recordTraceSampling(anyDouble(), anyBoolean());

        SamplingResult result = sample(delegate, metricsCollector);

        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, result.getDecision());
    }
}
