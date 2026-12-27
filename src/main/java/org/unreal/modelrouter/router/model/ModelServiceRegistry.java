package org.unreal.modelrouter.router.model;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.capability.Capability;
import org.unreal.modelrouter.router.capability.CapabilityMetadataResolver;
import org.unreal.modelrouter.router.capability.CapabilityRoutingProperties;
import org.unreal.modelrouter.router.capability.CapabilitySupport;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.config.core.ConfigMergeService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeNames;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.fallback.FallbackManager;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerCallTracker;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.loadbalancer.monitor.RoutingMonitorService;
import org.unreal.modelrouter.router.ratelimit.RateLimitConfig;
import org.unreal.modelrouter.router.ratelimit.RateLimitContext;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.ratelimit.ServiceRateLimitHolder;
import org.unreal.modelrouter.router.pool.PoolSelector;
import org.unreal.modelrouter.router.pool.model.PoolDefinition;
import org.unreal.modelrouter.router.rule.RuleDecision;
import org.unreal.modelrouter.router.rule.RuleDecisionHolder;
import org.unreal.modelrouter.router.rule.RuleEngineService;
import org.unreal.modelrouter.router.rule.RuleStatsService;
import org.unreal.modelrouter.router.rule.model.RuleDefinition;
import org.unreal.modelrouter.monitor.tracing.wrapper.LoadBalancerTracingWrapper;
import org.unreal.modelrouter.router.loadbalancer.AffinityContextHolder;
import org.unreal.modelrouter.router.loadbalancer.AffinityKeyResolver;
import org.unreal.modelrouter.router.loadbalancer.impl.StickyLoadBalancer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 模型服务注册表 - 重构版
 * 负责管理所有模型服务的注册、选择和状态管理
 * 支持动态配置更新和服务发现
 */
