package org.unreal.modelrouter.router.adapter.metrics;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link UpstreamFormatAnomalyDetector} 的行为测试（issue #1436）。
 *
 * <p>守护四条判据：① 只有单个实例有格式错误时不摘除（无法区分实例故障与全局配置问题）；
 * ② 某实例显著高于次高实例时摘除；③ 各实例次数接近时不摘除（典型全局配置错）；
 * ④ 摘除到期自动恢复。</p>
 */
class UpstreamFormatAnomalyDetectorTest {

    private UpstreamFormatAnomalyDetector detector;

    @BeforeEach
    void setUp() {
        detector = new UpstreamFormatAnomalyDetector();
        detector.setThreshold(20);
        detector.setWindowSeconds(60);
        detector.setIsolationSeconds(300);
        detector.setRatioFactor(2);
        detector.setMinExcess(3);
        detector.setEnabled(true);
    }

    @Test
    @DisplayName("单个实例持续格式错误时不摘除（无法区分实例故障与全局配置问题）")
    void singleInstanceIsNotSuspended() {
        for (int i = 0; i < 40; i++) {
            detector.recordFormatError("openai", "inst-a");
        }

        assertFalse(detector.isSuspended("inst-a"),
                "窗口内只有它一个实例有格式错误时摘除它等于摘掉全部能力，应只告警");
    }

    @Test
    @DisplayName("某实例显著高于次高实例时摘除")
    void dominantInstanceIsSuspended() {
        // inst-a 20 次，inst-b 2 次：20 >= 2 * 2 + 3 成立
        for (int i = 0; i < 20; i++) {
            detector.recordFormatError("openai", "inst-a");
        }
        for (int i = 0; i < 2; i++) {
            detector.recordFormatError("openai", "inst-b");
        }

        assertTrue(detector.isSuspended("inst-a"), "显著高于其他实例的格式错误应摘除该实例");
        assertFalse(detector.isSuspended("inst-b"), "次数低的实例不应被摘除");
    }

    @Test
    @DisplayName("各实例格式错误次数接近时不摘除（典型全局配置错）")
    void closeCountsAreNotSuspended() {
        for (int i = 0; i < 20; i++) {
            detector.recordFormatError("openai", "inst-a");
            detector.recordFormatError("openai", "inst-b");
        }

        assertFalse(detector.isSuspended("inst-a"),
                "所有实例都出错时逐个摘除会把配置问题放大成全站 503");
        assertFalse(detector.isSuspended("inst-b"));
    }

    @Test
    @DisplayName("次数未达阈值时不评估")
    void belowThresholdIsIgnored() {
        for (int i = 0; i < 19; i++) {
            detector.recordFormatError("openai", "inst-a");
        }
        detector.recordFormatError("openai", "inst-b");

        assertFalse(detector.isSuspended("inst-a"), "未达阈值 20 不应摘除");
    }

    @Test
    @DisplayName("窗口过期后计数清零")
    void windowExpiryResetsCounts() throws InterruptedException {
        detector.setWindowSeconds(1);
        detector.setThreshold(3);
        for (int i = 0; i < 3; i++) {
            detector.recordFormatError("openai", "inst-a");
        }
        detector.recordFormatError("openai", "inst-b");

        Thread.sleep(1_100L);

        // 窗口已过，inst-a 的旧计数不应再参与比较：再记 1 次也不应摘除
        detector.recordFormatError("openai", "inst-a");
        assertFalse(detector.isSuspended("inst-a"), "窗口过期后旧计数应清零");
    }

    @Test
    @DisplayName("摘除到期后自动恢复")
    void isolationExpires() throws InterruptedException {
        detector.setIsolationSeconds(1);
        evaluateDominantInstance();

        assertTrue(detector.isSuspended("inst-a"));
        Thread.sleep(1_100L);
        assertFalse(detector.isSuspended("inst-a"), "摘除到期后实例应重新可用");
    }

    @Test
    @DisplayName("开关关闭时不记录也不摘除")
    void disabledDetectorDoesNothing() {
        detector.setEnabled(false);
        evaluateDominantInstance();

        assertFalse(detector.isSuspended("inst-a"));
    }

    @Test
    @DisplayName("不同适配器之间的计数互不影响")
    void adaptersAreIsolated() {
        for (int i = 0; i < 20; i++) {
            detector.recordFormatError("openai", "inst-a");
        }
        detector.recordFormatError("openai", "inst-b");
        // 另一个适配器里没有任何格式错误，不应把 inst-a 的计数带进来
        detector.recordFormatError("anthropic", "inst-c");

        assertTrue(detector.isSuspended("inst-a"));
        assertFalse(detector.isSuspended("inst-c"));
    }

    private void evaluateDominantInstance() {
        for (int i = 0; i < 20; i++) {
            detector.recordFormatError("openai", "inst-a");
        }
        for (int i = 0; i < 2; i++) {
            detector.recordFormatError("openai", "inst-b");
        }
    }
}
