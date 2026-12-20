package org.unreal.modelrouter.monitor.monitoring.circuitbreaker;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.monitoring.AsyncMetricsProcessor;
import org.unreal.modelrouter.monitor.monitoring.MetricsMemoryManager;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MonitoringHealthChecker 的「失败消息口径」测试（#1197）。
 *
 * <p>健康详情最终会进监控健康接口与 actuator 健康端点，因此 error 字段同样属于
 * 「客户端可见」：只允许固定短语，异常原文只进日志。</p>
 */
class MonitoringHealthCheckerTest {

    /** 故意带连接串与口令，用来证明详情里没有把它们带出去。 */
    private static final String LEAKY =
            "java.sql.SQLException: 连接失败 jdbc:postgresql://db.internal:5432/prod?password=s3cret";

    private MeterRegistry meterRegistry;
    private MonitoringHealthChecker checker;

    @BeforeEach
    void setUp() {
        meterRegistry = mock(MeterRegistry.class);
        checker = new MonitoringHealthChecker(
                meterRegistry,
                mock(MetricsDegradationStrategy.class),
                mock(MetricsCacheAndRetry.class),
                mock(AsyncMetricsProcessor.class),
                mock(MetricsMemoryManager.class));
    }

    @Test
    @DisplayName("已退场的 errorHandler 不再出现在健康详情与摘要中")
    void retiredErrorHandlerIsAbsentFromHealthDetails() {
        Map<String, Object> details = checker.performHealthCheck().getDetails();

        assertFalse(details.containsKey("errorHandler"), "已退场的 errorHandler 不应再出现在健康详情中");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) details.get("summary");
        assertNotNull(summary, "详情里应保留 summary 一节");
        assertEquals(5, summary.get("totalComponents"), "退场后剩余 5 个监控组件参与摘要统计");
    }

    @Test
    @DisplayName("指标注册表不可用：详情里的 error 是固定短语，不含异常原文")
    void meterRegistryFailureDoesNotEchoExceptionDetail() {
        when(meterRegistry.getMeters()).thenThrow(new IllegalStateException(LEAKY));

        Map<String, Object> details = checker.performHealthCheck().getDetails();
        Map<?, ?> registryDetails = (Map<?, ?>) details.get("meterRegistry");

        assertNotNull(registryDetails, "详情里应保留 meterRegistry 一节");
        assertEquals("检查指标注册表状态失败", registryDetails.get("error"));
        assertNoLeak(String.valueOf(registryDetails.get("error")));
    }

    private void assertNoLeak(final String text) {
        assertFalse(text.contains("jdbc"), "不得回显连接串: " + text);
        assertFalse(text.contains("s3cret"), "不得回显口令: " + text);
        assertFalse(text.contains("SQLException"), "不得回显异常类名: " + text);
    }
}
