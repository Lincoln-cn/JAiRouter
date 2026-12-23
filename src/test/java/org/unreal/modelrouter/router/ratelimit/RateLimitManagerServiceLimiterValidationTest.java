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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #2022：服务级限流写路径的管理器防御校验。
 *
 * <p>即使绕过控制器直接调用 {@link RateLimitManager#setRateLimiter}，非法配置也不得
 * 覆盖或清空已有运行时限流器；非法字段判定与控制器共用 {@link RateLimitValidation}。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("服务级限流器拒绝非法配置并保持旧限流器（#2022）")
class RateLimitManagerServiceLimiterValidationTest {

    @Mock
    private ComponentFactory componentFactory;

    @Mock
    private ServiceTypeResolver serviceTypeResolver;

    @Mock
    private ConfigConverterHelper configConverterHelper;

    @Test
    @DisplayName("已装配的合法限流器不会被缺 algorithm/scope 或 warm-up 预热期非法的配置覆盖")
    void invalidServiceConfigsDoNotReplaceExistingLimiter() {
        when(componentFactory.createScopedRateLimiter(any(RateLimitConfig.class)))
                .thenAnswer(invocation -> new ScopedRateLimiterWrapper(
                        invocation.getArgument(0), TokenBucketRateLimiter::new));
        RateLimitManager manager = new RateLimitManager(componentFactory, serviceTypeResolver,
                configConverterHelper, new ModelRouterProperties());

        RateLimitConfig valid = new RateLimitConfig("token-bucket", 1, 1, "service");
        manager.setRateLimiter(ServiceType.chat, valid);
        verify(componentFactory, times(1)).createScopedRateLimiter(any(RateLimitConfig.class));

        RateLimitConfig warmUpWithoutPeriod = new RateLimitConfig("warm-up", 50, 50, "service");
        warmUpWithoutPeriod.setWarmUpPeriod(0);
        List<RateLimitConfig> invalidConfigs = List.of(
                new RateLimitConfig(null, 50, 50, "service"),
                new RateLimitConfig("fixed-window", 50, 50, "service"),
                new RateLimitConfig("token-bucket", 50, 50, "cluster"),
                new RateLimitConfig("token-bucket", 50, 50, "SERVICE"),
                warmUpWithoutPeriod);

        invalidConfigs.forEach(cfg -> manager.setRateLimiter(ServiceType.chat, cfg));

        verify(componentFactory, times(1)).createScopedRateLimiter(any(RateLimitConfig.class));
    }
}
