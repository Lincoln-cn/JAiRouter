package org.unreal.modelrouter.router.ratelimit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import org.unreal.modelrouter.router.ratelimit.impl.TokenBucketRateLimiter;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * issue #1379：配置里关掉限流后，旧限流器必须被清空。
 *
 * <p>此前 {@code initializeRateLimiters} 的 disabled 分支只是跳过创建 / 直接 return，
 * 之前创建的限流器仍留在 {@code globalLimiter} 与 {@code serviceLimiters}/{@code instanceLimiters}
 * 里被后续判定与状态查询读到 —— 配置里关掉限流等于没关。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("限流关闭后旧限流器清理（#1379）")
class RateLimitManagerStaleLimiterCleanupTest {

    @Mock
    private ComponentFactory componentFactory;

    @Mock
    private ServiceTypeResolver serviceTypeResolver;

    @Mock
    private ConfigConverterHelper configConverterHelper;

    @DisplayName("全部关闭：全局/服务/实例旧限流器全部清空")
    @Test
    void disabledConfig_clearsAllStaleLimiters() {
        ModelRouterProperties properties = enabledProperties();
        RateLimitManager manager = newManager(properties);

        /* 前置：enabled 时三级限流器都已创建 */
        assertThat(manager.isGlobalLimiterEnabled()).isTrue();
        assertThat(serviceCount(manager)).isEqualTo(1);
        assertThat(instanceCount(manager)).isEqualTo(1);

        /* 关闭全部限流后按同一份 properties 重建 */
        disableAll(properties);
        manager.initializeRateLimiters();

        assertThat(manager.isGlobalLimiterEnabled()).isFalse();
        assertThat(serviceCount(manager)).isZero();
        assertThat(instanceCount(manager)).isZero();
        assertThat(manager.getAllRateLimiterStatus()).doesNotContainKey("global");
    }

    @DisplayName("旧全局限流器清空后不再限流（容量 1 的旧桶不再拦截请求）")
    @Test
    void disabledConfig_globalLimiterNoLongerAcquires() {
        ModelRouterProperties properties = enabledProperties();
        RateLimitManager manager = newManager(properties);

        /* 前置：capacity=1，enabled 时第 2 个请求必被旧桶拒绝 */
        assertThat(manager.tryAcquireGlobal(context())).isTrue();
        assertThat(manager.tryAcquireGlobal(context())).isFalse();

        disableAll(properties);
        manager.initializeRateLimiters();

        assertThat(manager.tryAcquireGlobal(context())).isTrue();
        assertThat(manager.tryAcquireGlobal(context())).isTrue();
    }

    @DisplayName("部分关闭：只清已关闭服务的限流器，仍启用的保留")
    @Test
    void partialDisable_removesOnlyDisabledServiceLimiter() {
        ModelRouterProperties properties = enabledProperties();
        properties.getServices().put("embedding", serviceConfig(true));
        RateLimitManager manager = newManager(properties);
        assertThat(serviceCount(manager)).isEqualTo(2);

        /* 只关 embedding，chat 保持启用 */
        properties.getServices().get("embedding").getRateLimit().setEnabled(false);
        manager.initializeRateLimiters();

        @SuppressWarnings("unchecked")
        Map<ServiceType, String> serviceStatus =
                (Map<ServiceType, String>) manager.getAllRateLimiterStatus().get("service");
        assertThat(serviceStatus).hasSize(1).containsKey(ServiceType.chat);
    }

    @DisplayName("服务配置整体移除：全部旧限流器清空")
    @Test
    void servicesRemoved_clearsAllLimiters() {
        ModelRouterProperties properties = enabledProperties();
        RateLimitManager manager = newManager(properties);
        assertThat(manager.isGlobalLimiterEnabled()).isTrue();

        properties.setServices(null);
        manager.initializeRateLimiters();

        assertThat(manager.isGlobalLimiterEnabled()).isFalse();
        assertThat(serviceCount(manager)).isZero();
        assertThat(instanceCount(manager)).isZero();
    }

    /* ---------------- 基建 ---------------- */

