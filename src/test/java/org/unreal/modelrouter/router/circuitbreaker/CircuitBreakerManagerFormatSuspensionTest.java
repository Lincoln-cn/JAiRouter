package org.unreal.modelrouter.router.circuitbreaker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.router.adapter.metrics.UpstreamFormatAnomalyDetector;

/**
 * {@link CircuitBreakerManager#canExecute} 与格式错误软摘除的接线测试（issue #1436）。
 *
 * <p>证明「检测器判定摘除」真的会让选择路径放弃该实例，而不是只写日志。</p>
 */
class CircuitBreakerManagerFormatSuspensionTest {

    @Test
    @DisplayName("被检测器摘除的实例，canExecute 返回 false")
    void suspendedInstanceIsNotExecutable() {
        final UpstreamFormatAnomalyDetector detector = new UpstreamFormatAnomalyDetector();
        detector.setThreshold(2);
        detector.setWindowSeconds(60);
        detector.setIsolationSeconds(300);
        // 小阈值下把判据放松，便于用 2 次 / 1 次构造出「显著高于」的场景
        detector.setRatioFactor(1);
        detector.setMinExcess(0);

        detector.recordFormatError("openai", "inst-a");
        detector.recordFormatError("openai", "inst-a");
        detector.recordFormatError("openai", "inst-b");
        assertTrue(detector.isSuspended("inst-a"), "inst-a 应被判定为摘除");

        final CircuitBreakerManager manager = new CircuitBreakerManager();
        ReflectionTestUtils.setField(manager, "formatAnomalyDetector", detector);

        assertFalse(manager.canExecute("inst-a", "https://a.example.com"),
                "被摘除的实例不能再进入选择池");
        assertTrue(manager.canExecute("inst-b", "https://b.example.com"),
                "未被摘除的实例应照常可用");
    }

    @Test
    @DisplayName("未注入检测器时 canExecute 行为不变")
    void withoutDetectorBehaviorIsUnchanged() {
        final CircuitBreakerManager manager = new CircuitBreakerManager();
        assertTrue(manager.canExecute("inst-x", "https://x.example.com"));
    }
}