@Configuration
@EnableConfigurationProperties(ModelRouterProperties.class)
@org.springframework.context.annotation.DependsOn("jpaDatabaseInitializer")
public class ModelServiceRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(ModelServiceRegistry.class);

    /** issue #1734：未注入配置时的默认准入（开启、x- 前缀），只读共享。 */
    private static final TagsHeaderProperties DEFAULT_TAGS_HEADER_PROPERTIES = new TagsHeaderProperties();

    /** v2.9.7: 请求级标签路由 header,值格式 key=value,key2=value2(逗号分隔,容忍空格,空项跳过) */
    private static final String TAGS_HEADER = "X-JAiRouter-Tags";

    /**
     * issue #1760：内部维度键。调用方标签头剥掉前缀后若落到这些键上，等于可以绕过
     * TARGET_TAGS 的管理面配置直接圈选 provider/model，故一律忽略。
     */
    private static final Set<String> RESERVED_TAG_KEYS = Set.of("provider", "model");

    /**
     * 获取所有服务类型
     * @return 服务类型集合
     */
    public Set<String> getAllServiceTypes() {
         return Arrays.stream(ServiceType.values()).map(Enum::name).collect(Collectors.toSet());
    }

    public enum ServiceType {
        chat, embedding, rerank, tts, stt, imgGen, imgEdit
    }

    // 依赖组件
    private final LoadBalancerManager loadBalancerManager;
    private final ServiceStateManager serviceStateManager;
    private final RateLimitManager rateLimitManager;
    private final CircuitBreakerManager circuitBreakerManager;
    private final FallbackManager fallbackManager;
    private final ConfigMergeService configMergeService;
    private final ServiceTypeResolver serviceTypeResolver;
    private final ConfigConverterHelper configConverterHelper;

    // v2.7.7: 实例选择优化器
    private final SelectInstanceOptimizer selectInstanceOptimizer;

    /** issue #1734：请求级标签 header 的准入配置；未注入时按默认值（开启 + x- 前缀）处理。 */
    private TagsHeaderProperties tagsHeaderProperties;

    /**
     * 3.11-A2（#2053）：能力感知路由配置。为 null 时不启用（直接 new 出来的单测实例默认不启用）；
     * Spring 装配后注入 {@link CapabilityRoutingProperties}（默认 enabled=true）。
     */
    private CapabilityRoutingProperties capabilityRoutingProperties;

    /** 3.11-A2：实例能力标签解析器（无状态）；未注入时使用内置实例。 */
    private CapabilityMetadataResolver capabilityMetadataResolver = new CapabilityMetadataResolver();

    /** 3.11-A2：指标前缀来源；未注入时回落到 jairouter_。 */
    private MonitoringProperties monitoringProperties;

    // v2.7.20: WebClient缓存管理器
    private final WebClientCacheManager webClientCacheManager;

    // v2.7.28: 辅助组件
    private final ServiceInstanceSelector instanceSelector;
    private final ServiceConfigBuilder configBuilder;

    // v2.7.0: 路由监控服务
    private final RoutingMonitorService routingMonitorService;

    /** #688: 让「选择时加计数」与「完成时减计数」落在同一个 LB 实例上的记账器 */
    private final LoadBalancerCallTracker callTracker = new LoadBalancerCallTracker();

    /**
     * #690: 粘性包装器按「委托 LB」复用。
     *
     * <p>{@link StickyLoadBalancer} 内部用实例字段缓存
     * 哈希环快照（指纹不变就不重建），在请求路径上每请求 new 一个等于缓存永不命中——每个请求都要
     * 全量重建 {@code virtualNodes × 实例数} 次哈希。委托 LB 本身已按服务类型/策略缓存
     * （#649），因此以它作键即可得到稳定复用；键的数量上界是「服务类型数 × 策略数」。</p>
     */
    private final java.util.Map<LoadBalancer, StickyLoadBalancer> stickyLoadBalancers =
            new java.util.concurrent.ConcurrentHashMap<>();

    // v2.8.5: 规则引擎(延迟注入,避免循环依赖)
    private RuleEngineService ruleEngine;

    // v2.8.7: 规则命中统计(延迟注入,避免循环依赖)
    private RuleStatsService ruleStatsService;

    /**
     * #1238: adapter 注册表（延迟取）.
     *
     * <p>{@link AdapterRegistry} 构造注入了本类，直接反向注入会构成循环引用
     * （{@code spring.main.allow-circular-references=false}），
     * 因此这里用 {@link ObjectProvider} 把解析推迟到真正用到它的时候。</p>
     */
    private ObjectProvider<AdapterRegistry> adapterRegistryProvider;

    /** #1238: 可选指标出口（actuator 不在时只是不打点，不影响选路）。 */
    private MeterRegistry meterRegistry;

    // v2.8.9: 资源池选择器(延迟注入,避免循环依赖)
    private PoolSelector poolSelector;

    // 配置和缓存
    private final ModelRouterProperties originalProperties;
    private volatile Map<String, Object> currentConfig;
    private volatile Map<String, ServiceRuntimeConfig> serviceConfigCache;

    /**
     * v2.8.5: 规则引擎延迟注入
     * required=false:规则引擎不可用时路由行为与之前完全一致
     */
    @Autowired(required = false)
    public void setRuleEngine(final RuleEngineService ruleEngine) {
        this.ruleEngine = ruleEngine;
    }

    /**
     * v2.8.7: 规则命中统计延迟注入
     * required=false:统计不可用时路由行为不变
     */
    @Autowired(required = false)
    public void setRuleStatsService(final RuleStatsService ruleStatsService) {
        this.ruleStatsService = ruleStatsService;
    }

    /**
     * #1238: 注入 adapter 注册表的延迟提供者（不触发实例化，避免循环引用）.
     *
     * @param adapterRegistryProvider Spring 提供的延迟解析器
     */
    @Autowired
    public void setAdapterRegistryProvider(final ObjectProvider<AdapterRegistry> adapterRegistryProvider) {
        this.adapterRegistryProvider = adapterRegistryProvider;
    }

    /**
     * #1238: 注入可选指标出口.
     *
     * @param meterRegistry Micrometer 注册表；未启用 actuator 时为 {@code null}
     */
    @Autowired(required = false)
    public void setMeterRegistry(final MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * v2.8.9: 资源池选择器延迟注入
     * required=false:池不可用时路由行为不变(auto-model 走原逻辑)
     */
    @Autowired(required = false)
    public void setPoolSelector(final PoolSelector poolSelector) {
        this.poolSelector = poolSelector;
    }

    /**
     * issue #1734：请求级标签 header 的准入配置。
     *
     * <p>required=false 是为了让直接 new 出来的单测实例保持可构造；未注入时
     * {@link #effectiveTagsHeaderProperties()} 回落到默认值，与线上装配后的行为一致。</p>
     */
    @Autowired(required = false)
    public void setTagsHeaderProperties(final TagsHeaderProperties tagsHeaderProperties) {
        this.tagsHeaderProperties = tagsHeaderProperties;
    }

    /**
     * 3.11-A2（#2053）：能力感知路由配置。
     *
     * <p>required=false 让直接 new 出来的单测实例保持可构造；未注入时不启用，
     * 避免旧夹具共享 mock 计数器被新的打点调用干扰。Spring 装配后由
     * {@link CapabilityRoutingProperties}（默认 enabled=true、unknownPolicy=ALLOW）驱动。</p>
     */
    @Autowired(required = false)
    public void setCapabilityRoutingProperties(final CapabilityRoutingProperties capabilityRoutingProperties) {
        this.capabilityRoutingProperties = capabilityRoutingProperties;
    }

    /**
     * 3.11-A2（#2053）：注入能力标签解析器（可选，便于测试替换）。
     */
    @Autowired(required = false)
    public void setCapabilityMetadataResolver(final CapabilityMetadataResolver capabilityMetadataResolver) {
        if (capabilityMetadataResolver != null) {
            this.capabilityMetadataResolver = capabilityMetadataResolver;
        }
    }

    /**
     * 3.11-A2（#2053）：注入监控前缀配置（可选）。
     */
    @Autowired(required = false)
    public void setMonitoringProperties(final MonitoringProperties monitoringProperties) {
        this.monitoringProperties = monitoringProperties;
    }

    public ModelServiceRegistry(final ModelRouterProperties properties,
                                final ServiceStateManager serviceStateManager,
                                final RateLimitManager rateLimitManager,
                                final LoadBalancerManager loadBalancerManager,
                                final CircuitBreakerManager circuitBreakerManager,
                                final FallbackManager fallbackManager,
                                final ConfigMergeService configMergeService,
                                final ServiceTypeResolver serviceTypeResolver,
                                final ConfigConverterHelper configConverterHelper,
                                final WebClientCacheManager webClientCacheManager,
                                final RoutingMonitorService routingMonitorService) {
        this.originalProperties = properties;
        this.serviceStateManager = serviceStateManager;
        this.rateLimitManager = rateLimitManager;
        this.loadBalancerManager = loadBalancerManager;
        this.circuitBreakerManager = circuitBreakerManager;
        this.fallbackManager = fallbackManager;
        this.configMergeService = configMergeService;
        this.serviceTypeResolver = serviceTypeResolver;
        this.configConverterHelper = configConverterHelper;
        this.webClientCacheManager = webClientCacheManager;
        this.routingMonitorService = routingMonitorService;
        this.serviceConfigCache = new ConcurrentHashMap<>();
        this.selectInstanceOptimizer = new SelectInstanceOptimizer(serviceStateManager, circuitBreakerManager);
        this.instanceSelector = new ServiceInstanceSelector(
                serviceStateManager, rateLimitManager, circuitBreakerManager, routingMonitorService);
        this.configBuilder = new ServiceConfigBuilder(
                configConverterHelper, rateLimitManager, circuitBreakerManager, fallbackManager);
    }

    @PostConstruct
    public void initialize() {
        LOGGER.info("正在初始化ModelServiceRegistry...");

        try {
            LOGGER.debug("开始合并YAML和持久化配置");
            refreshFromMergedConfig();
            LOGGER.debug("配置合并完成，当前配置大小: {}", currentConfig != null ? currentConfig.size() : 0);

            LOGGER.debug("开始初始化各个管理器");
            initializeManagers();
            LOGGER.debug("所有管理器初始化完成");

            LOGGER.info("ModelServiceRegistry初始化完成");
            logCurrentConfiguration();
        } catch (Exception e) {
            LOGGER.error("ModelServiceRegistry初始化失败", e);
            throw new RuntimeException("Failed to initialize ModelServiceRegistry", e);
        }
    }

    public void refreshFromMergedConfig() {
        LOGGER.info("正在刷新运行时配置...");

        // #819：快照式整体替换 + 失败回滚。刷新前的配置/缓存/services 副本先留底，
        // 中途任何一步抛错都退回旧快照，不留「缓存已换、负载均衡器/限流器没跟上」的半更新状态。
        final Map<String, Object> previousConfig = this.currentConfig;
        final Map<String, ServiceRuntimeConfig> previousCache = this.serviceConfigCache;
        final Map<String, ModelRouterProperties.ServiceConfig> previousServices = snapshotServices();
        try {
            Map<String, Object> mergedConfig = loadMergedConfig();

            // #905：缓存键统一为「规范化服务键」。配置里的键可能是驼峰（imgGen / imgEdit），
            // 而读取侧一律用 ServiceTypeResolver.getServiceConfigKey(...) 的连字符小写形式，
            // 两边口径不一致会让 imgGen / imgEdit 的运行时配置读不到（图像能力整体 404）。
            final Map<String, ServiceRuntimeConfig> newCache =
                    canonicalizeCacheKeys(configBuilder.rebuildServiceConfigCache(mergedConfig));
            this.currentConfig = mergedConfig;
            updateOriginalPropertiesFromConfig(mergedConfig);
            this.serviceConfigCache = newCache;
            reinitializeLoadBalancers();
            // v2.8.8: 合并配置中的限流配置应用到运行时限流器(重启后持久化配置生效;YAML 无覆盖时不变)
            applyPersistedRateLimits(mergedConfig);
            // #1368：全局限流段不在 services 子树下，需单独应用；否则 Web 改上限后必须重启才生效
            applyPersistedGlobalRateLimit(mergedConfig);
            // #1362：熔断阈值/超时/成功阈值同理 —— 否则 Web 改熔断配置后已存在的熔断器仍按旧阈值判定。
            // 三个值都没变时 applyConfig 直接返回，不会无谓重建把失败计数清零。
            circuitBreakerManager.applyConfig(originalProperties.getCircuitBreaker());

            LOGGER.info("运行时配置刷新完成，当前包含 {} 个服务", newCache.size());
        } catch (Exception e) {
            this.currentConfig = previousConfig;
            this.serviceConfigCache = previousCache;
            restoreServices(previousServices);
            LOGGER.error("刷新运行时配置失败，已回滚到刷新前的快照", e);
        }
    }

    /**
     * #707: 读取当前生效的配置（持久化配置优先；没有持久化配置时回落到 YAML 配置）。
     *
     * @return 合并后的配置，永不为 {@code null}
     */
    private Map<String, Object> loadMergedConfig() {
        final Map<String, Object> persistedConfig = configMergeService.getPersistedConfig();
        if (persistedConfig != null && !persistedConfig.isEmpty()) {
            return persistedConfig;
        }

        LOGGER.info("未找到合并配置，使用默认配置");
        if (originalProperties != null) {
            final Map<String, Object> fromYaml =
                    configConverterHelper.convertModelRouterPropertiesToMap(originalProperties);
            if (fromYaml != null) {
                return fromYaml;
            }
        }
        LOGGER.warn("原始配置也为空，使用空配置");
        return new HashMap<>();
    }

    /**
     * #707: 精确刷新单个服务的运行时缓存。
     *
     * <p>{@link #refreshFromMergedConfig()} 会重建整张缓存表；配置写入通常只影响一个服务，用它会让
     * 其它服务的 {@link ServiceRuntimeConfig} 对象被无谓替换。本方法只重建传入的服务。</p>
     *
     * @param serviceKey 服务配置键（{@code chat} / {@code img-gen} 等，支持别名与大小写差异）
     * @return {@code true} 表示该服务的缓存条目已按最新配置重建
     */
    public boolean refreshServiceConfig(final String serviceKey) {
        return !refreshServiceConfigs(Collections.singletonList(serviceKey)).isEmpty();
    }

    /**
     * #707: 精确刷新多个服务的运行时缓存，只重建 {@code serviceKeys} 涉及的条目。
     *
     * <p>刷新范围与全量刷新保持一致（只是缩小到指定服务）：缓存条目、该服务的负载均衡器
     * （有实例时）、该服务的限流器（配置里带 {@code rateLimit} 段时），以及
     * {@link ModelRouterProperties} 里的服务配置副本（粘性会话判定读它）。</p>
     *
     * <p>键在合并后的配置里已经不存在时（例如批量更新把服务删掉了），对应缓存条目会被移除，
     * 避免已删除的服务继续参与路由。</p>
     *
     * @param serviceKeys 服务配置键集合
     * @return 实际被重建的服务键集合（不含被移除的键）
     */
    @SuppressWarnings("unchecked")
    public Set<String> refreshServiceConfigs(final Collection<String> serviceKeys) {
        if (serviceKeys == null || serviceKeys.isEmpty()) {
            return Collections.emptySet();
        }

        final Map<String, Object> mergedConfig = loadMergedConfig();
        final Map<String, Object> services = servicesOf(mergedConfig);
        final Map<String, ServiceRuntimeConfig> newCache = new ConcurrentHashMap<>(
                serviceConfigCache != null ? serviceConfigCache : Collections.emptyMap());
        final Map<String, ModelRouterProperties.ServiceConfig> newPropertiesServices = new HashMap<>();
        if (originalProperties != null && originalProperties.getServices() != null) {
            newPropertiesServices.putAll(originalProperties.getServices());
        }

        final Map<String, Map<String, Object>> refreshedConfigs = new HashMap<>();
        for (String requestedKey : serviceKeys) {
            if (requestedKey == null || requestedKey.isBlank()) {
                continue;
            }
            final String resolvedKey = resolveServiceKey(services, requestedKey);
            if (resolvedKey == null) {
                removeServiceFromCache(newCache, newPropertiesServices, requestedKey);
                continue;
            }
            final Object rawServiceConfig = services.get(resolvedKey);
            if (!(rawServiceConfig instanceof Map)) {
                LOGGER.warn("服务 {} 的配置不是对象，跳过运行时缓存刷新", resolvedKey);
                continue;
            }
            final Map<String, Object> serviceConfigMap = (Map<String, Object>) rawServiceConfig;
            // #905：与全量刷新一致，写入缓存与配置副本都用规范化键
            final String cacheKey = canonicalCacheKey(resolvedKey);
            try {
                newCache.put(cacheKey, configBuilder.buildServiceRuntimeConfig(serviceConfigMap));
                newPropertiesServices.put(cacheKey,
                        configConverterHelper.convertMapToServiceConfig(serviceConfigMap));
            } catch (RuntimeException e) {
                // 与全量刷新（ServiceConfigBuilder 逐个服务兜底）一致：单个服务配置写坏时保留旧缓存，
                // 不让「已经落库成功」的写入对外报失败，但要留下证据
                LOGGER.warn("重建服务 {} 的运行时配置失败，保留旧缓存: {}", resolvedKey, e.getMessage(), e);
                continue;
            }
            refreshedConfigs.put(cacheKey, serviceConfigMap);
        }

        final Map<String, Object> previousConfig = this.currentConfig;
        final Map<String, ServiceRuntimeConfig> previousCache = this.serviceConfigCache;
        final Map<String, ModelRouterProperties.ServiceConfig> previousServices = snapshotServices();
        try {
            this.currentConfig = mergedConfig;
            this.serviceConfigCache = newCache;
            if (originalProperties != null) {
                originalProperties.setServices(newPropertiesServices);
            }
            applyTargetedRuntimeEffects(refreshedConfigs);
        } catch (RuntimeException e) {
            // #819：一次刷新要么整体生效、要么整体回退，不能只把缓存换掉而让 LB/限流器停在旧配置
            this.currentConfig = previousConfig;
            this.serviceConfigCache = previousCache;
            restoreServices(previousServices);
            LOGGER.error("运行时缓存刷新失败，已回滚到刷新前的快照: {}", e.getMessage(), e);
            throw e;
        }

        LOGGER.info("运行时缓存已按服务精确刷新，涉及 {} 个服务", refreshedConfigs.size());
        return new HashSet<>(refreshedConfigs.keySet());
    }

    /**
     * #905: 规范化缓存键。
     *
     * <p>配置里的服务键可能是驼峰（{@code imgGen}）、下划线或连字符写法，而读取侧
     * （{@link #selectInstance}、负载均衡器、模型清单）统一用
     * {@code ServiceTypeResolver#getServiceConfigKey} 得到的连字符小写形式（{@code img-gen}）。
     * 写入与读取必须用同一口径，否则服务配置写进缓存后永远读不到。</p>
     *
     * @param serviceKey 配置里的原始键
     * @return 规范化后的键；无法识别为已知服务类型时原样返回
     */
    private String canonicalCacheKey(final String serviceKey) {
        if (serviceKey == null || serviceKey.isBlank()) {
            return serviceKey;
        }
        final ServiceType type = serviceTypeResolver.parseServiceType(serviceKey);
        if (type == null) {
            return serviceKey;
        }
        final String canonical = serviceTypeResolver.getServiceConfigKey(type);
        return canonical != null && !canonical.isBlank() ? canonical : serviceKey;
    }

    /**
     * #905: 把整张缓存按规范化键重建；两个原始键规范化后相同则保留先出现的那个并打 warn。
     */
    private Map<String, ServiceRuntimeConfig> canonicalizeCacheKeys(
            final Map<String, ServiceRuntimeConfig> rawCache) {
        if (rawCache == null || rawCache.isEmpty()) {
            return rawCache;
        }
        final Map<String, ServiceRuntimeConfig> normalized = new java.util.LinkedHashMap<>(rawCache.size());
        for (Map.Entry<String, ServiceRuntimeConfig> entry : rawCache.entrySet()) {
            final String key = canonicalCacheKey(entry.getKey());
            if (key == null) {
                continue;
            }
            final ServiceRuntimeConfig previous = normalized.putIfAbsent(key, entry.getValue());
            if (previous != null) {
                LOGGER.warn("服务配置键 {} 规范化后为 {}，与已存在的同名键冲突，保留先出现的那个",
                        entry.getKey(), key);
            }
        }
        return new ConcurrentHashMap<>(normalized);
    }

    /**
     * #707: 把「配置里已经没有」的服务从缓存与配置副本中摘掉（含别名/大小写同义键）。
     */
    private void removeServiceFromCache(final Map<String, ServiceRuntimeConfig> cache,
                                        final Map<String, ModelRouterProperties.ServiceConfig> propertiesServices,
                                        final String serviceKey) {
        final ServiceType requestedType = serviceTypeResolver.parseServiceType(serviceKey);
        for (String cachedKey : new ArrayList<>(cache.keySet())) {
            final boolean sameKey = cachedKey.equalsIgnoreCase(serviceKey);
            final boolean sameType = requestedType != null
                    && requestedType == serviceTypeResolver.parseServiceType(cachedKey);
            if (!sameKey && !sameType) {
                continue;
            }
            cache.remove(cachedKey);
            propertiesServices.remove(cachedKey);
            LOGGER.info("服务 {} 已不在配置中，移除其运行时缓存（键 {}）", serviceKey, cachedKey);
        }
    }

    /**
     * #707: 对刚重建缓存的服务应用运行时副作用（负载均衡器 + 限流器），范围与全量刷新一致。
     */
    private void applyTargetedRuntimeEffects(final Map<String, Map<String, Object>> refreshedConfigs) {
        final List<String> failed = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : refreshedConfigs.entrySet()) {
            final String serviceKey = entry.getKey();
            final ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);
            final ServiceType type = serviceTypeResolver.parseServiceType(serviceKey);
            if (runtimeConfig == null || type == null) {
                LOGGER.warn("无法识别的服务键 {}，跳过负载均衡器/限流器刷新", serviceKey);
                continue;
            }
            try {
                if (!runtimeConfig.getInstances().isEmpty()
                        && !loadBalancerManager.reinitializeLoadBalancer(
                                type, runtimeConfig.getLoadBalanceConfig())) {
                    // #1461：策略不受支持或创建失败时不再落到 random，保持旧策略并按 #819 回滚
                    throw new IllegalStateException("负载均衡策略不受支持或创建失败");
                }
                applyPersistedRateLimit(type, entry.getValue());
            } catch (RuntimeException e) {
                LOGGER.warn("服务 {} 的负载均衡/限流配置未能应用到运行时: {}", serviceKey, e.getMessage(), e);
                failed.add(serviceKey);
            }
        }
        if (!failed.isEmpty()) {
            // #819：把「派生组件没跟上」变成可回滚的失败，而不是静默的半更新
            throw new IllegalStateException("以下服务的负载均衡器/限流器未能应用: " + String.join(", ", failed));
        }
    }

    /**
     * #819：快照当前 services 副本；{@code originalProperties} 或 services 为 null 时返回 {@code null}。
     */
    private Map<String, ModelRouterProperties.ServiceConfig> snapshotServices() {
        if (originalProperties == null || originalProperties.getServices() == null) {
            return null;
        }
        return new HashMap<>(originalProperties.getServices());
    }

    /**
     * #819：把 services 回滚到刷新前的副本（{@code services} 为 {@code null} 表示刷新前没有副本）。
     */
    private void restoreServices(final Map<String, ModelRouterProperties.ServiceConfig> services) {
        if (originalProperties != null && services != null) {
            originalProperties.setServices(services);
        }
    }

    /**
     * #707: 取出合并配置里的 {@code services} 段（缺失或类型不符时返回空 Map）。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> servicesOf(final Map<String, Object> mergedConfig) {
        if (mergedConfig == null || !(mergedConfig.get("services") instanceof Map)) {
            return Collections.emptyMap();
        }
        return (Map<String, Object>) mergedConfig.get("services");
    }

    /**
     * #707: 把调用方给的服务键解析成配置里实际使用的键。
     *
     * <p>顺序：精确匹配 → 别名归一后的标准键（{@code imgGen} / {@code img_gen} → {@code img-gen}）
     * → 忽略大小写匹配。都匹配不上返回 {@code null}。</p>
     */
    private String resolveServiceKey(final Map<String, Object> services, final String serviceKey) {
        if (services.containsKey(serviceKey)) {
            return serviceKey;
        }

        final ServiceType type = serviceTypeResolver.parseServiceType(serviceKey);
        if (type != null) {
            final String canonicalKey = serviceTypeResolver.getServiceConfigKey(type);
            if (canonicalKey != null && services.containsKey(canonicalKey)) {
                return canonicalKey;
            }
        }

        for (String existingKey : services.keySet()) {
            if (existingKey != null && existingKey.equalsIgnoreCase(serviceKey)) {
                return existingKey;
            }
        }
        return null;
    }

    /**
     * 规则引擎求值 + 命中统计（issue #1285 抽出的可复用决策点）。
     *
     * <p>v2.8.5: 求值命中后重写模型名 / 锁定实例 / 覆盖 LB 策略;未命中返回 {@code null}。
     * v2.8.7: 命中统计仅在决策生效点计数（{@code resolveRuleAdapterName} / dry-run 不计数）。</p>
     *
     * <p>issue #1285: 缓存命中早于 {@code selectInstance} 会绕过规则引擎,入口须在读缓存<b>之前</b>
     * 调用本方法拿到决策（访问控制动作先于缓存生效）。求值无副作用,限流扣减在
     * {@link #enforceRuleRateLimit} 单独执行;已求值的决策经 {@link RuleDecisionHolder} 传入
     * {@code selectInstance} 复用,避免命中统计双计。</p>
     *
     * @return 命中的决策;无规则命中 / 规则引擎未装配时返回 {@code null}
     */
    public RuleDecision evaluateRules(final ServiceType serviceType,
                                      final String modelName,
                                      final String clientIp,
                                      final Map<String, String> headers) {
        RuleDecision ruleDecision = ruleEngine != null
                ? ruleEngine.evaluate(serviceType, modelName, clientIp, headers)
                : null;
        if (ruleDecision != null && ruleStatsService != null) {
            ruleStatsService.recordHit(ruleDecision.getRule().getId(),
                    ruleDecision.getRule().getAction().getType().name());
        }
        return ruleDecision;
    }

    /**
     * 执行 RATE_LIMIT 规则动作的限流判定（issue #1285 抽出）。
     *
     * <p>v2.8.8: RATE_LIMIT 动作仅在决策生效点执行一次（与命中统计同处,防双计）。
     * issue #1285: 该判定必须早于缓存命中生效——被规则限流的调用方不得靠蹭缓存放行;
     * 超限抛 {@code 429}（不读缓存、不预扣配额与服务级限流）。非 RATE_LIMIT 决策或
     * {@code decision == null} 时本方法为空操作。</p>
     */
    public void enforceRuleRateLimit(final RuleDecision ruleDecision,
                                     final ServiceType serviceType,
                                     final String modelName,
                                     final String clientIp) {
        if (ruleDecision != null && rateLimitManager != null
                && ruleDecision.getRule().getAction() != null
                && ruleDecision.getRule().getAction().getType() == RuleDefinition.ActionType.RATE_LIMIT) {
            RuleDefinition.Action action = ruleDecision.getRule().getAction();
            RateLimitConfig ruleCfg = new RateLimitConfig();
            ruleCfg.setEnabled(true);
            ruleCfg.setAlgorithm(action.getAlgorithm() != null ? action.getAlgorithm() : "token-bucket");
            ruleCfg.setCapacity(action.getCapacity() != null ? action.getCapacity() : 100L);
            ruleCfg.setRate(action.getRate() != null ? action.getRate() : 10L);
            ruleCfg.setScope(action.getScope() != null ? action.getScope() : "rule");
            if (action.getWarmUpPeriod() != null) {
                ruleCfg.setWarmUpPeriod(action.getWarmUpPeriod());
            }
            RateLimitContext ruleContext = new RateLimitContext(
                    serviceType, modelName, clientIp, 1, null, null, ruleDecision.getRule().getId());
            if (!rateLimitManager.tryAcquireRule(ruleDecision.getRule().getId(), ruleCfg, ruleContext)) {
                throw new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Rate limit rule exceeded: " + ruleDecision.getRule().getName());
            }
        }
    }

    /**
     * 选择服务实例(无请求头版本,内部调用路径)
     */
    public ModelRouterProperties.ModelInstance selectInstance(final ServiceType serviceType,
                                                              final String modelName,
                                                              final String clientIp) {
        return selectInstance(serviceType, modelName, clientIp, null);
    }

    /**
     * 选择服务实例
     * v2.8.5: 支持规则引擎(按 header 等条件路由);无规则/不匹配时行为与之前完全一致
     */
    public ModelRouterProperties.ModelInstance selectInstance(final ServiceType serviceType,
                                                              final String modelName,
                                                              final String clientIp,
                                                              final Map<String, String> headers) {
        return selectInstance(serviceType, modelName, clientIp, headers, null, null, null);
    }

    /**
     * #1849: 显式携带请求级路由上下文的重选入口。
     *
     * <p>异步重试/故障重选时 {@code ServiceRequestHandler} 已清理 ThreadLocal，
     * {@code preservedEvaluation} 与 {@code preservedAffinity} 让重选复用原请求的
     * 规则决策（避免重复求值/重复限流扣减）与亲和性原始组件（避免粘性键漂移）。
     * 传 {@code null} 时回退到当前线程的 Holder，与旧行为一致。</p>
     */
    public ModelRouterProperties.ModelInstance selectInstance(final ServiceType serviceType,
                                                              final String modelName,
                                                              final String clientIp,
                                                              final Map<String, String> headers,
                                                              final RuleDecisionHolder.Evaluated preservedEvaluation,
                                                              final AffinityContextHolder.Snapshot preservedAffinity) {
        return selectInstance(serviceType, modelName, clientIp, headers, preservedEvaluation, preservedAffinity, null);
    }

    /**
     * 3.11-A2（#2053）：显式携带能力需求的重选入口。
     *
     * <p>{@code requiredCapabilities} 是请求推断需要的能力（如 {@link Capability#TOOLS}），
     * 与显式标签过滤叠加（AND）而非替代：在普通模型、资源池、auto-model、规则锁定实例
     * 等各分支汇总为 {@code availableInstances} 之后、adapter 过滤之前统一按实例标签过滤。
     * 语义：{@code capability.<name>=true} → 支持；显式 {@code false} → 不支持（排除）；
     * 缺失或非法 → UNKNOWN，按 {@code jairouter.routing.capability.unknown-policy} 处理
     * （ALLOW 放行，DENY 排除）。全部候选被排除时抛 503，不进入负载均衡。</p>
     *
     * <p>{@code null}/空集且开关启用时只记录一次 outcome=none 的请求计数，
     * 不改变任何候选。旧签名委托到此方法并传 {@code null}。</p>
     */
    public ModelRouterProperties.ModelInstance selectInstance(final ServiceType serviceType,
                                                              final String modelName,
                                                              final String clientIp,
                                                              final Map<String, String> headers,
                                                              final RuleDecisionHolder.Evaluated preservedEvaluation,
                                                              final AffinityContextHolder.Snapshot preservedAffinity,
                                                              final Set<Capability> requiredCapabilities) {
        if (serviceType == null) {
            throw new IllegalArgumentException("ServiceType cannot be null");
        }
        if (modelName == null || modelName.trim().isEmpty()) {
            throw new IllegalArgumentException("ModelName cannot be null or empty");
        }

        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);

        if (runtimeConfig == null || runtimeConfig.getInstances().isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "No instances found for model '" + modelName + "' in service type '" + serviceType + "'");
        }

        // v2.8.5: 规则引擎求值(命中后重写模型名/锁定实例/覆盖LB策略;未命中走原逻辑)
        // issue #1285: 入口(读缓存之前)已求值的决策经 RuleDecisionHolder 传入复用 ——
        // 命中统计与 RATE_LIMIT 扣减都只在决策生效点执行一次,防双计/双扣;
        // 未求值(如 BaseAdapter 失败重选、InstanceSelector 内部调用)时在此求值,行为与既有完全一致。
        RuleDecisionHolder.Evaluated evaluated = preservedEvaluation != null
                ? preservedEvaluation
                : RuleDecisionHolder.current();
        RuleDecision ruleDecision = evaluated != null
                ? evaluated.decision()
                : evaluateRules(serviceType, modelName, clientIp, headers);
        // v2.8.8: RATE_LIMIT 动作 — 仅决策生效点执行(与命中统计同处,resolveRuleAdapterName 侧不执行,防双计)
        if (evaluated == null) {
            enforceRuleRateLimit(ruleDecision, serviceType, modelName, clientIp);
        }

        String effectiveModelName = ruleDecision != null && ruleDecision.getTargetModelName() != null
                ? ruleDecision.getTargetModelName() : modelName;

        List<ModelRouterProperties.ModelInstance> candidates = runtimeConfig.getInstances();
        if (ruleDecision != null && ruleDecision.getTargetInstanceId() != null) {
            String targetInstanceId = ruleDecision.getTargetInstanceId();
            candidates = candidates.stream()
                    .filter(i -> targetInstanceId.equals(i.getInstanceId())
                            || targetInstanceId.equals(i.getName())
                            // issue #1009：兼容历史数据里按数据库主键记录的目标实例标识
                            || targetInstanceId.equals(i.getId()))
                    .collect(Collectors.toList());
            if (candidates.isEmpty()) {
                throw new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "No instances found for rule target instance '" + targetInstanceId + "'");
            }
            // 锁定实例时按目标实例自身名称匹配,不受原 modelName 限制
            effectiveModelName = candidates.get(0).getName();
        }

        // v2.9.7: 标签过滤 — 规则 TARGET_TAGS 优先,否则解析请求 header X-JAiRouter-Tags;
        // issue #1734: header 侧受 jairouter.routing.tags-header 准入控制(总闸 + x- 前缀)，规则侧不受限;
        // 过滤后空候选与 TARGET_INSTANCE 一致抛 404;池路由(池名显式圈选)不受标签圈选影响
        // (能力感知路由是另一层约束:在池/auto 候选汇总后统一过滤,不受此豁免,见下方 3.11-A2 注释)
        Map<String, String> requiredTags = ruleDecision != null ? ruleDecision.getTargetTags() : null;
        if (requiredTags == null) {
            requiredTags = parseTagsHeader(headers);
        }
        if (requiredTags != null && !requiredTags.isEmpty()) {
            candidates = selectInstanceOptimizer.filterByTags(candidates, requiredTags);
            if (candidates.isEmpty()) {
                throw new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "No instances found matching tags " + requiredTags
                                + " for model '" + effectiveModelName + "'");
            }
        }

        // v2.8.9: 资源池路由 — effectiveModelName 命中池名 → 池成员候选 + 池策略;
        // 未命中时 auto-model 回退为该服务全部健康实例,其余走原模型名过滤
        List<ModelRouterProperties.ModelInstance> availableInstances;
        LoadBalancer loadBalancer;
        PoolDefinition matchedPool = poolSelector != null
                ? poolSelector.findPool(serviceType, effectiveModelName) : null;
        if (matchedPool != null) {
            availableInstances = poolSelector.resolveCandidates(matchedPool, runtimeConfig.getInstances());
            loadBalancer = resolvePoolLoadBalancer(loadBalancerManager, matchedPool.getStrategy(), serviceType);
        } else {
            if (PoolSelector.AUTO_MODEL.equals(effectiveModelName) && poolSelector != null) {
                availableInstances = poolSelector.autoFallbackCandidates(
                        runtimeConfig.getInstances(), serviceType);
            } else {
                availableInstances = selectInstanceOptimizer.filterAvailableInstances(
                        candidates, effectiveModelName, serviceType);
            }
            loadBalancer = loadBalancerManager.getLoadBalancer(serviceType);
            // v2.8.5: 规则指定 LB 策略时覆盖
            if (ruleDecision != null && ruleDecision.getLbStrategy() != null) {
                LoadBalancer ruleLoadBalancer =
                        loadBalancerManager.getLoadBalancerByStrategy(ruleDecision.getLbStrategy());
                if (ruleLoadBalancer != null) {
                    loadBalancer = ruleLoadBalancer;
                }
            }
        }

        // 3.11-A2（#2053）：能力感知过滤 —— 必须在池/auto/普通候选都汇总之后，
        // 否则池与 auto-model 会绕过约束；放在 adapter 过滤之前且保持原有错误语义。
        // 3.12-V4（#2094）：VISION 还要经过实际 adapter 传输能力门槛；开关关闭时不做声明过滤、
        // 也不算能力指标，但含图请求仍必须通过传输门槛，不能让图片被发往不具备该能力的适配器。
        CapabilityFilterOutcome capabilityOutcome = null;
        CapabilityFilterOutcome transportOnlyOutcome = null;
        List<Capability> appliedCapabilities = Collections.emptyList();
        if (capabilityRoutingProperties != null && capabilityRoutingProperties.isEnabled()) {
            appliedCapabilities = orderedCapabilities(requiredCapabilities);
            if (appliedCapabilities.isEmpty()) {
                recordCapabilityRequest(null, "none");
            } else {
                for (final Capability capability : appliedCapabilities) {
                    recordCapabilityRequest(capability, "applied");
                }
                capabilityOutcome = filterByCapabilities(
                        availableInstances, appliedCapabilities, serviceType, ruleDecision);
                final List<String> capabilityNames = canonicalCapabilityNames(appliedCapabilities);
                if (capabilityOutcome.kept().isEmpty()) {
                    for (final Capability capability : appliedCapabilities) {
                        recordCapabilityNoCandidate(capability);
                    }
                    LOGGER.warn("能力感知路由无可用候选: service={}, model={}, requiredCapabilities={}, "
                                    + "candidatesBefore={}, excludedByCapability={}, declaredFalse={}, unknown={}, "
                                    + "excludedByAdapterTransport={}",
                            serviceType, effectiveModelName, capabilityNames,
                            capabilityOutcome.candidatesBefore(), capabilityOutcome.excludedTotal(),
                            capabilityOutcome.declaredFalseExcluded(), capabilityOutcome.unknownExcluded(),
                            capabilityOutcome.adapterUnsupportedExcluded());
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            capabilityNoCandidateMessage(effectiveModelName, capabilityNames, capabilityOutcome));
                }
                availableInstances = capabilityOutcome.kept();
            }
        } else if (requiredCapabilities != null && requiredCapabilities.contains(Capability.VISION)) {
            transportOnlyOutcome =
                    filterVisionTransportOnly(availableInstances, serviceType, ruleDecision);
            if (transportOnlyOutcome.kept().isEmpty()) {
                LOGGER.warn("能力感知路由无可用候选（声明过滤已关闭，仅校验图片传输）: service={}, model={}, "
                                + "requiredCapabilities=[vision], candidatesBefore={}, excludedByCapability=0, "
                                + "excludedByAdapterTransport={}",
                        serviceType, effectiveModelName, transportOnlyOutcome.candidatesBefore(),
                        transportOnlyOutcome.adapterUnsupportedExcluded());
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        capabilityNoCandidateMessage(effectiveModelName, List.of("vision"), transportOnlyOutcome));
            }
            availableInstances = transportOnlyOutcome.kept();
        }

        // #1238: 生效 adapter 未注册的实例不参与选路。否则错误要拖到转发阶段取适配器时才抛
        // （客户端看到 5xx），而健康检查只探网络可达性、一直报 HEALTHY，运维只能翻日志。
        availableInstances = dropInstancesWithUnresolvableAdapter(
                availableInstances, serviceType, effectiveModelName);

        if (availableInstances.isEmpty()) {
            throw instanceSelector.createAppropriateException(serviceType, effectiveModelName, candidates);
        }

        // #688: StickyLoadBalancer 的 recordCall/recordCallComplete 都直接委托给 delegate，
        // 真正的在途计数发生在包装之前的那个 LB 上，因此这里先记住它，完成回调时按同一实例减计数。
        final LoadBalancer accountingLoadBalancer = loadBalancer;

        // v2.9.0: 会话粘性路由 — 按 sticky.scope 配置解析亲和性键，用 StickyLoadBalancer 包装原 LB
        String stickyScope = getStickyScope(serviceType);
        String affinityKey;
        if (preservedAffinity != null) {
            affinityKey = stickyScope != null
                    ? preservedAffinity.resolveKey(stickyScope)
                    : preservedAffinity.affinityKey();
        } else {
            affinityKey = stickyScope != null
                    ? AffinityContextHolder.resolveKey(stickyScope)
                    : AffinityContextHolder.get();
        }
        if (affinityKey != null && stickyScope != null) {
            // #690: 复用粘性包装器，别每请求 new（内部哈希环快照缓存依赖实例复用）
            final LoadBalancer sticky = stickyLoadBalancerFor(loadBalancer);
            if (sticky != null) {
                loadBalancer = sticky;
            }
        }

        // v2.8.8: 服务级限流检查(每请求恰一次;实例级在 selectWithRateLimit 内;无配置零开销)
        // v2.9.10: 缓存命中提前短路场景——handler 层已预扣服务级限流(见 ServiceRateLimitHolder),
        // 此处跳过以保持恰一次语义;非缓存路径(无 key/disabled)标志未设置,行为与现状完全一致
        if (!ServiceRateLimitHolder.isAcquired()
                && rateLimitManager != null && !rateLimitManager.tryAcquire(
                new RateLimitContext(serviceType, effectiveModelName, clientIp, 1, null, null))) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Service rate limit exceeded for service type '" + serviceType + "'");
        }

        ModelRouterProperties.ModelInstance selectedInstance =
                instanceSelector.selectWithRateLimit(
                        availableInstances, loadBalancer, affinityKey, clientIp, serviceType, effectiveModelName);

        if (selectedInstance == null) {
            // #901: 实例级限流拒绝是「限流」，不是「服务不可用」。原先回 503 会让客户端与
            // 各自的 SDK 把它当成 5xx 故障重试（OpenAI SDK 默认重试 5xx），在限流桶已经
            // 空的情况下继续打上来；同时监控/负载均衡会把 503 记成实例故障。
            // 服务级限流在同一方法内一直回 429，这里对齐成同一语义。
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "All instances rate limited for model '" + effectiveModelName + "'");
        }

        if (capabilityOutcome != null) {
            LOGGER.info("能力感知路由命中: service={}, model={}, requiredCapabilities={}, "
                            + "candidatesBefore={}, excludedByCapability={}, excludedByAdapterTransport={}, "
                            + "unknownEligible={}, chosenInstanceId={}",
                    serviceType, effectiveModelName, canonicalCapabilityNames(appliedCapabilities),
                    capabilityOutcome.candidatesBefore(), capabilityOutcome.excludedTotal(),
                    capabilityOutcome.adapterUnsupportedExcluded(),
                    capabilityOutcome.unknownEligible(), instanceRef(selectedInstance));
        } else if (transportOnlyOutcome != null) {
            LOGGER.info("图片传输能力路由命中（声明过滤已关闭）: service={}, model={}, "
                            + "requiredCapabilities=[vision], candidatesBefore={}, excludedByCapability=0, "
                            + "excludedByAdapterTransport={}, chosenInstanceId={}",
                    serviceType, effectiveModelName, transportOnlyOutcome.candidatesBefore(),
                    transportOnlyOutcome.adapterUnsupportedExcluded(), instanceRef(selectedInstance));
        }

        // v2.7.0: 记录路由选择事件
        String strategy = getActualStrategyName(loadBalancer);
        routingMonitorService.recordSelection(
                serviceType.name().toLowerCase(),
                effectiveModelName,
                strategy,
                selectedInstance,
                clientIp,
                availableInstances.size());

        loadBalancer.recordCall(selectedInstance);
        callTracker.track(LoadBalancerCallTracker.key(serviceType.name(), selectedInstance),
                accountingLoadBalancer);
        return selectedInstance;
    }

    /**
     * v2.8.5: 解析规则指定的目标适配器名(供 ServiceRequestHandler 消费 TARGET_ADAPTER 动作)
     * 必须传原始 modelName 与 selectInstance 求值输入一致,保证二次求值确定性
     *
     * @return 规则指定的适配器名;无规则/不匹配/非 TARGET_ADAPTER 动作返回 null
     */
    public String resolveRuleAdapterName(final ServiceType serviceType,
                                         final String modelName,
                                         final String clientIp,
                                         final Map<String, String> headers) {
        if (ruleEngine == null) {
            return null;
        }
        RuleDecision decision = ruleEngine.evaluate(serviceType, modelName, clientIp, headers);
        return decision != null ? decision.getTargetAdapterName() : null;
    }

    /**
     * 资源池命中后选择负载均衡器：策略名缺失/未知时回退到该服务类型的负载均衡器。
     * <p>issue #1810：旧实现在策略为 null 时回退到 {@code getLoadBalancer(null)}，
     * {@code ConcurrentHashMap.computeIfAbsent(null, ...)} 抛 NPE，导致该池虚拟模型的全部请求 500。
     */
    static LoadBalancer resolvePoolLoadBalancer(final LoadBalancerManager loadBalancerManager,
                                                final String strategy,
                                                final ServiceType serviceType) {
        final LoadBalancer byStrategy = loadBalancerManager.getLoadBalancerByStrategy(strategy);
        return byStrategy != null ? byStrategy : loadBalancerManager.getLoadBalancer(serviceType);
    }

    public String getModelPath(final ServiceType serviceType, final String modelName) {
        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);

        if (runtimeConfig == null || runtimeConfig.getInstances().isEmpty()) {
            return "";
        }

        Optional<ModelRouterProperties.ModelInstance> matchingInstance = runtimeConfig.getInstances().stream()
                .filter(instance -> modelName.equals(instance.getName()))
                .findFirst();

        return matchingInstance.map(ModelRouterProperties.ModelInstance::getPath).orElse("");
    }

    public String getServiceAdapter(final ServiceType serviceType) {
        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);
        return runtimeConfig != null ? runtimeConfig.getAdapter() : null;
    }

    public void recordCallComplete(final ServiceType serviceType, final ModelRouterProperties.ModelInstance instance) {
        LoadBalancer loadBalancer = accountingLoadBalancerFor(serviceType, instance);
        if (loadBalancer != null) {
            loadBalancer.recordCallComplete(instance);
        }
        circuitBreakerManager.recordSuccess(instance.getInstanceId(), instance.getBaseUrl());
    }

    public void recordCallFailure(final ServiceType serviceType, final ModelRouterProperties.ModelInstance instance) {
        LoadBalancer loadBalancer = accountingLoadBalancerFor(serviceType, instance);
        if (loadBalancer != null) {
            loadBalancer.recordCallFailure(instance);
        }
        circuitBreakerManager.recordFailure(instance.getInstanceId(), instance.getBaseUrl());
    }

    /**
     * v2.9.3: 记录实例调用完成（带调用时长和成功状态），将 durationMs 传递给负载均衡器钩子
     */
    public void recordCallComplete(final ServiceType serviceType,
                                   final ModelRouterProperties.ModelInstance instance,
                                   final long durationMs,
                                   final boolean success) {
        LoadBalancer loadBalancer = accountingLoadBalancerFor(serviceType, instance);
        if (loadBalancer != null) {
            loadBalancer.recordCallComplete(instance, durationMs, success);
        }
        // v3.5.4（#647）：只有真正成功才重置熔断失败计数。此前无条件 recordSuccess，
        // 导致「完成了但不算成功」的调用（如 4xx 客户端错误）被记成成功，掩盖了实例故障；
        // 同时签名里的 success 形同虚设（#655 第 7 条）。
        if (success) {
            circuitBreakerManager.recordSuccess(instance.getInstanceId(), instance.getBaseUrl());
        }
    }

    /**
     * v2.9.3: 记录实例调用失败（带调用时长和错误码），将 durationMs 传递给负载均衡器钩子
     */
    public void recordCallFailure(final ServiceType serviceType,
                                  final ModelRouterProperties.ModelInstance instance,
                                  final long durationMs,
                                  final String errorCode) {
        recordCallFailure(serviceType, instance, durationMs, errorCode, null);
    }

    /**
     * issue #1010: 记录实例调用失败（带错误码与异常类名），失败详情透传给熔断器，
     * 供 503 响应体 / 管理端点 / 复位响应回显真实失败原因。
     *
     * @param exceptionClass 异常类名（如 ConnectException），可空
     * @since v3.8.0
     */
    public void recordCallFailure(final ServiceType serviceType,
                                  final ModelRouterProperties.ModelInstance instance,
                                  final long durationMs,
                                  final String errorCode,
                                  final String exceptionClass) {
        LoadBalancer loadBalancer = accountingLoadBalancerFor(serviceType, instance);
        if (loadBalancer != null) {
            loadBalancer.recordCallFailure(instance, durationMs, errorCode);
        }
        circuitBreakerManager.recordFailure(instance.getInstanceId(), instance.getBaseUrl(),
                instance.getName(), serviceType.name(), errorCode, exceptionClass);
    }

    /**
     * #690: 取（必要时创建）委托 LB 对应的粘性包装器。
     *
     * <p>同一个委托 LB 永远拿到同一个包装器实例，因此其中的哈希环快照缓存能真正命中。
     * 包装器本身无状态地按请求参数（affinityKey/instances）工作，复用不引入跨请求串扰。</p>
     *
     * @param delegate 被包装的负载均衡器
     * @return 粘性包装器；{@code delegate} 为 null 时返回 null
     */
    LoadBalancer stickyLoadBalancerFor(final LoadBalancer delegate) {
        if (delegate == null) {
            return null;
        }
        return stickyLoadBalancers.computeIfAbsent(delegate,
                key -> new StickyLoadBalancer(key, serviceStateManager, circuitBreakerManager));
    }

    /**
     * #690: 当前缓存的粘性包装器数量（供测试与排障使用）。
     *
     * @return 缓存条目数
     */
    int getStickyLoadBalancerCacheSize() {
        return stickyLoadBalancers.size();
    }

    /**
     * #688: 取回该实例记账时使用的 LB 并把未完成数减一。
     *
     * <p>没有记账记录时（例如直接调用完成回调的测试或其它入口）退回按服务类型取 LB，
     * 保持与修复前一致的行为。</p>
     *
     * @param serviceType 服务类型
     * @param instance    实例
     * @return 应当执行完成/失败回调的 LB，可能为 null
     */
    private LoadBalancer accountingLoadBalancerFor(final ServiceType serviceType,
                                                   final ModelRouterProperties.ModelInstance instance) {
        // 测试里有 mock(X.class, CALLS_REAL_METHODS) 构造的实例：不跑构造器 ⇒ 字段初始化器不生效，
        // callTracker 会是 null。这里按「没有记账表就退回旧取法」处理，生产路径不受影响。
        final LoadBalancerCallTracker tracker = callTracker;
        if (instance == null || tracker == null) {
            return loadBalancerManager.getLoadBalancer(serviceType);
        }
        final LoadBalancer tracked = tracker.take(
                LoadBalancerCallTracker.key(serviceType.name(), instance));
        return tracked != null ? tracked : loadBalancerManager.getLoadBalancer(serviceType);
    }

    /**
     * #688: 该实例当前未完成的调用数（供测试与排障使用）。
     *
     * @param serviceType 服务类型
     * @param instance    实例
     * @return 未完成调用数
     */
    public int getOutstandingCalls(final ServiceType serviceType,
                                   final ModelRouterProperties.ModelInstance instance) {
        if (instance == null) {
            return 0;
        }
        return callTracker.outstanding(LoadBalancerCallTracker.key(serviceType.name(), instance));
    }

    public CircuitBreaker.State getInstanceCircuitBreakerState(final ModelRouterProperties.ModelInstance instance) {
        return circuitBreakerManager.getState(instance.getInstanceId(), instance.getBaseUrl());
    }

    // ==================== 查询方法 ====================

    public Set<ServiceType> getAvailableServiceTypes() {
        return serviceConfigCache.entrySet().stream()
                .filter(entry -> !entry.getValue().getInstances().isEmpty())
                .map(entry -> serviceTypeResolver.parseServiceType(entry.getKey()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    public Set<String> getAvailableModels(final ServiceType serviceType) {
        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);

        if (runtimeConfig == null) {
            return Collections.emptySet();
        }

        return runtimeConfig.getInstances().stream()
                .map(ModelRouterProperties.ModelInstance::getName)
                .collect(Collectors.toSet());
    }

    public Map<ServiceType, List<ModelRouterProperties.ModelInstance>> getAllInstances() {
        Map<ServiceType, List<ModelRouterProperties.ModelInstance>> result = new HashMap<>();

        for (Map.Entry<String, ServiceRuntimeConfig> entry : serviceConfigCache.entrySet()) {
            ServiceType serviceType = serviceTypeResolver.parseServiceType(entry.getKey());
            if (serviceType != null) {
                result.put(serviceType, new ArrayList<>(entry.getValue().getInstances()));
            }
        }

        return result;
    }

    public ModelRouterProperties.ServiceConfig getServiceConfig(final ServiceType serviceType) {
        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);

        if (runtimeConfig == null) {
            return null;
        }

        ModelRouterProperties.ServiceConfig serviceConfig = new ModelRouterProperties.ServiceConfig();
        serviceConfig.setInstances(new ArrayList<>(runtimeConfig.getInstances()));
        serviceConfig.setAdapter(runtimeConfig.getAdapter());
        serviceConfig.setLoadBalance(runtimeConfig.getLoadBalanceConfig());
        serviceConfig.setRateLimit(runtimeConfig.getRateLimitConfig());
        serviceConfig.setCircuitBreaker(runtimeConfig.getCircuitBreakerConfig());
        serviceConfig.setFallback(runtimeConfig.getFallbackConfig());

        return serviceConfig;
    }

    public String getLoadBalanceStrategy(final ServiceType serviceType) {
        LoadBalancer loadBalancer = loadBalancerManager.getLoadBalancer(serviceType);
        return loadBalancer != null ? loadBalancer.getClass().getSimpleName() : "Unknown";
    }

    public FallbackManager getFallbackManager() {
        return fallbackManager;
    }

    // ==================== 动态更新方法 ====================

    public void updateServiceInstances(
            final ServiceType serviceType,
            final List<ModelRouterProperties.ModelInstance> instances) {
        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);

        if (runtimeConfig != null) {
            // #819：写时复制 + 单次 put 发布，避免并发请求读到「实例已换、适配器还是旧的」
            final ServiceRuntimeConfig updated = runtimeConfig.copy();
            updated.setInstances(new ArrayList<>(instances));
            serviceConfigCache.put(serviceKey, updated);
            LOGGER.info("已更新服务 {} 的实例，共 {} 个实例", serviceType, instances.size());
        }
    }

    public void updateServiceAdapter(final ServiceType serviceType, final String adapter) {
        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);

        if (runtimeConfig != null) {
            // #819：写时复制 + 单次 put 发布（同上）
            final ServiceRuntimeConfig updated = runtimeConfig.copy();
            updated.setAdapter(adapter);
            serviceConfigCache.put(serviceKey, updated);
            LOGGER.info("已更新服务 {} 的适配器为: {}", serviceType, adapter);
        }
    }

    // ==================== 私有方法 ====================

    /**
     * v2.9.0: 获取指定服务类型的粘性亲和性粒度(scope)。
     * 粘性未启用时返回 null(调用方跳过粘性路由)。
     * scope 值: "tenant_model"(默认) 或 "tenant"。
     */
    private String getStickyScope(final ServiceType serviceType) {
        String serviceKey = serviceTypeResolver.getServiceConfigKey(serviceType);
        ServiceRuntimeConfig runtimeConfig = serviceConfigCache.get(serviceKey);
        if (runtimeConfig == null) {
            return null;
        }
        List<ModelRouterProperties.ModelInstance> instances = runtimeConfig.getInstances();
        if (instances == null || instances.size() <= 1) {
            return null;
        }
        if (originalProperties != null && originalProperties.getServices() != null) {
            // #1458：配置里可能写成 imgGen 这类驼峰键，标准键（img-gen）直接取不到，
            // 该服务的 sticky.enabled / affinity-key-scope 会被静默忽略。
            final String configuredKey = ServiceTypeNames.findConfigKey(
                    originalProperties.getServices().keySet(), serviceType);
            final ModelRouterProperties.ServiceConfig svcConfig = configuredKey == null
                    ? null
                    : originalProperties.getServices().get(configuredKey);
            if (svcConfig != null && svcConfig.getSticky() != null) {
                if (!Boolean.TRUE.equals(svcConfig.getSticky().getEnabled())) {
                    return null;
                }
                String scope = svcConfig.getSticky().getAffinityKeyScope();
                return scope != null ? scope : AffinityKeyResolver.SCOPE_TENANT_MODEL;
            }
        }
        // 默认: 不启用粘性（issue #1095 / 3.8.6）。
        // 多实例默认按配置的负载均衡策略分摊；需要前缀缓存亲和时显式配置
        // model.services.<type>.sticky.enabled=true。
        return null;
    }

    /**
     * v2.9.7: 解析请求级标签 header X-JAiRouter-Tags
     * 格式: key=value,key2=value2;逗号分隔、容忍空格、键值等号分隔、空项/空值跳过
     *
     * @return 解析后的标签 Map;无 header 或解析为空返回 null
     */
    private Map<String, String> parseTagsHeader(final Map<String, String> headers) {
        if (headers == null) {
            return null;
        }
        // issue #1734：总闸关闭时不接受调用方标签，选路只看规则与服务配置
        final TagsHeaderProperties config = effectiveTagsHeaderProperties();
        if (!config.isEnabled()) {
            return null;
        }
        String headerValue = headers.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getKey().equalsIgnoreCase(TAGS_HEADER))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        // issue #1734：命名空间隔离 —— 调用方只能用带前缀的键，前缀在匹配前剥掉，
        // 内部维度（provider/model 等）因此不会出现在调用方可圈选的范围内
        final String prefix = normalizeTagsPrefix(config.getAllowedPrefix());
        Map<String, String> tags = new HashMap<>();
        for (String item : headerValue.split(",")) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String trimmed = item.trim();
            int eqIdx = trimmed.indexOf('=');
            if (eqIdx <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eqIdx).trim();
            String value = trimmed.substring(eqIdx + 1).trim();
            if (key.isEmpty() || value.isEmpty()) {
                continue;
            }
            if (!prefix.isEmpty()) {
                if (key.length() <= prefix.length()
                        || !key.regionMatches(true, 0, prefix, 0, prefix.length())) {
                    LOGGER.debug("忽略未带 [{}] 前缀的请求级标签键: {}", prefix, key);
                    continue;
                }
                key = key.substring(prefix.length());
                if (key.isEmpty()) {
                    continue;
                }
                if (isReservedTagKey(key)) {
                    LOGGER.debug("忽略与内部维度同名的请求级标签键: {}", key);
                    continue;
                }
            }
            tags.put(key, value);
        }
        return tags.isEmpty() ? null : tags;
    }

    /**
     * issue #1734：未注入配置时回落到默认值，使直接 new 出来的实例与线上装配后的行为一致。
     * 默认实例不可变（只读字段），因此可安全共享，避免每个请求都新建。
     */
    private TagsHeaderProperties effectiveTagsHeaderProperties() {
        return tagsHeaderProperties != null ? tagsHeaderProperties : DEFAULT_TAGS_HEADER_PROPERTIES;
    }

    /**
     * issue #1734：前缀归一化 —— 空串表示不做命名空间隔离。
     */
    private static String normalizeTagsPrefix(final String rawPrefix) {
        return rawPrefix == null ? "" : rawPrefix.trim();
    }

    /**
     * issue #1760：判断剥掉准入前缀后的键是否撞上内部维度（provider/model）。
     */
    private static boolean isReservedTagKey(final String key) {
        return RESERVED_TAG_KEYS.stream().anyMatch(reserved -> reserved.equalsIgnoreCase(key));
    }

    /**
     * v2.8.8: 将合并配置中带 rateLimit 的服务应用到运行时限流器
     * 仅处理含 rateLimit 段的配置(YAML 无覆盖的服务保持构造时初始化的限流器不变)
     */
    @SuppressWarnings("unchecked")
    private void applyPersistedRateLimits(final Map<String, Object> mergedConfig) {
        if (mergedConfig == null || !(mergedConfig.get("services") instanceof Map)) {
            return;
        }
        Map<String, Object> services = (Map<String, Object>) mergedConfig.get("services");
        for (Map.Entry<String, Object> entry : services.entrySet()) {
            ServiceType type = serviceTypeResolver.parseServiceType(entry.getKey());
            if (type == null || !(entry.getValue() instanceof Map)) {
                continue;
            }
            applyPersistedRateLimit(type, (Map<String, Object>) entry.getValue());
        }
    }

    /**
     * #1368：把合并配置顶层的全局限流参数应用到运行时限流器。
     *
     * <p>服务级配置走 {@link #applyPersistedRateLimits(Map)}，但全局限流段位于合并配置顶层
     * （{@code rateLimit}），不在 {@code services} 子树下 —— 缺这一步时 Web 上改「全局限流」只会
     * 回显成功，运行时限流器仍沿用启动时读到的 yml 值，必须重启才生效。</p>
     *
     * <p>配置项缺失时保持运行时限流器不动（不因一次无关刷新把已有的全局限流器清掉）。</p>
     *
     * @param mergedConfig 合并后的完整配置
     */
    private void applyPersistedGlobalRateLimit(final Map<String, Object> mergedConfig) {
        if (mergedConfig == null || !(mergedConfig.get("rateLimit") instanceof Map)) {
            return;
        }
        // 以回写后的 properties 为基底：持久化配置可能只含个别字段（例如只改 rate），
        // 直接用 new RateLimitConfig() 会把未给出的 enabled/capacity 冲成默认值。
        final ModelRouterProperties.RateLimitConfig globalRateLimit =
                originalProperties.getRateLimit() != null
                        ? originalProperties.getRateLimit()
                        : new ModelRouterProperties.RateLimitConfig();
        configConverterHelper.updateRateLimitConfig(
                globalRateLimit, (Map<String, Object>) mergedConfig.get("rateLimit"));
        rateLimitManager.updateGlobalRateLimiter(globalRateLimit);
    }

    /**
     * #707: 把单个服务配置里的 {@code rateLimit} 段应用到运行时限流器（无该段时保持原限流器）。
     */
    @SuppressWarnings("unchecked")
    private void applyPersistedRateLimit(final ServiceType type, final Map<String, Object> serviceConfigMap) {
        Object rateLimit = serviceConfigMap.get("rateLimit");
        if (rateLimit instanceof Map) {
            rateLimitManager.setRateLimiter(type, RateLimitConfig.fromMap((Map<String, Object>) rateLimit));
        }
        // #1457：单服务精确刷新此前只更新服务级限流器，实例级桶停在旧配置。
        // 这里按最新配置的实例列表逐项应用，并清掉已删除/已关闭实例的旧桶。
        final ModelRouterProperties.ServiceConfig serviceConfig =
                configConverterHelper.convertMapToServiceConfig(serviceConfigMap);
        if (serviceConfig != null) {
            rateLimitManager.applyInstanceRateLimits(type, serviceConfig.getInstances());
        }
        // #1459：缓存键已包含算法/容量/速率签名，但维度与开关不进签名，这里整体失效一次兜底。
        // 配置写入是低频运维动作，重建限流器的代价可接受。
        rateLimitManager.invalidateClientDimensionLimiters(type);
    }

    private void initializeManagers() {
        circuitBreakerManager.initialize(originalProperties);
        fallbackManager.initialize(originalProperties);
        LOGGER.debug("所有管理器初始化完成");
    }

    private void reinitializeLoadBalancers() {
        try {
            for (Map.Entry<String, ServiceRuntimeConfig> entry : serviceConfigCache.entrySet()) {
                ServiceType serviceType = serviceTypeResolver.parseServiceType(entry.getKey());
                if (serviceType != null && !entry.getValue().getInstances().isEmpty()
                        && !loadBalancerManager.reinitializeLoadBalancer(
                                serviceType, entry.getValue().getLoadBalanceConfig())) {
                    // #1461：不受支持的策略不替换运行时实例，保留启动时的策略
                    LOGGER.warn("服务 {} 的负载均衡策略无法应用，沿用当前策略", entry.getKey());
                }
            }
            LOGGER.debug("负载均衡器重新初始化完成");
        } catch (Exception e) {
            LOGGER.warn("重新初始化负载均衡器时发生错误: {}", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void updateOriginalPropertiesFromConfig(final Map<String, Object> mergedConfig) {
        if (mergedConfig == null || originalProperties == null) {
            return;
        }

        // #1368：全局限流配置也要回写 —— 只回写 services 时，updateGlobalRateLimiter
        // 永远只能看到启动时的 yml 值，Web 上改「全局限流」后即使重建限流器也拿不到新参数。
        // 以现有对象为基底做增量覆盖，避免持久化配置只含少数字段时把 yml 的其它值冲成默认值。
        if (mergedConfig.get("rateLimit") instanceof Map) {
            final ModelRouterProperties.RateLimitConfig globalRateLimit =
                    originalProperties.getRateLimit() != null
                            ? originalProperties.getRateLimit()
                            : new ModelRouterProperties.RateLimitConfig();
            configConverterHelper.updateRateLimitConfig(
                    globalRateLimit, (Map<String, Object>) mergedConfig.get("rateLimit"));
            originalProperties.setRateLimit(globalRateLimit);
        }

        // #1362：熔断配置同样要回写 —— 只回写 services 时，CircuitBreakerManager.applyConfig
        // 永远只能看到启动时的 yml 值，Web 上改「熔断阈值/超时/成功阈值」后即使重建熔断器也拿不到新参数。
        // 以现有对象为基底做增量覆盖，持久化配置只给部分字段时不把 yml 的其它值冲成默认值。
        if (mergedConfig.get("circuitBreaker") instanceof Map) {
            final ModelRouterProperties.CircuitBreakerConfig circuitBreaker =
                    originalProperties.getCircuitBreaker() != null
                            ? originalProperties.getCircuitBreaker()
                            : new ModelRouterProperties.CircuitBreakerConfig();
            configConverterHelper.updateCircuitBreakerConfig(
                    circuitBreaker, (Map<String, Object>) mergedConfig.get("circuitBreaker"));
            originalProperties.setCircuitBreaker(circuitBreaker);
        }

        if (!mergedConfig.containsKey("services")) {
            return;
        }

        Map<String, Object> servicesMap = (Map<String, Object>) mergedConfig.get("services");
        if (servicesMap == null || originalProperties == null) {
            return;
        }

        Map<String, ModelRouterProperties.ServiceConfig> services = new HashMap<>();
        for (Map.Entry<String, Object> entry : servicesMap.entrySet()) {
            Map<String, Object> serviceConfigMap = (Map<String, Object>) entry.getValue();
            ModelRouterProperties.ServiceConfig serviceConfig =
                    configConverterHelper.convertMapToServiceConfig(serviceConfigMap);
            services.put(entry.getKey(), serviceConfig);
        }

        originalProperties.setServices(services);
    }

    private void logCurrentConfiguration() {
        LOGGER.info("当前服务配置概览:");
        for (Map.Entry<String, ServiceRuntimeConfig> entry : serviceConfigCache.entrySet()) {
            String serviceKey = entry.getKey();
            ServiceRuntimeConfig config = entry.getValue();
            LOGGER.info("  服务 {}: {} 个实例, 适配器={}, 负载均衡={}",
                    serviceKey,
                    config.getInstances().size(),
                    config.getAdapter(),
                    config.getLoadBalanceConfig() != null ? config.getLoadBalanceConfig().getType() : "default");
        }
    }

    /**
     * #1238：从候选里剔除「生效 adapter 未注册」的实例.
     *
     * <p>不剔除的话，配置写错的实例会被正常选中，错误拖到转发阶段
     * {@code AdapterRegistry#getAdapter(serviceType, instance)} 才抛（客户端看到 5xx）。
     * 这里在选路前判定，把「配置问题」变成「跳过 + 可检索的告警」。</p>
     *
     * @param instances   候选实例
     * @param serviceType 服务类型
     * @param modelName   请求的模型名（用于日志与错误信息）
     * @return 过滤后的候选；没有发生过滤时返回入参本身
     * @throws ResponseStatusException 全部候选都因 adapter 未注册被剔除时（503 + 明确原因）
     */
    private List<ModelRouterProperties.ModelInstance> dropInstancesWithUnresolvableAdapter(
            final List<ModelRouterProperties.ModelInstance> instances,
            final ServiceType serviceType,
            final String modelName) {
        if (adapterRegistryProvider == null || instances == null || instances.isEmpty()) {
            return instances;
        }
        final AdapterRegistry adapterRegistry = adapterRegistryProvider.getIfAvailable();
        if (adapterRegistry == null) {
            return instances;
        }

        final List<ModelRouterProperties.ModelInstance> kept = new ArrayList<>(instances.size());
        final List<String> skipped = new ArrayList<>();
        for (final ModelRouterProperties.ModelInstance instance : instances) {
            final String adapterName = adapterRegistry.resolveAdapterName(serviceType, instance);
            if (adapterRegistry.isAdapterSupported(adapterName)) {
                kept.add(instance);
                continue;
            }
            skipped.add(instance.getName() + " → " + adapterName);
            recordUnresolvableAdapter(serviceType, adapterName);
        }
        if (skipped.isEmpty()) {
            return instances;
        }

        LOGGER.warn("跳过 {} 个生效 adapter 未注册的实例（service={}, model={}）：{}；"
                        + "已注册清单见 GET /api/config/adapter/list",
                skipped.size(), serviceType, modelName, String.join(", ", skipped));

        if (kept.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "No routable instances for model '" + modelName + "' in service type '" + serviceType
                            + "': their adapter is not registered (" + String.join(", ", skipped)
                            + "). 请核对 model.services 下的 adapter 配置，"
                            + "已注册清单见 GET /api/config/adapter/list");
        }
        return kept;
    }

    /**
     * #1238：adapter 不可解析的打点（供运维侧看趋势与告警）.
     *
     * @param serviceType 服务类型
     * @param adapterName 解析出但未注册的 adapter 名
     */
    private void recordUnresolvableAdapter(final ServiceType serviceType, final String adapterName) {
        final MeterRegistry registry = this.meterRegistry;
        if (registry == null) {
            return;
        }
        registry.counter("jairouter.routing.adapter.unresolvable",
                "service", serviceType.name().toLowerCase(),
                "adapter", adapterName).increment();
    }

    /**
     * 3.11-A2（#2053）：按能力标签过滤候选（保序）。
     *
     * <p>单实例多个能力时，只要任一能力 UNSUPPORTED（显式 false）或 UNKNOWN+DENY 即排除；
     * 排除计数每个实例只算一次，原因优先级 declared_false &gt; unknown &gt; adapter_unsupported。
     * 每个导致排除的「能力+原因」都打一次 excluded 指标。</p>
     *
     * <p>3.12-V4（#2094）：VISION 即使声明允许（或 UNKNOWN+ALLOW），仍要求实际生效的 adapter
     * 支持图片传输。规则指定了已注册的 TARGET_ADAPTER 时按规则目标判断，否则沿用实例级解析，
     * 与转发阶段选择 adapter 的回退口径保持一致。</p>
     */
    private CapabilityFilterOutcome filterByCapabilities(final List<ModelRouterProperties.ModelInstance> candidates,
                                                         final List<Capability> capabilities,
                                                         final ServiceType serviceType,
                                                         final RuleDecision ruleDecision) {
        final boolean denyUnknown = capabilityRoutingProperties != null
                && capabilityRoutingProperties.getUnknownPolicy() == CapabilityRoutingProperties.UnknownPolicy.DENY;
        final boolean needsVisionTransport = capabilities.contains(Capability.VISION);
        final List<ModelRouterProperties.ModelInstance> kept = new ArrayList<>(candidates.size());
        int declaredFalseExcluded = 0;
        int unknownExcluded = 0;
        int adapterUnsupportedExcluded = 0;
        int unknownEligible = 0;
        for (final ModelRouterProperties.ModelInstance instance : candidates) {
            final String instanceRef = instanceRef(instance);
            boolean declaredFalse = false;
            boolean unknownDenied = false;
            boolean unknownAllowed = false;
            boolean adapterUnsupported = false;
            for (final Capability capability : capabilities) {
                final CapabilitySupport support = capabilityMetadataResolver.resolve(
                        instance.getTags(), capability, instanceRef);
                if (support == CapabilitySupport.UNKNOWN) {
                    if (denyUnknown) {
                        unknownDenied = true;
                        recordCapabilityExcluded(capability, "unknown");
                        continue;
                    }
                    unknownAllowed = true;
                } else if (support != CapabilitySupport.SUPPORTED) {
                    declaredFalse = true;
                    recordCapabilityExcluded(capability, "declared_false");
                    continue;
                }
                if (needsVisionTransport && capability == Capability.VISION
                        && !supportsVisionTransport(instance, serviceType, ruleDecision)) {
                    adapterUnsupported = true;
                    recordCapabilityExcluded(Capability.VISION, "adapter_unsupported");
                }
            }
            if (declaredFalse) {
                declaredFalseExcluded++;
                continue;
            }
            if (unknownDenied) {
                unknownExcluded++;
                continue;
            }
            if (adapterUnsupported) {
                adapterUnsupportedExcluded++;
                continue;
            }
            if (unknownAllowed) {
                unknownEligible++;
            }
            kept.add(instance);
        }
        return new CapabilityFilterOutcome(kept, candidates.size(), declaredFalseExcluded, unknownExcluded,
                adapterUnsupportedExcluded, unknownEligible);
    }

    /**
     * 3.12-V4（#2094）：能力感知路由开关关闭（或未注入配置）时的图片传输门槛。
     *
     * <p>不做声明层 TOOLS/VISION 过滤，不记录能力指标；只按实际 adapter 传输能力筛掉无法承接
     * 图片请求的实例，保持「关闭声明路由也不能把图片发给不支持图片的适配器」的安全底线。</p>
     */
    private CapabilityFilterOutcome filterVisionTransportOnly(
            final List<ModelRouterProperties.ModelInstance> candidates,
            final ServiceType serviceType,
            final RuleDecision ruleDecision) {
        final List<ModelRouterProperties.ModelInstance> kept = new ArrayList<>(candidates.size());
        int adapterUnsupportedExcluded = 0;
        for (final ModelRouterProperties.ModelInstance instance : candidates) {
            if (supportsVisionTransport(instance, serviceType, ruleDecision)) {
                kept.add(instance);
            } else {
                adapterUnsupportedExcluded++;
            }
        }
        return new CapabilityFilterOutcome(kept, candidates.size(), 0, 0, adapterUnsupportedExcluded, 0);
    }

    /**
     * 判断单个实例转发图片时的实际 adapter 是否具备传输能力（#2094）。
     *
     * <p>规则指定且已注册的 TARGET_ADAPTER 优先；否则按实例解析。没有注册表或查不到能力
     * 一律 fail-closed，不能把未知传输能力当作支持。</p>
     */
    private boolean supportsVisionTransport(final ModelRouterProperties.ModelInstance instance,
                                            final ServiceType serviceType,
                                            final RuleDecision ruleDecision) {
        if (instance == null || adapterRegistryProvider == null) {
            return false;
        }
        final AdapterRegistry adapterRegistry = adapterRegistryProvider.getIfAvailable();
        if (adapterRegistry == null) {
            return false;
        }
        String adapterName = ruleDecision != null ? ruleDecision.getTargetAdapterName() : null;
        if (adapterName == null || adapterName.isBlank() || !adapterRegistry.isAdapterSupported(adapterName)) {
            adapterName = adapterRegistry.resolveAdapterName(serviceType, instance);
        }
        final AdapterCapabilities capabilities = adapterRegistry.getAdapterCapabilities(adapterName);
        return capabilities != null && capabilities.isSupportVisionInput();
    }

    /** 3.11-A2：去 null、去重并按枚举名排序，保证日志与指标顺序确定。 */
    private static List<Capability> orderedCapabilities(final Set<Capability> requiredCapabilities) {
        if (requiredCapabilities == null || requiredCapabilities.isEmpty()) {
            return Collections.emptyList();
        }
        final List<Capability> ordered = new ArrayList<>(requiredCapabilities.size());
        for (final Capability capability : requiredCapabilities) {
            if (capability != null && !ordered.contains(capability)) {
                ordered.add(capability);
            }
        }
        ordered.sort(Comparator.comparing(Capability::name));
        return ordered;
    }

    private static List<String> canonicalCapabilityNames(final List<Capability> capabilities) {
        return capabilities.stream().map(ModelServiceRegistry::canonicalCapabilityName).collect(Collectors.toList());
    }

    private static String canonicalCapabilityName(final Capability capability) {
        return capability == null ? "none" : capability.name().toLowerCase(Locale.ROOT);
    }

    /** 3.11-A2：用于日志的实例标识；与能力标签解析器告警的引用保持一致。 */
    private static String instanceRef(final ModelRouterProperties.ModelInstance instance) {
        if (instance == null) {
            return "<unknown>";
        }
        if (instance.getInstanceId() != null && !instance.getInstanceId().isBlank()) {
            return instance.getInstanceId();
        }
        if (instance.getName() != null && !instance.getName().isBlank()) {
            return instance.getName();
        }
        return instance.getId() != null && !instance.getId().isBlank() ? instance.getId() : "<unknown>";
    }

    private static String capabilityNoCandidateMessage(final String modelName,
                                                       final List<String> capabilityNames,
                                                       final CapabilityFilterOutcome outcome) {
        final int metadataExcluded = outcome.excludedTotal();
        final int transportExcluded = outcome.adapterUnsupportedExcluded();
        final StringBuilder message = new StringBuilder("No available instances supporting required capabilities ")
                .append(capabilityNames).append(" for model '").append(modelName).append("' ");
        if (metadataExcluded > 0 || transportExcluded == 0) {
            message.append("(excluded by capability metadata: ").append(metadataExcluded)
                    .append(" [declared_false=").append(outcome.declaredFalseExcluded())
                    .append(", unknown=").append(outcome.unknownExcluded()).append("]");
            if (transportExcluded > 0) {
                message.append("; ");
            }
        } else {
            message.append("(");
        }
        if (transportExcluded > 0) {
            message.append("excluded by adapter transport: ").append(transportExcluded);
        }
        return message.append(")").toString();
    }

    private String capabilityMetricPrefix() {
        if (monitoringProperties == null) {
            return "jairouter_";
        }
        final String prefix = monitoringProperties.getPrefix();
        return prefix == null || prefix.isEmpty() ? "" : prefix + "_";
    }

    private void recordCapabilityRequest(final Capability capability, final String outcome) {
        final MeterRegistry registry = this.meterRegistry;
        if (registry == null) {
            return;
        }
        registry.counter(capabilityMetricPrefix() + "routing_capability_requests_total",
                "capability", canonicalCapabilityName(capability),
                "outcome", outcome).increment();
    }

    private void recordCapabilityExcluded(final Capability capability, final String reason) {
        final MeterRegistry registry = this.meterRegistry;
        if (registry == null) {
            return;
        }
        registry.counter(capabilityMetricPrefix() + "routing_capability_excluded_total",
                "capability", canonicalCapabilityName(capability),
                "reason", reason).increment();
    }

    private void recordCapabilityNoCandidate(final Capability capability) {
        final MeterRegistry registry = this.meterRegistry;
        if (registry == null) {
            return;
        }
        registry.counter(capabilityMetricPrefix() + "routing_capability_no_candidate_total",
                "capability", canonicalCapabilityName(capability)).increment();
    }

    /** 3.11-A2：单次能力过滤的结果统计。 */
    private record CapabilityFilterOutcome(List<ModelRouterProperties.ModelInstance> kept,
                                           int candidatesBefore,
                                           int declaredFalseExcluded,
                                           int unknownExcluded,
                                           int adapterUnsupportedExcluded,
                                           int unknownEligible) {
        int excludedTotal() {
            return declaredFalseExcluded + unknownExcluded;
        }
    }

    /**
     * 获取实际的负载均衡策略名称
     * 如果 LoadBalancer 被 LoadBalancerTracingWrapper 包装，则获取被包装的实际策略名
     *
     * @param loadBalancer 负载均衡器实例
     * @return 实际的策略名称
     */
    private String getActualStrategyName(final LoadBalancer loadBalancer) {
        if (loadBalancer == null) {
            return "Unknown";
        }

        // 检查是否是 TracingWrapper
        if (loadBalancer instanceof LoadBalancerTracingWrapper wrapper) {
            LoadBalancer delegate = wrapper.getDelegate();
            if (delegate != null) {
                return delegate.getClass().getSimpleName();
            }
        }

        return loadBalancer.getClass().getSimpleName();
    }
}
