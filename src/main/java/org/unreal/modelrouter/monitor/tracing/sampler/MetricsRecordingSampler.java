package org.unreal.modelrouter.monitor.tracing.sampler;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import lombok.extern.slf4j.Slf4j;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;

import java.util.List;
import java.util.function.DoubleSupplier;

/**
 * 为采样决策记录指标（issue #2139）。
 *
 * <p>包装真实采样器，每次 {@code shouldSample} 之后记录「是否采样」与当前配置的全局采样率。
 * 指标记录失败不影响采样决策本身。</p>
 */
@Slf4j
public final class MetricsRecordingSampler implements Sampler {

    private final Sampler delegate;
    private final DoubleSupplier samplingRateSupplier;
    private final MetricsCollector metricsCollector;

    public MetricsRecordingSampler(final Sampler delegate,
                                   final DoubleSupplier samplingRateSupplier,
                                   final MetricsCollector metricsCollector) {
        this.delegate = delegate;
        this.samplingRateSupplier = samplingRateSupplier;
        this.metricsCollector = metricsCollector;
    }

    @Override
    public SamplingResult shouldSample(
            final Context parentContext,
            final String traceId,
            final String name,
            final SpanKind spanKind,
            final Attributes attributes,
            final List<LinkData> parentLinks) {
        final SamplingResult result = delegate.shouldSample(
                parentContext, traceId, name, spanKind, attributes, parentLinks);
        try {
            final boolean sampled = result != null
                    && result.getDecision() == SamplingDecision.RECORD_AND_SAMPLE;
            metricsCollector.recordTraceSampling(samplingRateSupplier.getAsDouble(), sampled);
        } catch (RuntimeException e) {
            log.debug("记录追踪采样指标失败: name={}", name, e);
        }
        return result;
    }

    @Override
    public String getDescription() {
        return delegate.getDescription();
    }
}
