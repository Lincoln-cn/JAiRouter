package org.unreal.modelrouter.router.adapter.metrics;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.persistence.repository.ModelCallStatsRepository;
import org.unreal.modelrouter.router.adapter.UpstreamResponseFormatException;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder.CallOutcome;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * issue #1435: 上游响应体不可解析（{@link UpstreamResponseFormatException}）的失败语义——
 *
 * <p>① {@link AdapterMetricsRecorder#classifyFailure(Throwable)} 归类为
 * {@link CallOutcome#UPSTREAM_FORMAT_ERROR}（不得落 INSTANCE_FAILURE）；
 * ② 连续 5 次该失败<b>不触发实例熔断</b>（阈值 5 次 / 60 秒，CircuitBreakerManager 默认配置）；
 * ③ 独立计数器 {@code jairouter_upstream_format_errors_total}（tags: adapter、instance）。</p>
 *
 * <p>熔断证据链是真实的：mock 的 {@link ModelServiceRegistry} 把 recordCallFailure / recordCallSuccess
 * 转发给真实的 {@link CircuitBreakerManager}，判定逻辑（走哪个 registry 方法）由被测代码决定。</p>
 */
@ExtendWith(MockitoExtension.class)
class UpstreamFormatOutcomeIsolationTest {

    private static final String INSTANCE_ID = "instA";
    private static final String INSTANCE_URL = "http://host-a:8080";

    @Mock
    private ModelServiceRegistry registry;
    @Mock
    private MetricsCollector metricsCollector;
    @Mock
    private ModelCallStatsRepository statsRepository;

    private CircuitBreakerManager circuitBreakerManager;
    private PrometheusMeterRegistry meterRegistry;
    private AdapterMetricsRecorder recorder;
    private ModelRouterProperties.ModelInstance instance;

    @BeforeEach
    void setUp() {
        circuitBreakerManager = new CircuitBreakerManager();
        meterRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        recorder = new AdapterMetricsRecorder(metricsCollector, statsRepository, registry, meterRegistry);

        instance = new ModelRouterProperties.ModelInstance();
        instance.setName(INSTANCE_ID);
        instance.setBaseUrl(INSTANCE_URL);
        instance.setPath("/v1/chat/completions");

        // mock registry → 真实 CircuitBreakerManager：熔断计数链路全真实
        lenient().doAnswer(inv -> {
            circuitBreakerManager.recordFailure(INSTANCE_ID, INSTANCE_URL);
            return null;
        }).when(registry).recordCallFailure(any(), any(), anyLong(), any(), any());
        lenient().doAnswer(inv -> {
            circuitBreakerManager.recordSuccess(INSTANCE_ID, INSTANCE_URL);
            return null;
        }).when(registry).recordCallComplete(any(), any(), anyLong(), anyBoolean());
    }

    private void recordOutcome(final CallOutcome outcome, final String exceptionClass) {
        recorder.recordCompleteCall("test", INSTANCE_ID, 10L, outcome,
                "UPSTREAM_RESPONSE_INVALID", "test-model", ModelServiceRegistry.ServiceType.chat,
                instance, exceptionClass);
    }

    private void recordUpstreamFormatError() {
        recordOutcome(AdapterMetricsRecorder.classifyFailure(
                new UpstreamResponseFormatException("无法解析下游服务响应")),
                UpstreamResponseFormatException.class.getSimpleName());
    }

    // ================================================================
    // ① 分类：专用 outcome，不落 INSTANCE_FAILURE
    // ================================================================
    @Test
    void classifyFailure_mapsUpstreamResponseFormatExceptionToDedicatedOutcome() {
        assertSame(CallOutcome.UPSTREAM_FORMAT_ERROR,
                AdapterMetricsRecorder.classifyFailure(new UpstreamResponseFormatException("无法解析下游服务响应")),
                "上游响应体不可解析必须归入 UPSTREAM_FORMAT_ERROR，不得落 INSTANCE_FAILURE");
        // 反空转：对照组确认分类器本身有区分度
        assertSame(CallOutcome.INSTANCE_FAILURE,
                AdapterMetricsRecorder.classifyFailure(new RuntimeException("boom")));
    }

    // ================================================================
    // ② 熔断隔离：连续 5 次 UPSTREAM_FORMAT_ERROR 后熔断不开
    // ================================================================
    @Test
    void fiveUpstreamFormatErrors_doNotOpenCircuitBreaker() {
        for (int i = 0; i < 5; i++) {
            recordUpstreamFormatError();
        }
        assertNotEquals(CircuitBreaker.State.OPEN, circuitBreakerManager.getState(INSTANCE_ID, INSTANCE_URL),
                "连续 5 次响应格式错误不得触发实例熔断（#1435）");
        verify(registry, never()).recordCallFailure(any(), any(), anyLong(), any(), any());
    }

    // 敏感性对照：同样 5 次 INSTANCE_FAILURE 必须触发熔断 —— 证明阈值配置与断言有检测力
    @Test
    void fiveInstanceFailures_doOpenCircuitBreaker_sensitivityCheck() {
        for (int i = 0; i < 5; i++) {
            recordOutcome(CallOutcome.INSTANCE_FAILURE, "RuntimeException");
        }
        assertEquals(CircuitBreaker.State.OPEN, circuitBreakerManager.getState(INSTANCE_ID, INSTANCE_URL),
                "对照组：5 次实例故障必须触发熔断，证明本组断言不是永真");
    }

    // A/B 反证用：固定 outcome=INSTANCE_FAILURE 时（classifyFailure 改回去的等价形态）必须开熔断
    @Test
    void upstreamFormatErrorRecordedAsInstanceFailure_wouldOpenCircuitBreaker() {
        for (int i = 0; i < 5; i++) {
            recordOutcome(CallOutcome.INSTANCE_FAILURE, UpstreamResponseFormatException.class.getSimpleName());
        }
        assertEquals(CircuitBreaker.State.OPEN, circuitBreakerManager.getState(INSTANCE_ID, INSTANCE_URL),
                "若 classifyFailure 把格式错误归为 INSTANCE_FAILURE，5 次后熔断必须打开（这就是 #1435 的危害）");
    }

    // ================================================================
    // ③ 指标：jairouter_upstream_format_errors_total 计数
    // ================================================================
    @Test
    void upstreamFormatErrors_totalCounterIsEmittedWithTags() {
        for (int i = 0; i < 3; i++) {
            recordUpstreamFormatError();
        }
        // 反空转对照：CLIENT_ERROR 不得计入该计数器
        recordOutcome(CallOutcome.CLIENT_ERROR, "WebClientResponseException$BadRequest");

        String scrape = meterRegistry.scrape();
        assertTrue(scrape.contains("jairouter_upstream_format_errors_total"), scrape);
        assertTrue(scrape.contains("adapter=\"test\""), scrape);
        assertTrue(scrape.contains("instance=\"instA\""), scrape);

        final long counterLines = scrape.lines()
                .filter(line -> line.startsWith("jairouter_upstream_format_errors_total"))
                .filter(line -> !line.startsWith("#"))
                .count();
        assertEquals(1, counterLines, scrape);
        final String counterLine = scrape.lines()
                .filter(line -> line.startsWith("jairouter_upstream_format_errors_total"))
                .findFirst().orElseThrow();
        assertTrue(counterLine.endsWith("3.0"), "计数应为 3（CLIENT_ERROR 不计入）：" + counterLine);
    }
}
