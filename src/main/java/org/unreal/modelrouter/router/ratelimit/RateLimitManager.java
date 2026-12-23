package org.unreal.modelrouter.router.ratelimit;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeNames;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.loadbalancer.AffinityContextHolder;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.ratelimit.impl.RedisSlidingWindowRateLimiter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 统一限流管理器
 * 支持：实例级 > 服务级 > 全局级 三层限流
 * 使用 ComponentFactory 创建限流器，彻底消除递归问题
 *
 * v2.7.10 优化：使用 Caffeine 缓存替代 ConcurrentHashMap 存储客户端 IP 限流器
 */
@Component
public class RateLimitManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(RateLimitManager.class);

    private final ComponentFactory componentFactory;
    private final ServiceTypeResolver serviceTypeResolver;
    private final ConfigConverterHelper configConverterHelper;
    private final ModelRouterProperties properties;

    /* ---------------- 三级限流器 ---------------- */
    private volatile RateLimiter globalLimiter;                     // 全局
    // #121: 服务级限流器与 instanceLimiters/ruleLimiters 一致使用 ConcurrentHashMap，
    // 配置重载时通过 volatile 引用整体替换，避免 EnumMap 在读路径上的并发修改风险
    private volatile Map<ModelServiceRegistry.ServiceType, RateLimiter> serviceLimiters =
            new ConcurrentHashMap<>();                               // 服务级
    private final Map<String, RateLimiter> instanceLimiters =
            new ConcurrentHashMap<>();                               // 实例级
    private final Map<String, RateLimiter> ruleLimiters =
            new ConcurrentHashMap<>();                               // v2.8.8: 规则级(按 ruleId keyed)
    // issue #1380: 已对非法限流配置告警过的 configKey（每 key 只 warn 一次，防刷屏）
    private final Set<String> warnedInvalidConfigKeys = ConcurrentHashMap.newKeySet();

    // v2.7.10: 使用 Caffeine 缓存替代 ConcurrentHashMap，解决内存泄漏风险
    // #1267：容量与过期时间改为可配置，构造推迟到 @PostConstruct（此时 @Value 已注入）
    @Value("${jairouter.ratelimit.client-ip-cache.max-size:10000}")
    private int clientIpCacheMaxSize = 10000;

    @Value("${jairouter.ratelimit.client-ip-cache.expire-minutes:30}")
    private int clientIpCacheExpireMinutes = 30;

    private ClientIpRateLimiterCache clientIpRateLimiterCache;

    /** 跨副本限流的 Redis key 前缀（#161） */
    private static final String REDIS_KEY_PREFIX = "jairouter:ratelimit:";

    /** 分布式限流的 Redis 模板；未配置 Redis 时为空，自动退回本地实现 */
    @Autowired
    private ObjectProvider<ReactiveRedisTemplate<String, String>> reactiveRedisTemplateProvider;

    /** 是否启用跨副本限流（#161）；默认关闭，行为与引入前一致 */
    @Value("${jairouter.ratelimit.distributed.enabled:false}")
    private boolean distributedRateLimitEnabled;

    /** 分布式限流的单次 Redis 调用超时（ms）：超时按 fail-open 放行 */
    @Value("${jairouter.ratelimit.distributed.timeout-ms:50}")
    private long distributedRateLimitTimeoutMs;

    /** 分布式限流 Redis 故障时是否拒绝（#1653 第 2 条）；默认 false = 维持 fail-open */
    @Value("${jairouter.ratelimit.distributed.fail-closed-on-store-error:false}")
    private boolean distributedRateLimitFailClosedOnStoreError;

    public RateLimitManager(final ComponentFactory componentFactory,
                            final ServiceTypeResolver serviceTypeResolver,
                            final ConfigConverterHelper configConverterHelper,
                            final ModelRouterProperties properties) {
        this.componentFactory = componentFactory;
        this.serviceTypeResolver = serviceTypeResolver;
        this.configConverterHelper = configConverterHelper;
        this.properties = properties;
        initializeRateLimiters();
    }

    /**
     * v3.8.6（issue #1114）：分布式开关打开时，用 Redis 实现重建四级限流器。
     *
     * <p>为什么要单独一步：{@code distributedRateLimitEnabled} 与 {@code reactiveRedisTemplateProvider}
     * 由 {@code @Value} / {@code @Autowired} 注入，而 {@link #initializeRateLimiters()} 在构造器里
     * 就跑完了 —— 那一刻开关还是默认的 {@code false}、模板还是 {@code null}。所以构造期创建的必然是
     * 本地实现，注入完成后要覆盖一次。</p>
     *
     * <p>客户端维度不受影响：那一路是惰性求值（{@code clientIpRateLimiterCache} 的 loader），
     * 创建时机已在注入之后。</p>
     */
    /**
     * 注入完成后的一次性初始化（#1641）。
     *
     * <p>JSR-250 规定一个类只应有一个生命周期方法；此前 {@code initClientIpCache} 与
     * {@code reinitializeDistributedLimiters} 各挂一个 {@code @PostConstruct}，
     * 「谁先执行」没有契约。现在合并为一个入口：先建客户端维度缓存，再按
     * {@code distributedRateLimitEnabled} 重建分布式限流器。两个方法保留包级可见，
     * 供测试直接驱动。</p>
     */
    @PostConstruct
    void initializeAfterInjection() {
        initClientIpCache();
        reinitializeDistributedLimiters();
    }

    void initClientIpCache() {
        this.clientIpRateLimiterCache =
                new ClientIpRateLimiterCache(clientIpCacheMaxSize, clientIpCacheExpireMinutes);
    }

    void reinitializeDistributedLimiters() {
        if (!distributedRateLimitEnabled) {
            return;
        }
        if (reactiveRedisTemplateProvider == null
                || reactiveRedisTemplateProvider.getIfAvailable() == null) {
            LOGGER.warn("jairouter.ratelimit.distributed.enabled=true 但没有可用的 Redis 模板，"
                    + "全局/服务/实例/规则四级限流器保持本地实现（放行量将随副本数放大）");
            return;
        }
        initializeRateLimiters();
        LOGGER.info("分布式限流已启用：全局/服务/实例/规则四级限流器改用 Redis 滑动窗口");
    }

    /* ===================== 初始化 ===================== */

    /**
     * 按当前配置重建限流器（issue #1379：重建必须与配置对账，已关闭的旧限流器要清掉）。
     *
     * <p>此前 disabled 分支只是跳过创建 / 直接 return，之前创建的限流器仍留在
     * {@link #globalLimiter} 与各 map 里被后续判定与状态查询读到 —— 配置里关掉限流等于没关。</p>
     */
    void initializeRateLimiters() {
        LOGGER.info("Initializing rate limiters");

        if (properties.getServices() == null) {
            // #1379: 配置整体移除后旧限流器不得残留
            clearAllRateLimiters();
            LOGGER.info("No services configured, stale limiters cleared");
            return;
        }

        /* 全局 */
        ModelRouterProperties.RateLimitConfig globalCfg = properties.getRateLimit();
        if (globalCfg != null && Boolean.TRUE.equals(globalCfg.getEnabled())) {
            globalLimiter = createScopedLimiter(globalCfg, "global");
            LOGGER.info("Global limiter initialized");
        } else if (globalLimiter != null) {
            // #1379: 关闭限流后旧的全局限流器必须清空
            globalLimiter = null;
            LOGGER.info("Global limiter cleared (rate limiting disabled)");
        }

        int svcCnt = 0, instCnt = 0;

        /* #824: 服务级限流桶按服务类型共享，未开启 client-ip-enable 时就是该服务的全局上限 */
        final List<String> sharedBucketServices = new ArrayList<>();
        /* #1379: 本次配置仍启用的服务/实例 key，重建后据此清掉已关闭的旧条目 */
        final Set<ModelServiceRegistry.ServiceType> activeServiceKeys = new HashSet<>();
        final Set<String> activeInstanceKeys = new HashSet<>();

        /* 服务级 & 实例级 */
        for (var entry : properties.getServices().entrySet()) {
            String serviceKey = entry.getKey();
            ModelRouterProperties.ServiceConfig svcCfg = entry.getValue();

            ModelServiceRegistry.ServiceType type = serviceTypeResolver.parseServiceType(serviceKey);
            if (type == null) {
                LOGGER.warn("Unknown service type: {}", serviceKey);
                continue;
            }

            /* 服务级 */
            if (svcCfg.getRateLimit() != null && Boolean.TRUE.equals(svcCfg.getRateLimit().getEnabled())) {
                serviceLimiters.put(type, createScopedLimiter(
                        configConverterHelper.convertRateLimitConfig(svcCfg.getRateLimit()),
                        "service:" + type.name().toLowerCase()));
                activeServiceKeys.add(type);
                svcCnt++;
                if (!Boolean.TRUE.equals(svcCfg.getRateLimit().getClientIpEnable())) {
                    sharedBucketServices.add(serviceKey);
                }
            }

            /* 实例级 */
            if (svcCfg.getInstances() != null) {
                for (var inst : svcCfg.getInstances()) {
                    if (inst.getRateLimit() != null && Boolean.TRUE.equals(inst.getRateLimit().getEnabled())) {
                        final String instanceKey = generateInstanceKey(type, inst);
                        instanceLimiters.put(instanceKey,
                                createScopedLimiter(inst.getRateLimit(), "instance:" + instanceKey));
                        activeInstanceKeys.add(instanceKey);
                        instCnt++;
                    }
                }
            }
        }

        // #1379: 配置里已关闭或已删除的服务/实例，旧限流器一并清掉
        final Map<ModelServiceRegistry.ServiceType, RateLimiter> reconciled =
                new ConcurrentHashMap<>(serviceLimiters);
        final boolean staleServiceRemoved = reconciled.keySet().removeIf(k -> !activeServiceKeys.contains(k));
        serviceLimiters = reconciled;
        final boolean staleInstanceRemoved =
                instanceLimiters.keySet().removeIf(k -> !activeInstanceKeys.contains(k));
        if (staleServiceRemoved || staleInstanceRemoved) {
            LOGGER.info("Stale rate limiters cleared (disabled or removed in current config)");
        }

        LOGGER.info("Initialization complete. Service: {}, Instance: {}", svcCnt, instCnt);

        sharedBucketWarning(sharedBucketServices).ifPresent(LOGGER::warn);
    }

    /** #1379: 配置整体移除时清空全部本地限流器状态。 */
    private void clearAllRateLimiters() {
        globalLimiter = null;
        serviceLimiters = new ConcurrentHashMap<>();
        instanceLimiters.clear();
    }

    /* ===================== 优先级限流 ===================== */

    /**
     * 按优先级执行限流：实例 > 服务 > 全局 > 客户端IP
     * @param context 限流上下文
     * @return 是否通过限流检查
     */
    public boolean tryAcquireWithPriority(final RateLimitContext context) {
        /* 1. 实例级 */
        if (!tryAcquireInstance(context)) {
            LOGGER.warn("Instance limit denied");
            return false;
        }

        /* 2. 服务级 */
        if (!tryAcquire(context)) {
            LOGGER.warn("Service limit denied");
            return false;
        }

        /* 3. 全局级 */
        if (globalLimiter != null && !globalLimiter.tryAcquire(context)) {
            LOGGER.warn("Global limit denied");
            return false;
        }

        /* 4. 客户端IP级 */
        if (!tryAcquireClientIp(context)) {
            LOGGER.warn("Client IP limit denied for IP: {}", context.getClientIp());
            return false;
        }

        LOGGER.debug("All levels passed");
        return true;
    }

    /**
     * 服务级限流桶的共享语义说明（#824）。
     *
     * <p>服务级限流器按「服务类型」取桶（{@code serviceLimiters}），因此未开启
     * {@code rate-limit.client-ip-enable} 时，配置里的 {@code capacity}/{@code rate}
     * 就是该服务的**全局**吞吐上限：同一服务下的所有客户端共用同一个令牌桶，
     * 一方打满后其余调用方一并被拒（429）。这与「每个调用方各自限流」是两种不同语义，
     * 默认配置下极易误判，故在启动时显式说明。
     *
     * @param services 未开启客户端维度限流的服务名列表
     * @return 需要打印的提示；列表为空时返回 {@link Optional#empty()}
     */
    static Optional<String> sharedBucketWarning(final List<String> services) {
        if (services == null || services.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("服务级限流桶按服务类型共享（这些服务未开启 rate-limit.client-ip-enable）："
                + String.join(", ", services)
                + " —— 其 capacity/rate 是该服务的全局上限，所有客户端共用同一配额；"
                + "需要按调用方公平分配时，请为对应服务设置 rate-limit.client-ip-enable: true"
                + "（或配置键维度 key-dimension）。");
    }

    /* ---------------- 单一级别限流 ---------------- */

    /**
     * 尝试获取全局限流令牌（issue #1368）。
     *
     * <p>此前 {@link #globalLimiter} 只被 {@link #tryAcquireWithPriority} 引用，而该方法全仓
     * 只有测试调用 —— 生产请求从不经过它，配置、启动日志与监控回显的全局桶实际从未生效。
     * 此方法是生产链路里全局桶的唯一判定入口，语义与 {@link #tryAcquire} 一致：
     * 上下文为空或全局桶未启用（未配置 / {@code enabled=false}）时放行。</p>
     *
     * @param context 限流上下文
     * @return 是否通过限流检查
     */
    /**
     * 全局限流桶是否已装配。
     *
     * <p>调用方据此跳过判定：桶未装配时不应把「没有判定」当成「拒绝」，
     * 这在既有单测里尤其重要——{@code RateLimitManager} 常被 mock，未 stub 的
     * {@code tryAcquireGlobal} 会返回 false，若直接取反就成了「全部拒绝」。</p>
     */
    public boolean isGlobalLimiterEnabled() {
        return this.globalLimiter != null;
    }

    public boolean tryAcquireGlobal(final RateLimitContext context) {
        if (context == null) {
            return true;
        }
        final RateLimiter limiter = globalLimiter;
        return limiter == null || limiter.tryAcquire(context);
    }

    /**
     * 尝试获取服务级限流令牌
     * @param context 限流上下文
     * @return 是否获取成功
     */
    public boolean tryAcquire(final RateLimitContext context) {
        if (context == null) {
            return true;
        }
        RateLimiter limiter = serviceLimiters.get(context.getServiceType());
        return limiter == null || limiter.tryAcquire(context);
    }

    /**
     * v2.9.10: handler 层服务级限流预扣（缓存命中提前短路场景）.
     *
     * <p>内部仅按 serviceType 取服务级限流桶（与 tryAcquire 语义一致），
     * modelName 仅用于指标 tag。handler 在缓存读前调用此方法实现恰一次预扣，
     * selectInstance 内部通过 {@link ServiceRateLimitHolder} 跳过重复扣减。
     *
     * @param serviceType 服务类型
     * @param clientIp 客户端 IP
     * @param modelName 模型名称（仅指标 tag）
     * @return true=通过限流检查；false=超限
     */
    public boolean tryAcquireService(final ModelServiceRegistry.ServiceType serviceType,
                                     final String clientIp,
                                     final String modelName) {
        return tryAcquire(new RateLimitContext(serviceType, modelName, clientIp, 1, null, null));
    }

    /**
     * 尝试获取实例级限流令牌
     * @param context 限流上下文
     * @return 是否获取成功
     */
    public boolean tryAcquireInstance(final RateLimitContext context) {
        if (context == null || !context.hasInstanceInfo()) {
            return true;
        }
        String key = generateInstanceKey(context.getServiceType(), context.getInstanceId(), context.getInstanceUrl());
        RateLimiter limiter = instanceLimiters.get(key);
        return limiter == null || limiter.tryAcquire(context);
    }

    /**
     * v2.8.8: 尝试获取规则级限流令牌(按 ruleId keyed,限流器按规则动作参数惰性创建)
     * 配置无效/禁用时不限流;删除规则须调 removeRuleRateLimiter 防泄漏
     * @param ruleId 规则 ID
     * @param cfg 规则限流配置
     * @param context 限流上下文
     * @return 是否通过限流检查
     */
    public boolean tryAcquireRule(final String ruleId, final RateLimitConfig cfg, final RateLimitContext context) {
        if (ruleId == null || cfg == null || !cfg.isEnabled()) {
            return true;
        }
        if (!cfg.isValid()) {
            // issue #1380: 非法配置不阻断业务（放行），但每个 configKey 只告警一次
            warnInvalidConfigOnce(ruleId, cfg);
            return true;
        }
        RateLimiter limiter = ruleLimiters.computeIfAbsent(ruleId,
                k -> createScopedLimiter(cfg, "rule:" + ruleId));
        return limiter.tryAcquire(context);
    }

    /**
     * issue #1380: 非法限流配置按不限流放行时点名告警，每个 configKey 只 warn 一次
     * （并发去重，防止配置错误在每条请求上刷屏）。
     */
    private void warnInvalidConfigOnce(final String ruleId, final RateLimitConfig cfg) {
        final String configKey = (cfg.getKey() == null || cfg.getKey().isBlank()) ? ruleId : cfg.getKey();
        if (warnedInvalidConfigKeys.add(configKey)) {
            LOGGER.warn("规则限流配置非法，按不限流放行（configKey={}，非法字段={}，config={}）",
                    configKey, cfg.firstInvalidField(), cfg);
        }
    }

    /**
     * v2.8.8: 移除规则级限流器(规则删除/动作变更时调用,防泄漏)
     * @param ruleId 规则 ID
     */
    public void removeRuleRateLimiter(final String ruleId) {
        if (ruleId == null) {
            return;
        }
        ruleLimiters.remove(ruleId);
        LOGGER.info("Rule limiter removed for {}", ruleId);
    }

    /**
     * 客户端IP限流检查
     *
     * v2.7.10 优化：使用 Caffeine 缓存，自动过期清理，解决内存泄漏风险
     * @param context 限流上下文
     * @return 是否通过限流检查
     */
    public boolean tryAcquireClientIp(final RateLimitContext context) {
        if (context == null) {
            return true;
        }

        final ModelServiceRegistry.ServiceType serviceType = context.getServiceType();

        // 服务级配置优先，其次全局配置（两者的 clientIpEnable 都表示「按客户端维度限流」）
        ModelRouterProperties.ServiceConfig serviceConfig = getServiceConfig(serviceType);
        ModelRouterProperties.RateLimitConfig effectiveConfig = null;
        if (serviceConfig != null
                && serviceConfig.getRateLimit() != null
                && Boolean.TRUE.equals(serviceConfig.getRateLimit().getClientIpEnable())) {
            effectiveConfig = serviceConfig.getRateLimit();
        } else {
            ModelRouterProperties.RateLimitConfig globalRateLimit = properties.getRateLimit();
            if (globalRateLimit != null && Boolean.TRUE.equals(globalRateLimit.getClientIpEnable())) {
                effectiveConfig = globalRateLimit;
            }
        }
        if (effectiveConfig == null) {
            return true; // 未启用客户端维度限流
        }

        // #161: 键维度可配置。集群 + 无反代场景下 clientIp 取到的是节点 IP，
        // 按 IP 计数等于按垃圾数据计数，此时应改用 api-key / tenant 维度。
        final RateLimitKeyDimension dimension =
                RateLimitKeyDimension.parse(effectiveConfig.getKeyDimension());
        final RateLimitKeyResolver.Resolution resolution = RateLimitKeyResolver.resolve(
                dimension, context.getClientIp(), AffinityContextHolder.apiKeyId());

        if (!resolution.available()) {
            // 维度值与回退值都缺失：无法确定限流对象，放行但显式告警（不静默）
            LOGGER.warn("限流键维度 [{}] 无法确定限流对象（clientIp 与 apiKeyId 均为空），本次请求跳过该级限流",
                    dimension.configValue());
            return true;
        }
        if (resolution.unexpectedFallback()) {
            LOGGER.warn("限流键维度为 [{}] 但请求未携带 API Key，已回退到客户端 IP 维度——"
                            + "集群 + 无反代场景下该回退会把不同客户端合并计数，请确认维度配置与实际流量匹配",
                    dimension.configValue());
        } else if (resolution.usedFallback()) {
            LOGGER.debug("限流键维度 [{}] 回退到客户端 IP（租户维度的预期行为）",
                    dimension.configValue());
        }

        final ModelRouterProperties.RateLimitConfig config = effectiveConfig;
        RateLimiter limiter = clientIpRateLimiterCache.get(serviceType, dimension, resolution.key(),
                clientDimensionSignature(config),
                cacheKey -> createClientDimensionLimiter(config, cacheKey));
        return limiter == null || limiter.tryAcquire(context);
    }

    /**
     * 客户端维度限流器缓存的参数签名（#1459）。
     *
     * <p>缓存键带签名后，控制台修改限流算法/容量/速率会让后续请求命中新键并重建限流器，
     * 不必等 Caffeine 的 {@code expireAfterAccess}（默认 30 分钟）自然过期。</p>
     */
    private static String clientDimensionSignature(final ModelRouterProperties.RateLimitConfig config) {
        if (config == null) {
            return "";
        }
        return String.valueOf(config.getAlgorithm()) + "|"
                + String.valueOf(config.getCapacity()) + "|"
                + String.valueOf(config.getRate());
    }

    /**
     * 让客户端维度限流器缓存整体失效（#1459）。
     *
     * <p>配置刷新后调用，保证维度切换（client-ip ↔ api-key ↔ tenant）等不体现在签名里的
     * 变化也能立即生效。缓存本身有 30 分钟访问过期兜底，所以这里是「更及时」而非「必须」。</p>
     */
    public void invalidateClientDimensionLimiters(final ModelServiceRegistry.ServiceType serviceType) {
        clientIpRateLimiterCache.invalidateByServiceType(serviceType);
    }

    /**
     * 创建客户端维度限流器：按开关选择本地实现或跨副本实现（#161）。
     *
     * <p>跨副本实现把窗口状态放到 Redis，各副本共享同一份计数（放行量等于配置值，而不是
     * 配置值 × 副本数）；本地实现仍是每副本一份。Redis 未配置或开关关闭时退回本地实现，
     * 行为与引入前完全一致。</p>
     *
     * @param config   生效的限流配置
     * @param cacheKey 本副本内的限流器缓存键，同时作为 Redis key 的后缀
     * @return 限流器
     */
    private RateLimiter createClientDimensionLimiter(final ModelRouterProperties.RateLimitConfig config,
                                                     final String cacheKey) {
        final RateLimitConfig converted = configConverterHelper.convertRateLimitConfig(config);
        if (distributedRateLimitEnabled) {
            final ReactiveRedisTemplate<String, String> redisTemplate =
                    reactiveRedisTemplateProvider.getIfAvailable();
            if (redisTemplate != null) {
                return new RedisSlidingWindowRateLimiter(converted, REDIS_KEY_PREFIX + cacheKey,
                        redisTemplate, Duration.ofMillis(distributedRateLimitTimeoutMs),
                        distributedRateLimitFailClosedOnStoreError);
            }
            LOGGER.warn("jairouter.ratelimit.distributed.enabled=true 但没有可用的 Redis 模板，"
                    + "该维度退回本地限流（放行量将随副本数放大）");
        }
        return componentFactory.createScopedRateLimiter(converted);
    }

    /**
     * v3.8.6（issue #1114）：全局 / 服务 / 实例 / 规则四级限流器也跟随分布式开关。
     *
     * <p>此前只有客户端维度与终端用户维度接上了 Redis，其余四级在大 `jairouter.ratelimit.distributed.enabled`
     * 打开后仍是每副本一份 —— 三副本部署时服务级上限实际是配置值的 3 倍。这里统一走同一套判定。</p>
     *
     * <p>语义差异：{@link RedisSlidingWindowRateLimiter} 用「每秒滑动窗口内最多 rate 次」，
     * 不保留本地 token-bucket 的 {@code capacity} 初始突发额度。开分布式后突发被抹平、上限变准，
     * 这是有意的取舍（否则多副本下无法给出可预期的全局上限）。</p>
     *
     * @param config   生效的限流配置（属性侧）
     * @param cacheKey 区分各级限流器的标识，同时作为 Redis key 的一段
     * @return 限流器；配置为空时返回 null
     */
    private RateLimiter createScopedLimiter(final ModelRouterProperties.RateLimitConfig config,
                                            final String cacheKey) {
        if (config == null) {
            return null;
        }
        return createScopedLimiter(convert(config), cacheKey);
    }

    /**
     * v3.8.6（issue #1114）：同上，入参是已转换的限流配置（规则级走这条）。
     */
    private RateLimiter createScopedLimiter(final RateLimitConfig converted, final String cacheKey) {
        if (converted == null) {
            return null;
        }
        if (distributedRateLimitEnabled) {
            final ReactiveRedisTemplate<String, String> redisTemplate =
                    reactiveRedisTemplateProvider.getIfAvailable();
            if (redisTemplate != null) {
                return new RedisSlidingWindowRateLimiter(converted,
                        REDIS_KEY_PREFIX + "scoped:" + cacheKey,
                        redisTemplate, Duration.ofMillis(distributedRateLimitTimeoutMs),
                        distributedRateLimitFailClosedOnStoreError);
            }
            LOGGER.warn("jairouter.ratelimit.distributed.enabled=true 但没有可用的 Redis 模板，"
                    + "限流器 {} 退回本地（放行量将随副本数放大）", cacheKey);
        }
        return componentFactory.createScopedRateLimiter(converted);
    }

    /**
     * v2.7.10: 获取客户端 IP 限流器缓存统计信息
     */
    public ClientIpRateLimiterCache.CacheStats getClientIpCacheStats() {
        return clientIpRateLimiterCache.getStats();
    }

    /**
     * v2.7.10: 清理不活跃的客户端 IP 限流器
     * Caffeine 缓存会自动过期，此方法为兼容性保留
     */
    public void cleanupInactiveClientIpLimiters() {
        // Caffeine cache auto-expires entries, no manual cleanup needed
        ClientIpRateLimiterCache.CacheStats stats = clientIpRateLimiterCache.getStats();
        LOGGER.debug("Client IP limiter cache stats: size={}, evictions={}", 
                stats.getSize(), stats.getEvictionCount());
    }

    private ModelRouterProperties.ServiceConfig getServiceConfig(final ModelServiceRegistry.ServiceType serviceType) {
        if (properties.getServices() == null) {
            return null;
        }

        // #1458：配置键可能是驼峰（services.yml 的 imgGen）也可能是连字符小写（img-gen）。
        // 先按枚举名精确取（覆盖 imgGen），再交给统一的别名解析兜底，避免读取侧与写入侧判定不一致。
        ModelRouterProperties.ServiceConfig direct = properties.getServices().get(serviceType.name());
        if (direct != null) {
            return direct;
        }
        final String configuredKey = ServiceTypeNames.findConfigKey(
                properties.getServices().keySet(), serviceType);
        return configuredKey == null ? null : properties.getServices().get(configuredKey);
    }

    /* ===================== 动态管理 ===================== */

    /**
     * 更新全局限流器配置
     * @param cfg 限流配置
     */
    public void updateGlobalRateLimiter(final ModelRouterProperties.RateLimitConfig cfg) {
        if (cfg == null || !Boolean.TRUE.equals(cfg.getEnabled())) {
            globalLimiter = null;
            LOGGER.info("Global limiter removed");
            return;
        }
        globalLimiter = createScopedLimiter(cfg, "global");
        LOGGER.info("Global limiter updated");
    }

    /**
     * 设置服务级限流器
     * @param type 服务类型
     * @param cfg 限流配置
     */
    public void setRateLimiter(final ModelServiceRegistry.ServiceType type, final RateLimitConfig cfg) {
        if (cfg == null || !cfg.isEnabled()) {
            serviceLimiters.remove(type);
            LOGGER.info("Service limiter removed for {}", type);
            return;
        }
        final String invalidField = RateLimitValidation.firstInvalidField(cfg);
        if (invalidField != null) {
            // #2022: 防御性校验，非法配置不覆盖已有运行时限流器。
            LOGGER.warn("Ignoring invalid service rate limit config for {}: invalid {}",
                    type, invalidField);
            return;
        }
        serviceLimiters.put(type, createScopedLimiter(cfg, "service:" + type.name().toLowerCase()));
        LOGGER.info("Service limiter set for {}", type);
    }

    /**
     * 设置实例级限流器
     * @param type 服务类型
     * @param instance 模型实例
     * @param cfg 限流配置
     */
    public void setInstanceRateLimiter(final ModelServiceRegistry.ServiceType type,
                                       final ModelRouterProperties.ModelInstance instance,
                                       final ModelRouterProperties.RateLimitConfig cfg) {
        String key = generateInstanceKey(type, instance);
        if (cfg == null || !Boolean.TRUE.equals(cfg.getEnabled())) {
            instanceLimiters.remove(key);
            LOGGER.info("Instance limiter removed for {}", key);
            return;
        }
        instanceLimiters.put(key, createScopedLimiter(cfg, "instance:" + key));
        LOGGER.info("Instance limiter set for {}", key);
    }

    /**
     * 应用单个服务的实例级限流配置（#1457）。
     *
     * <p>全量重载走 {@link #initializeRateLimiters()}，但控制台保存走的是
     * 「按服务精确刷新」路径：此前该路径只更新服务级限流器，实例级桶停在旧配置，
     * 或在新实例上根本不创建。这里把配置里的实例逐项应用，并清掉已删除/已关闭的实例桶。</p>
     *
     * @param type      服务类型
     * @param instances 该服务当前的实例列表（可为 null，表示配置里已无实例）
     * @return 实际启用限流的实例数
     */
    public int applyInstanceRateLimits(final ModelServiceRegistry.ServiceType type,
                                       final List<ModelRouterProperties.ModelInstance> instances) {
        final String prefix = type.name() + ":";
        final Set<String> activeKeys = new HashSet<>();
        int applied = 0;
        if (instances != null) {
            for (final ModelRouterProperties.ModelInstance instance : instances) {
                if (instance == null) {
                    continue;
                }
                final ModelRouterProperties.RateLimitConfig cfg = instance.getRateLimit();
                if (cfg != null && Boolean.TRUE.equals(cfg.getEnabled())) {
                    setInstanceRateLimiter(type, instance, cfg);
                    activeKeys.add(generateInstanceKey(type, instance));
                    applied++;
                } else {
                    removeInstanceRateLimiter(type, instance);
                }
            }
        }
        if (instanceLimiters.keySet().removeIf(k -> k.startsWith(prefix) && !activeKeys.contains(k))) {
            LOGGER.info("Stale instance limiters cleared for service: {}", type);
        }
        return applied;
    }

    /**
     * 移除服务级限流器
     * @param type 服务类型
     */
    public void removeRateLimiter(final ModelServiceRegistry.ServiceType type) {
        serviceLimiters.remove(type);
        LOGGER.info("Service limiter removed for {}", type);
    }

    /**
     * 移除实例级限流器
     * @param type 服务类型
     * @param instance 模型实例
     */
    public void removeInstanceRateLimiter(final ModelServiceRegistry.ServiceType type,
                                          final ModelRouterProperties.ModelInstance instance) {
        String key = generateInstanceKey(type, instance);
        instanceLimiters.remove(key);
        LOGGER.info("Instance limiter removed for {}", key);
    }

    /* ===================== 配置重载 ===================== */

    /**
     * 更新配置
     * #121: serviceLimiters 以 volatile 引用整体替换（而非 clear+putAll），
     * 读线程始终看到完整一致的旧表或新表，不会观察到中间空状态。
     */
    public synchronized void updateConfiguration() {
        LOGGER.info("Reloading rate limiters");
        final Map<ModelServiceRegistry.ServiceType, RateLimiter> oldSvc = serviceLimiters;
        var oldInst = new ConcurrentHashMap<>(instanceLimiters);
        // v2.7.10: clientIpRateLimiterCache has built-in cleanup, no need to backup/restore

        try {
            serviceLimiters = new ConcurrentHashMap<>();
            instanceLimiters.clear();
            // v2.7.10: Caffeine cache auto-expires, no explicit clear needed
            initializeRateLimiters();
            LOGGER.info("Reloaded successfully");
        } catch (Exception e) {
            serviceLimiters = oldSvc;
            instanceLimiters.putAll(oldInst);
            LOGGER.error("Reload failed, rollback. Error: {}", e.getMessage());
            throw new RuntimeException("Rate limit reload failed", e);
        }
    }

    /* ===================== 状态查询 ===================== */

    /**
     * 获取所有限流器状态
     * @return 状态信息Map
     */
    public Map<String, Object> getAllRateLimiterStatus() {
        Map<String, Object> status = new ConcurrentHashMap<>();
        if (globalLimiter != null) {
            status.put("global", describe(globalLimiter.getConfig()));
        }
        Map<ModelServiceRegistry.ServiceType, String> svc = new EnumMap<>(ModelServiceRegistry.ServiceType.class);
        serviceLimiters.forEach((t, l) -> svc.put(t, describe(l.getConfig())));
        status.put("service", svc);

        Map<String, String> inst = new ConcurrentHashMap<>();
        instanceLimiters.forEach((k, l) -> inst.put(k, describe(l.getConfig())));
        status.put("instance", inst);

        Map<String, String> rules = new ConcurrentHashMap<>();
        ruleLimiters.forEach((k, l) -> rules.put(k, describe(l.getConfig())));
        status.put("rule", rules);

        status.put("stats", Map.of(
                "serviceRateLimiters", serviceLimiters.size(),
                "instanceRateLimiters", instanceLimiters.size(),
                "ruleRateLimiters", ruleLimiters.size()
        ));
        return status;
    }

    /**
     * 获取限流器详细指标信息
     * 包括剩余容量和使用率
     * @return 指标信息列表
     */
    public List<RateLimiterMetrics> getRateLimiterMetrics() {
        List<RateLimiterMetrics> metrics = new java.util.ArrayList<>();

        // 全局限流器
        if (globalLimiter != null) {
            metrics.add(new RateLimiterMetrics(
                    "global", "global", "global",
                    globalLimiter.getConfig().getAlgorithm(),
                    globalLimiter.getRemainingCapacity(),
                    globalLimiter.getUsageRatio(),
                    globalLimiter.getConfig().getCapacity(),
                    globalLimiter.getConfig().getRate()
            ));
        }

        // 服务级限流器
        serviceLimiters.forEach((type, limiter) -> {
            metrics.add(new RateLimiterMetrics(
                    type.name().toLowerCase(), "service", type.name().toLowerCase(),
                    limiter.getConfig().getAlgorithm(),
                    limiter.getRemainingCapacity(),
                    limiter.getUsageRatio(),
                    limiter.getConfig().getCapacity(),
                    limiter.getConfig().getRate()
            ));
        });

        // 实例级限流器
        instanceLimiters.forEach((key, limiter) -> {
            // v2.9.7: 用首个 ':' 切分,兼容 key 含 ':' 的 name/baseUrl 回退值(如 qwen3:4b)
            int idx = key.indexOf(':');
            String serviceName = idx > 0 ? key.substring(0, idx).toLowerCase() : "unknown";
            String instanceId = idx >= 0 ? key.substring(idx + 1) : key;
            metrics.add(new RateLimiterMetrics(
                    serviceName, "instance", instanceId,
                    limiter.getConfig().getAlgorithm(),
                    limiter.getRemainingCapacity(),
                    limiter.getUsageRatio(),
                    limiter.getConfig().getCapacity(),
                    limiter.getConfig().getRate()
            ));
        });

        // v2.8.8: 规则级限流器
        ruleLimiters.forEach((ruleId, limiter) -> {
            metrics.add(new RateLimiterMetrics(
                    "rule", "rule", ruleId,
                    limiter.getConfig().getAlgorithm(),
                    limiter.getRemainingCapacity(),
                    limiter.getUsageRatio(),
                    limiter.getConfig().getCapacity(),
                    limiter.getConfig().getRate()
            ));
        });

        return metrics;
    }

    /**
     * 限流器指标数据结构
     */
    public static class RateLimiterMetrics {
        private final String service;
        private final String scope;
        private final String identifier;
        private final String algorithm;
        private final long remainingCapacity;
        private final double usageRatio;
        private final long capacity;
        private final long rate;

        public RateLimiterMetrics(final String service, final String scope, final String identifier,
                                   final String algorithm, final long remainingCapacity, final double usageRatio,
                                   final long capacity, final long rate) {
            this.service = service;
            this.scope = scope;
            this.identifier = identifier;
            this.algorithm = algorithm;
            this.remainingCapacity = remainingCapacity;
            this.usageRatio = usageRatio;
            this.capacity = capacity;
            this.rate = rate;
        }

        public String getService() { return service; }
        public String getScope() { return scope; }
        public String getIdentifier() { return identifier; }
        public String getAlgorithm() { return algorithm; }
        public long getRemainingCapacity() { return remainingCapacity; }
        public double getUsageRatio() { return usageRatio; }
        public long getCapacity() { return capacity; }
        public long getRate() { return rate; }
    }

    private String describe(final RateLimitConfig cfg) {
        return String.format("%s(capacity=%d,rate=%d,scope=%s)",
                cfg.getAlgorithm(), cfg.getCapacity(), cfg.getRate(), cfg.getScope());
    }

    /* ===================== 工具方法 ===================== */

    private RateLimitConfig convert(final ModelRouterProperties.RateLimitConfig src) {
        if (src == null) {
            return null;
        }
        RateLimitConfig dst = new RateLimitConfig();
        dst.setEnabled(Boolean.TRUE.equals(src.getEnabled()));
        dst.setAlgorithm(src.getAlgorithm() != null ? src.getAlgorithm() : "token-bucket");
        dst.setCapacity(src.getCapacity() != null ? src.getCapacity() : 100L);
        dst.setRate(src.getRate() != null ? src.getRate() : 10L);
        dst.setScope(src.getScope() != null ? src.getScope() : "service");
        dst.setKey(src.getKey());
        return dst;
    }

    /**
     * 生成实例级限流器 key
     * v2.9.7: instanceId 缺失(如 YAML 实例未配置 instance-id)时依次回退 name -> baseUrl,
     * 避免 key 冲突与监控页 identifier 显示 "null"
     */
    private String generateInstanceKey(final ModelServiceRegistry.ServiceType type,
                                       final ModelRouterProperties.ModelInstance inst) {
        return generateInstanceKey(type, inst.getInstanceId(), inst.getName(), inst.getBaseUrl());
    }

    private String generateInstanceKey(final ModelServiceRegistry.ServiceType type,
                                       final String id, final String url) {
        return generateInstanceKey(type, id, null, url);
    }

    private String generateInstanceKey(final ModelServiceRegistry.ServiceType type,
                                       final String id, final String name, final String url) {
        String keyPart = id;
        if (keyPart == null || keyPart.isBlank()) {
            keyPart = name;
        }
        if (keyPart == null || keyPart.isBlank()) {
            keyPart = url;
        }
        return type.name() + ":" + keyPart;
    }

    /**
     * 获取默认限流配置
     * @return 默认限流配置
     */
    public ModelRouterProperties.RateLimitConfig getDefaultRateLimitConfig() {
        return new  ModelRouterProperties.RateLimitConfig();
    }
}
