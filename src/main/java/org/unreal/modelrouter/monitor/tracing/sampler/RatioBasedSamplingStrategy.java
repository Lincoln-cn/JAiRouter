package org.unreal.modelrouter.monitor.tracing.sampler;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;

import java.util.Collections;
import java.util.Map;

/**
 * 基于比例的采样策略
 * 
 * 根据配置的比例决定是否采样，支持0.0-1.0之间的采样率
 * 
 * @author JAiRouter Team
 * @since 1.0.0
 */
public class RatioBasedSamplingStrategy implements SamplingStrategy {
    
    private final double ratio;
    private final String description;
    private final Sampler delegate;
    
    /**
     * 构造基于比例的采样策略
     * 
     * @param ratio 采样率 (0.0-1.0)
     */
    public RatioBasedSamplingStrategy(final double ratio) {
        if (ratio < 0.0 || ratio > 1.0) {
            throw new IllegalArgumentException("采样率必须在0.0-1.0之间");
        }
        this.ratio = ratio;
        this.description = "RatioBasedSampling{" + ratio + "}";
        // 复用 OTel 官方 traceIdRatioBased：只对 traceId 的低 64 位做确定性映射（issue #1966）。
        // 此前这里用 Math.abs(traceId.hashCode()) * ThreadLocalRandom.nextLong()，约一半结果为负数
        // 而被直接采样，实际采样率趋近 (1 + ratio) / 2，且同一 traceId 每次结果不同。
        this.delegate = Sampler.traceIdRatioBased(ratio);
    }
    
    @Override
    public SamplingResult shouldSample(
            final Context parentContext,
            final String traceId,
            final String spanName,
            final SpanKind spanKind,
            final Map<String, Object> attributes,
            final Map<String, String> parentLinks) {
        
        // 如果采样率为1.0，则总是采样
        if (ratio >= 1.0) {
            return SamplingResult.create(SamplingResult.Decision.RECORD_AND_SAMPLE);
        }
        
        // 如果采样率为0.0，则从不采样
        if (ratio <= 0.0) {
            return SamplingResult.create(SamplingResult.Decision.DROP);
        }
        
        final boolean sampled;
        if (isOtelHexTraceId(traceId)) {
            final io.opentelemetry.sdk.trace.samplers.SamplingResult result = delegate.shouldSample(
                    parentContext, traceId, spanName, spanKind, Attributes.empty(), Collections.emptyList());
            sampled = result.getDecision() == SamplingDecision.RECORD_AND_SAMPLE;
        } else {
            // OTel 只接受 32 位小写十六进制 traceId；对测试/自定义调用方传入的非标准字符串
            // 用稳定的 FNV-1a 64 位哈希映射到 [0,1)，保持原有「任意字符串都不抛异常」的宽容度。
            sampled = stableHashFraction(traceId) < ratio;
        }
        if (sampled) {
            return SamplingResult.create(SamplingResult.Decision.RECORD_AND_SAMPLE);
        } else {
            return SamplingResult.create(SamplingResult.Decision.DROP);
        }
    }

    private static boolean isOtelHexTraceId(final String traceId) {
        if (traceId == null || traceId.length() != 32) {
            return false;
        }
        for (int i = 0; i < traceId.length(); i++) {
            final char c = traceId.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static double stableHashFraction(final String value) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 0x100000001b3L;
        }
        return (hash >>> 11) * 0x1.0p-53;
    }

    @Override
    public String getDescription() {
        return description;
    }
    
    public double getRatio() {
        return ratio;
    }
}
