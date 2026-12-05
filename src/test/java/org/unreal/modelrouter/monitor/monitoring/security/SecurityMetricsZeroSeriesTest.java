package org.unreal.modelrouter.monitor.monitoring.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #1430：把「带 tag 的零值序列」预注册掉。
 *
 * <p>契约有三条，缺一不可：
 * <ol>
 *   <li>启动后，已知的 tag 组合<b>已经存在</b>于 registry 里，值为 0 —— 面板在无事件时看到 0 而不是 no data；</li>
 *   <li>预注册<b>没有捏造事件</b> —— 无 tag 的基础 meter 仍为 0，且预注册本身不增加任何计数；</li>
 *   <li>预注册<b>不改变登记面的名字清单</b> —— 同名不同 tag 在 Micrometer 里只是不同的 meter，
 *       名字集合仍是 8 项（否则 {@code SecurityMetricsTest#registeredMetersMatchExplicitInventory} 会红）。</li>
 * </ol>
 *
 * <p>第 3 条是本测试与既有清单守卫的分工：那条守卫回答「有没有多出没人写入的指标名」，
 * 本测试回答「已知写入点的分片是不是启动即存在」。
 */
@DisplayName("SecurityMetrics 零值序列预注册（issue #1430）")
class SecurityMetricsZeroSeriesTest {

    private SimpleMeterRegistry registry;
    private SecurityMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new SecurityMetrics(registry);
    }

    @Test
    @DisplayName("脱敏与安全违规的已知 tag 组合启动即存在，且值为 0")
    void knownZeroSeriesExistAtStartup() {
        for (final String contentType : Set.of("application/json", "application/xml", "text/plain")) {
            Counter counter = findCounter("jairouter.security.sanitization.operations",
                    Tags.of("content_type", contentType, "direction", "response"));
            assertNotNull(counter,
                    "缺失零值序列：sanitization.operations{content_type=" + contentType + ", direction=response}");
            assertEquals(0.0, counter.count(), 1e-9,
                    "预注册不得自增：sanitization.operations{content_type=" + contentType + "}");
        }

        Timer timer = findTimer("jairouter.security.sanitization.duration",
                Tags.of("operation", "response"));
        assertNotNull(timer, "缺失零值序列：sanitization.duration{operation=response}");
        assertEquals(0L, timer.count(), "预注册不得自增：sanitization.duration{operation=response}");

        for (final Tags tags : Set.of(
                Tags.of("violation_type", "AUTH_FAILURE_SPIKE", "severity", "HIGH"),
                Tags.of("violation_type", "SUSPICIOUS_IP_ACTIVITY", "severity", "HIGH"),
                Tags.of("violation_type", "SANITIZATION_ANOMALY", "severity", "MEDIUM"),
                Tags.of("violation_type", "JWT_ANOMALY", "severity", "MEDIUM"))) {
            Counter counter = findCounter("jairouter.security.violations", tags);
            assertNotNull(counter, "缺失零值序列：violations" + tags);
            assertEquals(0.0, counter.count(), 1e-9, "预注册不得自增：violations" + tags);
        }
    }

    @Test
    @DisplayName("预注册不捏造事件：基础 meter 仍为 0，真实记账后同一 meter 变为 1")
    void preRegistrationDoesNotFabricateEvents() {
        assertEquals(0.0, findCounter("jairouter.security.violations", Tags.empty()).count(), 1e-9,
                "无 tag 的基础 meter 必须保持 0 —— 预注册只登记带 tag 的分片");
        assertEquals(0.0, findCounter("jairouter.security.sanitization.operations", Tags.empty()).count(), 1e-9);

        metrics.recordSecurityViolation("AUTH_FAILURE_SPIKE", "HIGH");

        assertEquals(1.0, findCounter("jairouter.security.violations",
                        Tags.of("violation_type", "AUTH_FAILURE_SPIKE", "severity", "HIGH")).count(), 1e-9,
                "真实记账必须写进预注册的同一个 meter，而不是另建一个");
    }

    @Test
    @DisplayName("预注册不改变登记面的名字清单（仍 8 项）")
    void meterNameInventoryStaysAtEight() {
        Set<String> names = StreamSupport.stream(registry.getMeters().spliterator(), false)
                .map(Meter::getId)
                .map(Meter.Id::getName)
                .collect(Collectors.toCollection(TreeSet::new));

        assertEquals(8, names.size(), "预注册只增加同名不同 tag 的 meter，名字集合不得变化：" + names);
        assertTrue(names.contains("jairouter.security.sanitization.operations"));
        assertTrue(names.contains("jairouter.security.sanitization.duration"));
        assertTrue(names.contains("jairouter.security.violations"));
    }

    private Counter findCounter(final String name, final Tags tags) {
        Meter meter = registry.find(name).tags(tags).meter();
        return meter instanceof Counter counter ? counter : null;
    }

    private Timer findTimer(final String name, final Tags tags) {
        Meter meter = registry.find(name).tags(tags).meter();
        return meter instanceof Timer timer ? timer : null;
    }
}
