package org.unreal.modelrouter.router.loadbalancer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.loadbalancer.impl.RoundRobinLoadBalancer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 服务级负载均衡配置的键解析（#1458）.
 *
 * <p>{@code services.yml} 里图像服务的键是驼峰 {@code imgGen} / {@code imgEdit}，而读取侧
 * 若用 {@code ServiceTypeResolver#getServiceConfigKey} 拼出的连字符小写键（{@code img-gen}）
 * 去查，就永远取不到服务级 {@code load-balance}，只能回落到全局策略。本测试固定
 * 「驼峰键也要被读到」这一约定。</p>
 *
 * @since 3.9.4
 */
@DisplayName("服务级负载均衡配置的键解析（#1458）")
class ServiceConfigKeyResolutionTest {

    @Test
    @DisplayName("驼峰键 imgGen 的 load-balance 配置会被采用")
    void camelCaseServiceKeyConfigIsApplied() {
        final ModelRouterProperties.LoadBalanceConfig imgGenConfig = new ModelRouterProperties.LoadBalanceConfig();
        imgGenConfig.setType("least-connections");
        final ModelRouterProperties.ServiceConfig serviceConfig = new ModelRouterProperties.ServiceConfig();
        serviceConfig.setLoadBalance(imgGenConfig);

        final ModelRouterProperties properties = new ModelRouterProperties();
        properties.setServices(Map.of("imgGen", serviceConfig));
        final ModelRouterProperties.LoadBalanceConfig globalConfig = new ModelRouterProperties.LoadBalanceConfig();
        globalConfig.setType("round-robin");
        properties.setLoadBalance(globalConfig);

        final List<String> createdTypes = new ArrayList<>();
        final ComponentFactory factory = mock(ComponentFactory.class);
        when(factory.createLoadBalancer(any())).thenAnswer(invocation -> {
            createdTypes.add(((ModelRouterProperties.LoadBalanceConfig) invocation.getArgument(0)).getType());
            return new RoundRobinLoadBalancer();
        });

        new LoadBalancerManager(factory, new ServiceTypeResolver(), new ConfigConverterHelper(), properties);

        assertEquals(ServiceType.values().length, createdTypes.size(),
                "每个服务类型都应创建一个负载均衡器");
        assertEquals("least-connections", createdTypes.get(ServiceType.imgGen.ordinal()),
                "imgGen 的服务级 load-balance 必须被读到，而不是回落到全局 round-robin");
    }
}
