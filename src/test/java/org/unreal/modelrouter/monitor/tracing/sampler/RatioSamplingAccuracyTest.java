package org.unreal.modelrouter.monitor.tracing.sampler;

import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;

import java.util.Locale;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 比例采样（issue #1966）：规则 / 自适应路径使用的自研 RatioBasedSamplingStrategy
 * 必须真正落在配置的比例附近，且同一 traceId 的判定必须确定、可重复。
 */
@DisplayName("比例采样精度与确定性（issue #1966）")
class RatioSamplingAccuracyTest {

    private static final int SAMPLE_COUNT = 100_000;
    private static final double TOLERANCE = 0.01;
    private static final String[] TRACE_IDS = traceIds(SAMPLE_COUNT);

    private static String[] traceIds(final int count) {
        final Random random = new Random(0x1966L);
        final String[] ids = new String[count];
        for (int i = 0; i < count; i++) {
            ids[i] = String.format(Locale.ROOT, "%016x%016x", random.nextLong(), random.nextLong());
        }
        return ids;
    }

    private static boolean isSampled(
            final SamplingStrategy strategy, final String traceId, final String spanName,
            final Map<String, Object> attributes) {
        return strategy.shouldSample(Context.root(), traceId, spanName, SpanKind.INTERNAL,
                attributes, Map.of()).getDecision() == SamplingResult.Decision.RECORD_AND_SAMPLE;
    }

    private static double sampleRate(final SamplingStrategy strategy, final String[] traceIds,
            final String spanName, final Map<String, Object> attributes) {
        int sampled = 0;
        for (String traceId : traceIds) {
            if (isSampled(strategy, traceId, spanName, attributes)) {
                sampled++;
            }
        }
        return sampled / (double) traceIds.length;
    }

    @Test
    @DisplayName("直接调用 RatioBasedSamplingStrategy 时各档比例应贴近配置值")
    void ratioBasedStrategyMatchesConfiguredRatio() {
        for (double ratio : new double[] {0.01, 0.10, 0.50, 0.90}) {
            final double actual = sampleRate(
                    new RatioBasedSamplingStrategy(ratio), TRACE_IDS, "span", Map.of());
            assertEquals(ratio, actual, TOLERANCE,
                    "ratio=" + ratio + " 的实际采样率应贴近配置值，实际=" + actual);
        }
    }

    @Test
    @DisplayName("同一 traceId 重复判定及跨实例判定必须一致")
    void sameTraceIdDecisionIsStable() {
        final RatioBasedSamplingStrategy first = new RatioBasedSamplingStrategy(0.01);
        final RatioBasedSamplingStrategy second = new RatioBasedSamplingStrategy(0.01);

        int sampled = 0;
        for (int i = 0; i < 64; i++) {
            final String traceId = TRACE_IDS[i];
            final boolean expected = isSampled(first, traceId, "span", Map.of());
            for (int repeat = 0; repeat < 5; repeat++) {
                assertEquals(expected, isSampled(first, traceId, "span", Map.of()),
                        "同一实例上同一 traceId 的决策不应变化：" + traceId);
                assertEquals(expected, isSampled(second, traceId, "span", Map.of()),
                        "不同实例上同一 traceId 的决策应一致：" + traceId);
            }
            if (expected) {
                sampled++;
            }
        }
        assertTrue(sampled > 0 && sampled < 64, "ratio=0.01 的固定样本不应全采或全弃，实际采样=" + sampled);
    }

    @Test
    @DisplayName("RuleBased 的默认比例应生效")
    void ruleStrategyDefaultRatioIsAccurate() {
        final TracingConfiguration.SamplingConfig config = new TracingConfiguration.SamplingConfig();
        config.setRatio(0.01);
        final RuleBasedSamplingStrategy strategy = new RuleBasedSamplingStrategy(config);

        final double actual = sampleRate(strategy, TRACE_IDS, "span", Map.of());
        assertEquals(0.01, actual, TOLERANCE, "规则未命中时应按默认 ratio=0.01 采样，实际=" + actual);
    }

    @Test
    @DisplayName("非 32 位十六进制的自定义 traceId 仍可稳定判定且不抛异常")
    void nonStandardTraceIdsRemainDeterministic() {
        final RatioBasedSamplingStrategy strategy = new RatioBasedSamplingStrategy(0.5);
        for (String traceId : new String[] {
            "test-trace-id-1", "test-trace-id-2", "", "xyz", "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF"}) {
            final boolean first = isSampled(strategy, traceId, "span", Map.of());
            for (int repeat = 0; repeat < 5; repeat++) {
                assertEquals(first, isSampled(strategy, traceId, "span", Map.of()),
                        "非标准 traceId 的判定也应确定：" + traceId);
            }
        }
    }

    @Test
    @DisplayName("RuleBased 的 service.type 专属比例应生效")
    void ruleStrategyServiceRatioIsAccurate() {
        final TracingConfiguration.SamplingConfig config = new TracingConfiguration.SamplingConfig();
        config.setRatio(1.0);
        config.getServiceRatios().put("chat", 0.01);
        final RuleBasedSamplingStrategy strategy = new RuleBasedSamplingStrategy(config);

        final double actual = sampleRate(strategy, TRACE_IDS, "span", Map.of("service.type", "chat"));
        assertEquals(0.01, actual, TOLERANCE, "service.type=chat 应按 0.01 采样而非默认 1.0，实际=" + actual);
    }

    @Test
    @DisplayName("RuleBased 的规则命中比例应生效")
    void ruleStrategyMatchedRuleRatioIsAccurate() {
        final TracingConfiguration.SamplingConfig config = new TracingConfiguration.SamplingConfig();
        config.setRatio(0.0);
        final TracingConfiguration.SamplingConfig.SamplingRule rule =
                new TracingConfiguration.SamplingConfig.SamplingRule();
        rule.setCondition("http.status_code >= 400");
        rule.setRatio(0.01);
        config.getRules().add(rule);
        final RuleBasedSamplingStrategy strategy = new RuleBasedSamplingStrategy(config);

        final double actual = sampleRate(strategy, TRACE_IDS, "span", Map.of("http.status_code", 500));
        assertEquals(0.01, actual, TOLERANCE, "命中规则应按规则 ratio=0.01 采样，实际=" + actual);
    }

    @Test
    @DisplayName("Adaptive 在固定 0.01 比例区间内采样率应准确且确定")
    void adaptiveStrategyUsesAccurateRatio() {
        // 三个比例都固定为 0.01，自适应计算出的 currentRatio 恒为 0.01，
        // 因此可以直接用统计学断言校验它内部的 RatioBasedSamplingStrategy。
        final AdaptiveSamplingStrategy strategy =
                new AdaptiveSamplingStrategy(0.01, 0.01, 0.01, 1_000, 3_600);

        final double actual = sampleRate(strategy, TRACE_IDS, "adaptive-span", Map.of());
        assertEquals(0.01, actual, TOLERANCE, "adaptive 声明的 0.01 比例应实际生效，实际=" + actual);
    }
}
