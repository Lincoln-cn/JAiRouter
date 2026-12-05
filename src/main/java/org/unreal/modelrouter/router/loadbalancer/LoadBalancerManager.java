package org.unreal.modelrouter.router.loadbalancer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeNames;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 重构后的负载均衡管理器
 * 消除了重复的创建逻辑，统一使用ComponentFactory
 */
@Component
public class LoadBalancerManager {
    private static final Logger logger = LoggerFactory.getLogger(LoadBalancerManager.class);

    /**
     * 服务类型 → 负载均衡器。
     *
     * <p>v3.5.4(#655)：原先是 {@link EnumMap}。{@link #updateConfiguration()} 会 {@code clear()} +
     * 重填，而 {@link #getLoadBalancer} 是每个请求都会走的读路径 —— 读写并发时 EnumMap 既不安全，
     * 读方也可能在 clear 与重填之间拿到 null（随后又往非线程安全的 map 里 put）。
     * 换成并发容器后，惰性兜底也改成 computeIfAbsent，不会重复创建。</p>
     */
    private final Map<ModelServiceRegistry.ServiceType, LoadBalancer> loadBalancers =
            new ConcurrentHashMap<>();

    /**
     * 按策略名缓存的负载均衡器（v3.5.4，#649）。
     *
     * <p>池路由与规则策略会用策略名取用负载均衡器，而 round-robin / least-connections
     * 的计数与在途连接数都在实例内部，若每个请求都新建实例，计数永远从零开始，
     * 等价于固定选第一个候选。缓存键是策略名本身，配置只有 {@code type}，因此不随配置热更失效。</p>
     */
    private final Map<String, LoadBalancer> strategyLoadBalancers = new ConcurrentHashMap<>();

    private final ComponentFactory componentFactory;
    private final ServiceTypeResolver serviceTypeResolver;
    private final ConfigConverterHelper configConverterHelper;
    private final ModelRouterProperties properties;

    public LoadBalancerManager(final ComponentFactory componentFactory,
                               final ServiceTypeResolver serviceTypeResolver,
                               final ConfigConverterHelper configConverterHelper,
                               final ModelRouterProperties properties) {
        this.componentFactory = componentFactory;
        this.serviceTypeResolver = serviceTypeResolver;
        this.configConverterHelper = configConverterHelper;
        this.properties = properties;
        initializeLoadBalancers();
    }

    /**
     * 初始化所有服务的负载均衡器
     */
    private void initializeLoadBalancers() {
        logger.info("Initializing load balancers for all service types");

        ModelRouterProperties.LoadBalanceConfig globalConfig = properties.getLoadBalance();

        for (ModelServiceRegistry.ServiceType serviceType : ModelServiceRegistry.ServiceType.values()) {
            try {
                ModelRouterProperties.LoadBalanceConfig serviceConfig =
                        getServiceLoadBalanceConfig(serviceType);
                ModelRouterProperties.LoadBalanceConfig effectiveConfig =
                        configConverterHelper.getEffectiveLoadBalanceConfig(serviceConfig, globalConfig);

                LoadBalancer loadBalancer = componentFactory.createLoadBalancer(effectiveConfig);
                loadBalancers.put(serviceType, loadBalancer);

                logger.debug("Initialized load balancer for service type: {} with strategy: {}",
                        serviceType, effectiveConfig.getType());
            } catch (Exception e) {
                logger.error("Failed to initialize load balancer for service type: {}. Error: {}",
                        serviceType, e.getMessage());
                LoadBalancer defaultLoadBalancer = componentFactory.createLoadBalancer(
                        configConverterHelper.createDefaultLoadBalanceConfig());
                loadBalancers.put(serviceType, defaultLoadBalancer);
            }
        }

        logger.info("Load balancer initialization completed. Total load balancers: {}",
                loadBalancers.size());
    }

