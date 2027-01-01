package org.unreal.modelrouter.monitor.tracing.actuator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.info.Info;
import org.unreal.modelrouter.monitor.tracing.async.AsyncTracingProcessor;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.memory.TracingMemoryManager;
import org.unreal.modelrouter.monitor.tracing.performance.TracingPerformanceMonitor;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@code /actuator/info} 的 tracing 回显契约（issue #224 / #2139）。
 *
 * <p>#2139 起，配置诚实性原则从「保留 + 回显 + 文档标注」收紧为「能接线就接线、不能接线就删」：
 * 只被回显的零消费字段（thread-pool.max-size、components.http.capture-headers/capture-body、
 * 三个组件的 capture-*、access-control.restrict-trace-access/enable-role-based-filtering、
 * encryption.algorithm/key-size/key-management.auto-rotation）已随字段一起删除，不再回显。</p>
 *
 * <p>仍有回显的值要么有真实行为消费方（threadPool.coreSize/queueCapacity、components.*.enabled、
 * security.sanitization.*、encryption.enabled 的 Bean 注册条件），要么有独立运行时消费者，
 * 本测试保证回显字段与配置类保持一致。</p>
 */
@DisplayName("/actuator/info 的 tracing 回显契约（issue #224 / #2139）")
class TracingInfoContributorReportContractTest {

    @Test
    @DisplayName("回显只包含仍存在的配置字段，不再包含已删除的回显字段")
    void reportOnlyFieldsAreEchoed() {
        TracingConfiguration configuration = new TracingConfiguration();
        configuration.setEnabled(false);   // 跳过需要真实依赖的运行时统计段

        TracingInfoContributor contributor = new TracingInfoContributor(
                configuration,
                mock(TracingPerformanceMonitor.class),
                mock(AsyncTracingProcessor.class),
                mock(TracingMemoryManager.class));

        Info.Builder builder = new Info.Builder();
        contributor.contribute(builder);
        Map<String, Object> tracing = details(builder);

        assertFalse(tracing.containsKey("error"),
                "contribute 不应走异常分支，实际错误：" + tracing.get("error"));

        // threadPool.maxSize 已随 issue #2139 删除：boundedElastic 只读 coreSize
        Map<String, Object> threadPool = nested(tracing, "performance", "threadPool");
        assertTrue(threadPool.containsKey("coreSize"));
        assertTrue(threadPool.containsKey("queueCapacity"));
        assertFalse(threadPool.containsKey("maxSize"),
                "performance.threadPool.maxSize 已删除，不应再回显");

        // components.http：只保留真正生效的 enabled 与 excludedPathsCount
        Map<String, Object> http = nested(tracing, "components", "http");
        assertTrue(http.containsKey("enabled"));
        assertTrue(http.containsKey("excludedPathsCount"));
        assertFalse(http.containsKey("captureHeaders"), "components.http.captureHeaders 已删除");
        assertFalse(http.containsKey("captureBody"), "components.http.captureBody 已删除");

        for (String component : new String[] {"loadBalancer", "rateLimiter", "circuitBreaker"}) {
            Map<String, Object> section = nested(tracing, "components", component);
            assertTrue(section.containsKey("enabled"), component + " 的 enabled 为真开关");
            assertFalse(section.containsKey("captureStrategy"));
            assertFalse(section.containsKey("captureStatistics"));
            assertFalse(section.containsKey("captureAlgorithm"));
            assertFalse(section.containsKey("captureState"));
        }

        // security.encryption：只剩 enabled 这个 Bean 注册条件字段
        Map<String, Object> encryption = nested(tracing, "security", "encryption");
        assertTrue(encryption.containsKey("enabled"));
        assertFalse(encryption.containsKey("algorithm"));
        assertFalse(encryption.containsKey("keySize"));
        assertFalse(encryption.containsKey("autoRotation"));

        // security.sanitization：全部字段已接线并回显
        Map<String, Object> sanitization = nested(tracing, "security", "sanitization");
        for (String key : new String[] {"enabled", "inheritGlobalRules", "additionalPatternsCount",
                "sensitiveAttributesCount"}) {
            assertTrue(sanitization.containsKey(key), "security.sanitization." + key + " 应当被回显");
        }

        // security.accessControl：只剩被 TracingSecurityManager 消费的 allowed-roles 计数
        Map<String, Object> accessControl = nested(tracing, "security", "accessControl");
        assertTrue(accessControl.containsKey("allowedRolesCount"));
        assertFalse(accessControl.containsKey("restrictTraceAccess"));
        assertFalse(accessControl.containsKey("enableRoleBasedFiltering"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> details(final Info.Builder builder) {
        return (Map<String, Object>) builder.build().getDetails().get("tracing");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nested(final Map<String, Object> root, final String... path) {
        Map<String, Object> current = root;
        for (String key : path) {
            current = (Map<String, Object>) current.get(key);
        }
        return current;
    }
}
