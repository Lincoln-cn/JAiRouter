package org.unreal.modelrouter.config.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.quota.QuotaProperties;
import org.unreal.modelrouter.config.cluster.ClusterConfigSyncProperties;
import org.unreal.modelrouter.config.cluster.HealthSharingProperties;
import org.unreal.modelrouter.config.health.HealthProbeProperties;
import org.unreal.modelrouter.config.health.JwtRedisHealthProperties;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.router.ratelimit.apikey.ApiKeyMinuteRateLimitProperties;
import org.unreal.modelrouter.router.ratelimit.enduser.EndUserRateLimitProperties;

/**
 * #1902：除 {@code TagsHeaderProperties}（#1807/#1829）外，多组「启动期加载、运行时被控制台
 * 热改」的配置载体字段没有 {@code volatile}。HTTP 写线程与请求/采集/探针线程之间没有
 * happens-before 边，JMM 下读取方可能长期看不到新值。
 *
 * <p>可见性无法用普通单测稳定复现，这里用反射守住修饰符，防止后续重构把 volatile 悄悄去掉；
 * 同时守住只在启动期绑定的字段不被误加。参照 {@code TagsHeaderPropertiesVisibilityTest}。</p>
 */
class RuntimeConfigVisibilityGuardTest {

    @Test
    @DisplayName("RCV-001: 运行时热改的配置字段均以 volatile 发布")
    void runtimeMutableFieldsAreVolatile() {
        assertVolatile(ResponseCacheProperties.class,
                "enabled", "ttl", "onlyDeterministic", "skipStreaming", "userIsolation");
        assertVolatile(QuotaProperties.class, "enabled", "failOpen", "windows");
        assertVolatile(CallHistoryProperties.class,
                "requestBodySummaryEnabled", "responseBodySummaryEnabled", "recordLevel");
        assertVolatile(ClusterConfigSyncProperties.class, "enabled", "pollIntervalMs", "eventBusEnabled");
        assertVolatile(HealthSharingProperties.class, "enabled", "mode", "toleranceCount", "graceSeconds");
        assertVolatile(JwtRedisHealthProperties.class, "failHealth");
        assertVolatile(HealthProbeProperties.Readiness.class, "includeDependencies");
        assertVolatile(EndUserRateLimitProperties.class,
                "enabled", "requestsPerMinute", "headerEnabled", "missingIdentity");
        assertVolatile(ApiKeyMinuteRateLimitProperties.class, "enabled");
        assertVolatile(MonitoringProperties.class, "enabled", "prefix", "collectionInterval", "enabledCategories");
        assertVolatile(MonitoringProperties.Sampling.class,
                "requestMetrics", "backendMetrics", "infrastructureMetrics",
                "traceMetrics", "traceProcessingMetrics", "traceAnalysisMetrics");
        assertVolatile(MonitoringProperties.Performance.class, "asyncProcessing", "batchSize", "bufferSize");
    }

    @Test
    @DisplayName("RCV-002: 只在启动期绑定的字段保持普通字段")
    void deploymentOnlyFieldsStayPlain() {
        assertNotVolatile(ResponseCacheProperties.class, "maxSize");
        assertNotVolatile(QuotaProperties.class, "flushIntervalSeconds", "retention", "distributed");
        assertNotVolatile(CallHistoryProperties.class, "batchSize", "retentionDays");
        assertNotVolatile(EndUserRateLimitProperties.class, "localCacheSize", "fingerprintLength");
        assertNotVolatile(ApiKeyMinuteRateLimitProperties.class, "localCacheSize");
        assertNotVolatile(MonitoringProperties.Thresholds.class, "defaultThreshold", "slowQueryThreshold");
    }

    private static void assertVolatile(final Class<?> type, final String... fieldNames) {
        for (final String fieldName : fieldNames) {
            assertThat(Modifier.isVolatile(declaredField(type, fieldName).getModifiers()))
                    .as("%s.%s 必须用 volatile 发布（运行时热改字段，#1902）",
                            type.getSimpleName(), fieldName)
                    .isTrue();
        }
    }

    private static void assertNotVolatile(final Class<?> type, final String... fieldNames) {
        for (final String fieldName : fieldNames) {
            assertThat(Modifier.isVolatile(declaredField(type, fieldName).getModifiers()))
                    .as("%s.%s 只在启动期绑定，不应加 volatile",
                            type.getSimpleName(), fieldName)
                    .isFalse();
        }
    }

    private static Field declaredField(final Class<?> type, final String fieldName) {
        try {
            return type.getDeclaredField(fieldName);
        } catch (final NoSuchFieldException e) {
            throw new AssertionError("字段不存在: " + type.getSimpleName() + "." + fieldName, e);
        }
    }
}
