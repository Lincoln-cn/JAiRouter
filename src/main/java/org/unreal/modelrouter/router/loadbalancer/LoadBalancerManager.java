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

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 重构后的负载均衡管理器
 * 消除了重复的创建逻辑，统一使用ComponentFactory
 */
@Component
public class LoadBalancerManager {
    private static final Logger logger = LoggerFactory.getLogger(LoadBalancerManager.class);

    /** 受支持的策略名，与 {@code ComponentFactory.createLoadBalancer} 的 switch 分支保持一致（#1461）。 */
    private static final Set<String> SUPPORTED_STRATEGIES = Set.of(
            "random", "weighted", "round-robin", "least-connections", "ip-hash", "consistent-hash", "latency",
            "cost-aware");

    /**
     * 受支持的策略名（权威清单，不含池路由别名），供配置校验器与守卫测试比对（issue #1817）。
     */
    public static Set<String> supportedStrategies() {
        return SUPPORTED_STRATEGIES;
    }

    /**
     * 池路由（{@code PoolDefinition.strategy}）历史沿用的别名（#1766）：{@code weighted-random} 就是
     * {@code weighted} —— {@link org.unreal.modelrouter.router.loadbalancer.impl.RandomLoadBalancer} 本就按
     * 实例权重抽取。统一在这里归一，避免池配置校验、按名取负载均衡器、工厂 switch 三处各说各话。
     */
    private static final String WEIGHTED_RANDOM_ALIAS = "weighted-random";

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
        Objects.requireNonNull(serviceType, "serviceType must not be null (issue #1810)");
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
     * 重新初始化指定服务的负载均衡器（#1461）。
     *
     * <p>先在旁边建好新实例、成功后再替换，失败时保留原策略；不受支持的策略名直接拒绝，
     * 不再静默回落到 random（{@code ComponentFactory.createLoadBalancer} 对未知类型的兜底
     * 仍保留给只读路径，例如 {@link #getLoadBalancerByStrategy(String)}）。</p>
     *
     * @param serviceType 服务类型
     * @param loadBalanceConfig 新的负载均衡配置
     * @return 是否成功替换；{@code false} 表示配置不受支持或创建失败，运行时仍用旧策略
     */
    public boolean reinitializeLoadBalancer(final ModelServiceRegistry.ServiceType serviceType,
                                            final ModelRouterProperties.LoadBalanceConfig loadBalanceConfig) {
        if (loadBalanceConfig == null) {
            logger.warn("服务 {} 的负载均衡策略不受支持: null，保留原策略", serviceType);
            return false;
        }
        // #1593：判定函数会 trim+小写，创建分支的 switch 不会 —— 先归一，避免「校验通过但落到默认策略」
        final String normalizedType = loadBalanceConfig.getType() == null
                ? null : loadBalanceConfig.getType().trim().toLowerCase(Locale.ROOT);
        loadBalanceConfig.setType(normalizedType);
        if (!isSupportedStrategy(normalizedType)) {
            logger.warn("服务 {} 的负载均衡策略不受支持: {}，保留原策略", serviceType, normalizedType);
            return false;
        }
        try {
            final LoadBalancer newLoadBalancer = componentFactory.createLoadBalancer(loadBalanceConfig);
            loadBalancers.put(serviceType, newLoadBalancer);
            logger.info("服务 {} 的负载均衡器已重新初始化，类型: {}",
                    serviceType, loadBalanceConfig.getType());
            return true;
        } catch (Exception e) {
            logger.warn("重新初始化服务 {} 的负载均衡器失败，保留原策略: {}", serviceType, e.getMessage());
            return false;
        }
    }

    /**
     * 判断策略名是否受支持（与 {@code ComponentFactory.createLoadBalancer} 的分支保持一致）。
     */
    public static boolean isSupportedStrategy(final String strategy) {
        return strategy != null && SUPPORTED_STRATEGIES.contains(normalizeStrategyName(strategy));
    }

    /**
     * 供错误提示使用的策略名清单（含池路由沿用的 {@code weighted-random} 别名）。
     */
    public static List<String> supportedStrategyNames() {
        final List<String> names = new ArrayList<>(SUPPORTED_STRATEGIES);
        names.add(WEIGHTED_RANDOM_ALIAS);
        Collections.sort(names);
        return names;
    }

    /**
     * 策略名归一：去空白、转小写，并把池路由别名 {@code weighted-random} 映射为 {@code weighted}。
     */
    static String normalizeStrategyName(final String strategy) {
        if (strategy == null) {
            return null;
        }
        final String normalized = strategy.trim().toLowerCase(Locale.ROOT);
        return WEIGHTED_RANDOM_ALIAS.equals(normalized) ? "weighted" : normalized;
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
        final String normalized = normalizeStrategyName(strategy);
        // issue #1817：javadoc 声明「未知策略返回 null」，但工厂 default 分支会静默造一个
        // RandomLoadBalancer 并永久缓存，调用方永远看不到 null。先判支持集，未知直接返回 null，
        // 让配置错误回落到调用方的兜底（全局策略）而不是静默换随机。
        if (!isSupportedStrategy(normalized)) {
            return null;
        }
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
        config.setType(normalizeStrategyName(strategy));
        return componentFactory.createLoadBalancer(config);
    }

    /**
     * 检查是否有指定服务类型的负载均衡器
     */
    public boolean hasLoadBalancer(final ModelServiceRegistry.ServiceType serviceType) {
        return loadBalancers.containsKey(serviceType);
    }
}
