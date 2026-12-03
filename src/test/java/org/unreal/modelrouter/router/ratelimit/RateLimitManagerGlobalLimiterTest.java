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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * RateLimitManager.tryAcquireGlobal 单元测试（issue #1368）。
 *
 * <p>此前 globalLimiter 只被 tryAcquireWithPriority 引用，而该方法全仓只有测试调用，
 * 生产请求从不经过它 —— 配置/启动日志/监控回显的全局桶实际从未生效。
 * 本测试验证 tryAcquireGlobal 的放行与拒绝语义（与 tryAcquire 一致：null 放行、未启用放行）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("全局限流判定语义测试（#1368）")
class RateLimitManagerGlobalLimiterTest {

    @Mock
    private ComponentFactory componentFactory;

    @Mock
    private ServiceTypeResolver serviceTypeResolver;

    @Mock
    private ConfigConverterHelper configConverterHelper;

    @DisplayName("tryAcquireGlobal：上下文为 null 时放行，语义与 tryAcquire 一致")
    @Test
    void tryAcquireGlobal_nullContext_passes() {
        RateLimitManager manager = realManager(globalConfig(true, 2L, 1L));

        assertThat(manager.tryAcquireGlobal(null)).isTrue();
    }

    @DisplayName("tryAcquireGlobal：全局桶未启用（enabled=false）时放行")
    @Test
    void tryAcquireGlobal_disabled_passes() {
        RateLimitManager manager = realManager(globalConfig(false, 2L, 1L));

        assertThat(manager.tryAcquireGlobal(context())).isTrue();
        assertThat(manager.tryAcquireGlobal(context())).isTrue();
        assertThat(manager.tryAcquireGlobal(context())).isTrue();
    }

    @DisplayName("tryAcquireGlobal：capacity=2, rate=1 时第 3 个请求拒绝")
    @Test
    void tryAcquireGlobal_capacityTwo_thirdRejected() {
        RateLimitManager manager = realManager(globalConfig(true, 2L, 1L));

        assertThat(manager.tryAcquireGlobal(context())).isTrue();
        assertThat(manager.tryAcquireGlobal(context())).isTrue();
        assertThat(manager.tryAcquireGlobal(context())).isFalse();
    }

    /* ---------------- 基建 ---------------- */

    /** 真实令牌桶 + 真实分桶包装，驱动 RateLimitManager 真实初始化逻辑 */
    private RateLimitManager realManager(final ModelRouterProperties.RateLimitConfig globalCfg) {
        when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ServiceType.chat);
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

        ModelRouterProperties properties = new ModelRouterProperties();
        globalCfg.setClientIpEnable(false);
        globalCfg.setKeyDimension("client-ip");
        properties.setRateLimit(globalCfg);
        ModelRouterProperties.ServiceConfig svc = new ModelRouterProperties.ServiceConfig();
        properties.setServices(Map.of("chat", svc));
        return new RateLimitManager(componentFactory, serviceTypeResolver, configConverterHelper, properties);
    }

    private ModelRouterProperties.RateLimitConfig globalConfig(final boolean enabled,
                                                               final long capacity,
                                                               final long rate) {
        ModelRouterProperties.RateLimitConfig cfg = new ModelRouterProperties.RateLimitConfig();
        cfg.setEnabled(enabled);
        cfg.setAlgorithm("token-bucket");
        cfg.setCapacity(capacity);
        cfg.setRate(rate);
        // scope=global 走 default 单桶，所有请求共享同一令牌桶
        cfg.setScope("global");
        return cfg;
    }

    private RateLimitContext context() {
        return new RateLimitContext(ServiceType.chat, "gpt-4", "203.0.113.7", 1, null, null);
    }
}