    /** 真实令牌桶 + 真实分桶包装，驱动 RateLimitManager 真实初始化逻辑 */
    private RateLimitManager newManager(final ModelRouterProperties properties) {
        when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ServiceType.chat);
        when(serviceTypeResolver.parseServiceType("embedding")).thenReturn(ServiceType.embedding);
        when(configConverterHelper.convertRateLimitConfig(any(ModelRouterProperties.RateLimitConfig.class)))
                .thenAnswer(invocation -> {
                    ModelRouterProperties.RateLimitConfig source =
                            invocation.getArgument(0, ModelRouterProperties.RateLimitConfig.class);
                    return new RateLimitConfig("token-bucket", source.getCapacity(), source.getRate(),
                            source.getScope());
                });
        when(componentFactory.createScopedRateLimiter(any(RateLimitConfig.class)))
                .thenAnswer(invocation ->
                        new ScopedRateLimiterWrapper(invocation.getArgument(0), TokenBucketRateLimiter::new));
        return new RateLimitManager(componentFactory, serviceTypeResolver, configConverterHelper, properties);
    }

    /** 全局 + chat 服务级 + chat 实例级三级限流均启用 */
    private ModelRouterProperties enabledProperties() {
        ModelRouterProperties properties = new ModelRouterProperties();
        properties.setRateLimit(rateLimitConfig(true));
        ModelRouterProperties.ServiceConfig svc = serviceConfig(true);
        properties.setServices(new java.util.HashMap<>(Map.of("chat", svc)));
        return properties;
    }

    /** 全局 + 服务级 + 实例级全部关闭（但配置块仍存在） */
    private void disableAll(final ModelRouterProperties properties) {
        properties.getRateLimit().setEnabled(false);
        for (ModelRouterProperties.ServiceConfig svc : properties.getServices().values()) {
            if (svc.getRateLimit() != null) {
                svc.getRateLimit().setEnabled(false);
            }
            if (svc.getInstances() != null) {
                for (ModelRouterProperties.ModelInstance inst : svc.getInstances()) {
                    if (inst.getRateLimit() != null) {
                        inst.getRateLimit().setEnabled(false);
                    }
                }
            }
        }
    }

    private ModelRouterProperties.ServiceConfig serviceConfig(final boolean enabled) {
        ModelRouterProperties.ServiceConfig svc = new ModelRouterProperties.ServiceConfig();
        ModelRouterProperties.RateLimitConfig svcRateLimit = rateLimitConfig(enabled);
        svcRateLimit.setClientIpEnable(false);
        svcRateLimit.setKeyDimension("client-ip");
        svc.setRateLimit(svcRateLimit);
        ModelRouterProperties.ModelInstance inst = new ModelRouterProperties.ModelInstance();
        inst.setInstanceId("inst-1");
        inst.setRateLimit(rateLimitConfig(enabled));
        svc.setInstances(List.of(inst));
        return svc;
    }

    private ModelRouterProperties.RateLimitConfig rateLimitConfig(final boolean enabled) {
        ModelRouterProperties.RateLimitConfig cfg = new ModelRouterProperties.RateLimitConfig();
        cfg.setEnabled(enabled);
        cfg.setAlgorithm("token-bucket");
        cfg.setCapacity(1L);
        cfg.setRate(1L);
        cfg.setScope("global");
        return cfg;
    }

    private RateLimitContext context() {
        return new RateLimitContext(ServiceType.chat, "gpt-4", "203.0.113.7", 1, null, null);
    }

    @SuppressWarnings("unchecked")
    private int serviceCount(final RateLimitManager manager) {
        Map<String, Object> stats = (Map<String, Object>) manager.getAllRateLimiterStatus().get("stats");
        return (Integer) stats.get("serviceRateLimiters");
    }

    @SuppressWarnings("unchecked")
    private int instanceCount(final RateLimitManager manager) {
        Map<String, Object> stats = (Map<String, Object>) manager.getAllRateLimiterStatus().get("stats");
        return (Integer) stats.get("instanceRateLimiters");
    }
}
