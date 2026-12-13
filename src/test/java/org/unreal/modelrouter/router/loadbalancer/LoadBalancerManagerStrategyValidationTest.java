package org.unreal.modelrouter.router.loadbalancer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1461：负载均衡策略写坏时不再静默回落到 random。
 */
@DisplayName("#1461 负载均衡策略校验与失败保留旧策略")
class LoadBalancerManagerStrategyValidationTest {

    private ComponentFactory componentFactory;
    private LoadBalancerManager manager;
    private final List<LoadBalancer> createdLoadBalancers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        componentFactory = mock(ComponentFactory.class);
        ServiceTypeResolver serviceTypeResolver = mock(ServiceTypeResolver.class);
        ConfigConverterHelper configConverterHelper = mock(ConfigConverterHelper.class);
        when(configConverterHelper.getEffectiveLoadBalanceConfig(any(), any()))
                .thenReturn(config("round-robin"));
        when(componentFactory.createLoadBalancer(any())).thenAnswer(invocation -> {
            LoadBalancer loadBalancer = mock(LoadBalancer.class);
            createdLoadBalancers.add(loadBalancer);
            return loadBalancer;
        });
        manager = new LoadBalancerManager(
                componentFactory, serviceTypeResolver, configConverterHelper, new ModelRouterProperties());
    }

    @Test
    @DisplayName("只有受支持的策略名通过校验")
    void supportedStrategiesAreWhitelisted() {
        assertThat(LoadBalancerManager.isSupportedStrategy("round-robin")).isTrue();
        assertThat(LoadBalancerManager.isSupportedStrategy("Round-Robin")).isTrue();
        assertThat(LoadBalancerManager.isSupportedStrategy("weighted")).isTrue();
        assertThat(LoadBalancerManager.isSupportedStrategy("cost-aware")).isTrue();
        // #1766：池路由沿用别名 weighted-random，与工厂的 weighted 是同一策略
        assertThat(LoadBalancerManager.isSupportedStrategy("weighted-random")).isTrue();
        assertThat(LoadBalancerManager.isSupportedStrategy("  Weighted-Random  ")).isTrue();
        assertThat(LoadBalancerManager.isSupportedStrategy("foobar")).isFalse();
        assertThat(LoadBalancerManager.isSupportedStrategy("")).isFalse();
        assertThat(LoadBalancerManager.isSupportedStrategy(null)).isFalse();
    }

    @Test
    @DisplayName("池路由别名 weighted-random 归一到 weighted 后建实例（#1766）")
    void poolAliasIsNormalizedToWeighted() {
        final ArgumentCaptor<ModelRouterProperties.LoadBalanceConfig> captor =
                ArgumentCaptor.forClass(ModelRouterProperties.LoadBalanceConfig.class);

        final LoadBalancer loadBalancer = manager.getLoadBalancerByStrategy(" Weighted-Random ");

        assertThat(loadBalancer).isNotNull();
        // 构造时 initializeLoadBalancers 已按各服务类型建过实例，这里只关心最后一次（按名取用）
        verify(componentFactory, atLeastOnce()).createLoadBalancer(captor.capture());
        assertThat(captor.getValue().getType()).isEqualTo("weighted");
    }

    @Test
    @DisplayName("写坏策略时返回失败并保留原实例，不再换成 random")
    void unsupportedStrategyKeepsExistingLoadBalancer() {
        final LoadBalancer before = manager.getLoadBalancer(ModelServiceRegistry.ServiceType.chat);

        final boolean applied = manager.reinitializeLoadBalancer(
                ModelServiceRegistry.ServiceType.chat, config("foobar"));

        assertThat(applied).isFalse();
        assertThat(manager.getLoadBalancer(ModelServiceRegistry.ServiceType.chat)).isSameAs(before);
    }

    @Test
    @DisplayName("合法策略成功替换运行时实例")
    void supportedStrategyReplacesLoadBalancer() {
        final LoadBalancer before = manager.getLoadBalancer(ModelServiceRegistry.ServiceType.chat);

        final boolean applied = manager.reinitializeLoadBalancer(
                ModelServiceRegistry.ServiceType.chat, config("least-connections"));

        assertThat(applied).isTrue();
        assertThat(manager.getLoadBalancer(ModelServiceRegistry.ServiceType.chat)).isNotSameAs(before);
    }

    @Test
    @DisplayName("带前后空白的策略名被判为受支持并归一后创建（#1593）")
    void whitespacePaddedStrategyIsNormalized() {
        final boolean applied = manager.reinitializeLoadBalancer(
                ModelServiceRegistry.ServiceType.chat, config("  Round-Robin  "));

        assertThat(applied).isTrue();
    }

    private static ModelRouterProperties.LoadBalanceConfig config(final String type) {
        final ModelRouterProperties.LoadBalanceConfig config = new ModelRouterProperties.LoadBalanceConfig();
        config.setType(type);
        return config;
    }
}