    /**
     * 获取服务特定的负载均衡配置
     */
    private ModelRouterProperties.LoadBalanceConfig getServiceLoadBalanceConfig(
            final ModelServiceRegistry.ServiceType serviceType) {
        if (properties.getServices() == null) {
            return null;
        }

        // #1458：配置键可能是驼峰（services.yml 的 imgGen / imgEdit），标准键直接取不到，
        // 会让服务级 load-balance 配置被静默忽略、回落到聚合默认策略。
        final String configuredKey = ServiceTypeNames.findConfigKey(
                properties.getServices().keySet(), serviceType);
        final ModelRouterProperties.ServiceConfig serviceConfig = configuredKey == null
                ? null
                : properties.getServices().get(configuredKey);

        return serviceConfig != null ? serviceConfig.getLoadBalance() : null;
    }

    /**
     * 获取指定服务类型的负载均衡器
     */
    public LoadBalancer getLoadBalancer(final ModelServiceRegistry.ServiceType serviceType) {
        return loadBalancers.computeIfAbsent(serviceType, type -> {
            logger.warn("No load balancer found for service type: {}, creating default", type);
            return componentFactory.createLoadBalancer(
                    configConverterHelper.createDefaultLoadBalanceConfig());
        });
    }

    /**
     * 为指定服务类型设置负载均衡器
     */
    public void setLoadBalancer(final ModelServiceRegistry.ServiceType serviceType, final LoadBalancer loadBalancer) {
        if (loadBalancer == null) {
            throw new IllegalArgumentException("LoadBalancer cannot be null");
        }
        loadBalancers.put(serviceType, loadBalancer);
        logger.info("Set custom load balancer for service type: {}", serviceType);
    }

    /**
     * 动态更新单个服务的负载均衡配置
     */
    public void updateServiceLoadBalancer(final ModelServiceRegistry.ServiceType serviceType,
                                          final ModelRouterProperties.LoadBalanceConfig config) {
        try {
            LoadBalancer newLoadBalancer = componentFactory.createLoadBalancer(config);
            LoadBalancer oldLoadBalancer = loadBalancers.put(serviceType, newLoadBalancer);

            logger.info("Updated load balancer for service type: {} from {} to {}",
                    serviceType,
                    oldLoadBalancer != null ? oldLoadBalancer.getClass().getSimpleName() : "null",
                    newLoadBalancer.getClass().getSimpleName());
        } catch (Exception e) {
            logger.error("Failed to update load balancer for service type: {}. Error: {}",
                    serviceType, e.getMessage());
            throw new RuntimeException("Failed to update load balancer", e);
        }
    }

    /**
     * 获取所有负载均衡器的状态信息
     */
    public Map<ModelServiceRegistry.ServiceType, String> getLoadBalancerStatus() {
        Map<ModelServiceRegistry.ServiceType, String> status =
                new EnumMap<>(ModelServiceRegistry.ServiceType.class);

        loadBalancers.forEach((serviceType, loadBalancer) -> {
            status.put(serviceType, loadBalancer.getClass().getSimpleName());
        });

        return status;
    }

    /**
     * 重新加载所有配置
     * 用于配置热更新
     */
    public synchronized void updateConfiguration() {
        logger.info("Updating load balancer configuration");

        Map<ModelServiceRegistry.ServiceType, LoadBalancer> oldLoadBalancers =
                new ConcurrentHashMap<>(loadBalancers);

        try {
            loadBalancers.clear();
            initializeLoadBalancers();

            logger.info("Load balancer configuration updated successfully");
        } catch (Exception e) {
            logger.error("Failed to update load balancer configuration, rolling back. Error: {}",
                    e.getMessage());
            // 回滚到旧配置
            loadBalancers.clear();
            loadBalancers.putAll(oldLoadBalancers);
            throw new RuntimeException("Failed to update configuration", e);
        }
    }

    /**
     * 验证所有负载均衡器配置
     */
    public boolean validateConfiguration() {
        ModelRouterProperties.LoadBalanceConfig globalConfig = properties.getLoadBalance();

        // 验证全局配置
        if (!componentFactory.validateLoadBalanceConfig(globalConfig)) {
            logger.warn("Invalid global load balance configuration");
            return false;
        }

        // 验证各服务配置
        if (properties.getServices() != null) {
            for (Map.Entry<String, ModelRouterProperties.ServiceConfig> entry
                    : properties.getServices().entrySet()) {

                String serviceKey = entry.getKey();
                ModelRouterProperties.ServiceConfig serviceConfig = entry.getValue();

                if (serviceConfig.getLoadBalance() != null
                        && !componentFactory.validateLoadBalanceConfig(serviceConfig.getLoadBalance())) {
                    logger.warn("Invalid load balance configuration for service: {}", serviceKey);
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * LoadBalancerManager需要添加的方法
     * 用于支持动态配置更新时重新初始化负载均衡器
     */

    /**
     * 重新初始化指定服务的负载均衡器
     * @param serviceType 服务类型
     * @param loadBalanceConfig 新的负载均衡配置
     */
    public void reinitializeLoadBalancer(final ModelServiceRegistry.ServiceType serviceType,
                                         final ModelRouterProperties.LoadBalanceConfig loadBalanceConfig) {
        try {
            // 移除旧的负载均衡器
            loadBalancers.remove(serviceType);

            // 创建新的负载均衡器
            LoadBalancer newLoadBalancer = componentFactory.createLoadBalancer(loadBalanceConfig);
            loadBalancers.put(serviceType, newLoadBalancer);

            logger.info("服务 {} 的负载均衡器已重新初始化，类型: {}",
                    serviceType, loadBalanceConfig.getType());
        } catch (Exception e) {
            logger.warn("重新初始化服务 {} 的负载均衡器失败: {}", serviceType, e.getMessage());
            // 如果失败，创建默认负载均衡器
            LoadBalancer defaultLoadBalancer = createDefaultLoadBalancer();
            loadBalancers.put(serviceType, defaultLoadBalancer);
        }
    }

    /**
     * 创建默认负载均衡器
     * @return 默认负载均衡器
     */
    private LoadBalancer createDefaultLoadBalancer() {
        // 返回随机负载均衡器作为默认值
        ModelRouterProperties.LoadBalanceConfig defaultConfig = new ModelRouterProperties.LoadBalanceConfig();
        defaultConfig.setType("random");
        return componentFactory.createLoadBalancer(defaultConfig);
    }

    /**
     * 获取负载均衡器数量
     */
    public int getLoadBalancerCount() {
        return loadBalancers.size();
    }

    /**
     * 按策略名获取负载均衡器(v2.8.5 规则引擎支持)
     * 基于配置创建指定策略的实例,不修改现有注册表
     *
     * @param strategy 策略名: random/round-robin/least-connections/ip-hash/consistent-hash
     * @return 对应策略的负载均衡器;未知策略返回 null
     */
    public LoadBalancer getLoadBalancerByStrategy(final String strategy) {
        if (strategy == null || strategy.isBlank()) {
            return null;
        }
        final String normalized = strategy.trim().toLowerCase();
        try {
            return strategyLoadBalancers.computeIfAbsent(normalized, this::createLoadBalancerByStrategy);
        } catch (Exception e) {
            logger.warn("创建负载均衡器失败, strategy: {}, fallback to null", strategy, e);
            return null;
        }
    }

    /**
     * 按策略名创建一个不保留状态的负载均衡器（只在缓存未命中时调用一次）。
     */
    private LoadBalancer createLoadBalancerByStrategy(final String strategy) {
        ModelRouterProperties.LoadBalanceConfig config = new ModelRouterProperties.LoadBalanceConfig();
        config.setType(strategy);
        return componentFactory.createLoadBalancer(config);
    }

    /**
     * 检查是否有指定服务类型的负载均衡器
     */
    public boolean hasLoadBalancer(final ModelServiceRegistry.ServiceType serviceType) {
        return loadBalancers.containsKey(serviceType);
    }
}