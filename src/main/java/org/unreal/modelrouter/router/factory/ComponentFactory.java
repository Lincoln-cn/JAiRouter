package org.unreal.modelrouter.router.factory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.ConfigurationValidator;
import org.unreal.modelrouter.router.fallback.FallbackStrategy;
import org.unreal.modelrouter.router.fallback.impl.CacheFallbackStrategy;
import org.unreal.modelrouter.router.fallback.impl.DefaultFallbackStrategy;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.cost.ModelPricingService;
import org.unreal.modelrouter.router.loadbalancer.impl.ConsistentHashLoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.CostAwareLoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.IpHashLoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.LatencyAwareLoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.LeastConnectionsLoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.RandomLoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.RoundRobinLoadBalancer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.ratelimit.RateLimitConfig;
import org.unreal.modelrouter.router.ratelimit.RateLimiter;
import org.unreal.modelrouter.router.ratelimit.ScopedRateLimiterWrapper;
import org.unreal.modelrouter.router.ratelimit.impl.LeakyBucketRateLimiter;
import org.unreal.modelrouter.router.ratelimit.impl.SlidingWindowRateLimiter;
import org.unreal.modelrouter.router.ratelimit.impl.TokenBucketRateLimiter;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.wrapper.TracingWrapperFactory;

@Component
public class ComponentFactory {
    private static final Logger logger = LoggerFactory.getLogger(ComponentFactory.class);
    
    private final ConfigurationValidator configurationValidator;
    private final TracingWrapperFactory tracingWrapperFactory;
    /**
     * 成本价格表（issue #1729）。成本感知策略需要它；未启用成本的部署里可以为 null，
     * 此时 cost-aware 退化为最少连接，不影响服务可用性。
     */
    private final ModelPricingService modelPricingService;
    /**
     * 指标出口（issue #1768）：成本感知策略用它记录「配置策略」与「委托事件」。
     * 监控未启用时为 null，指标记录静默跳过。
     */
    private final MetricsCollector metricsCollector;

    @Autowired
    public ComponentFactory(final ConfigurationValidator configurationValidator,
                           @Autowired(required = false) final TracingWrapperFactory tracingWrapperFactory,
                           @Autowired(required = false) final ModelPricingService modelPricingService,
                           @Autowired(required = false) final MetricsCollector metricsCollector) {
        this.configurationValidator = configurationValidator;
        this.tracingWrapperFactory = tracingWrapperFactory;
        this.modelPricingService = modelPricingService;
        this.metricsCollector = metricsCollector;
        
        if (tracingWrapperFactory != null) {
            logger.info("追踪包装器工厂已启用，将为组件添加追踪功能");
        } else {
            logger.debug("追踪包装器工厂未启用，组件将不包含追踪功能");
        }
    }

    /* ---------------- LoadBalancer ---------------- */

    public LoadBalancer createLoadBalancer(final ModelRouterProperties.LoadBalanceConfig config) {
        if (config == null) {
            logger.warn("Load balance config null, fallback to random");
            LoadBalancer loadBalancer = new RandomLoadBalancer();
            return wrapWithTracing(loadBalancer);
        }
        
        LoadBalancer loadBalancer = switch (config.getType().toLowerCase()) {
            case "random" -> new RandomLoadBalancer();
            // #1258：weighted 的语义就是加权随机 —— RandomLoadBalancer 内部按 instance.weight 抽取。
            // 此前没有这个分支，配置 weighted 会落到 default、静默改用 random 并打一条「不被支持」的 warn。
            case "weighted" -> new RandomLoadBalancer();
            case "round-robin" -> new RoundRobinLoadBalancer();
            case "least-connections" -> new LeastConnectionsLoadBalancer();
            case "ip-hash" -> new IpHashLoadBalancer(config.getHashAlgorithm());
            case "consistent-hash" -> new ConsistentHashLoadBalancer(
                    config.getVirtualNodes() != null ? config.getVirtualNodes() : 150);
            case "latency" -> new LatencyAwareLoadBalancer(config.getEwmaAlpha());
            // #1729：成本感知 —— 先按 jairouter.cost.pricing 价格表比价，同价档内交给最少连接。
            case "cost-aware" -> createCostAwareLoadBalancer();
            default -> {
                logger.warn("Unsupported load balancer: {}, fallback to random", config.getType());
                yield new RandomLoadBalancer();
            }
        };
        
        return wrapWithTracing(loadBalancer);
    }

    /**
     * 构造成本感知负载均衡器（#1729）。
     *
     * <p>价格表服务缺失（未装配）时退化为纯最少连接，并打一条 warn ——
     * 让配了 {@code cost-aware} 的部署在缺少成本功能时仍能正常选实例，
     * 而不是启动失败或全部请求 5xx。</p>
     */
    private LoadBalancer createCostAwareLoadBalancer() {
        if (modelPricingService == null) {
            logger.warn("cost-aware 负载均衡需要成本价格表，但 ModelPricingService 未装配，退化为 least-connections");
        } else {
            logger.info("已启用 cost-aware 负载均衡（同价档内使用 least-connections）");
        }
        return new CostAwareLoadBalancer(new LeastConnectionsLoadBalancer(), modelPricingService, metricsCollector);
    }

    /* ---------------- RateLimiter Core ---------------- */

    public RateLimiter createRateLimiter(final RateLimitConfig cfg) {
        if (cfg == null || !cfg.isEnabled()) return null;
        
        RateLimiter rateLimiter = switch (cfg.getAlgorithm().toLowerCase()) {
            case "token-bucket" -> new TokenBucketRateLimiter(cfg);
            case "leaky-bucket" -> new LeakyBucketRateLimiter(cfg);
            case "sliding-window" -> new SlidingWindowRateLimiter(cfg);
            case "warm-up" -> new org.unreal.modelrouter.router.ratelimit.impl.WarmUpRateLimiter(cfg);
            default -> {
                logger.warn("Unknown algorithm: {}, fallback to token-bucket", cfg.getAlgorithm());
                yield new TokenBucketRateLimiter(cfg);
            }
        };
        
        return wrapWithTracing(rateLimiter);
    }

    /* ---------------- Scoped RateLimiter ---------------- */

    public RateLimiter createScopedRateLimiter(final RateLimitConfig cfg) {
        RateLimiter scopedRateLimiter = new ScopedRateLimiterWrapper(cfg, this::createRateLimiter);
        return wrapWithTracing(scopedRateLimiter);
    }

    /* ---------------- Validation ---------------- */

    public boolean validateRateLimitConfig(final RateLimitConfig cfg) {
        return configurationValidator.validateRateLimitConfig(cfg);
    }

    public boolean validateCircuitBreakerConfig(final ModelRouterProperties.CircuitBreakerConfig cfg) {
        if (cfg == null) {
            return false;
        }
        
        if (cfg.getEnabled() == null) {
            return false;
        }
        
        if (cfg.getFailureThreshold() != null && cfg.getFailureThreshold() <= 0) {
            return false;
        }
        
        if (cfg.getTimeout() != null && cfg.getTimeout() <= 0) {
            return false;
        }
        
        if (cfg.getSuccessThreshold() != null && cfg.getSuccessThreshold() <= 0) {
            return false;
        }
        
        return true;
    }

    public boolean validateLoadBalanceConfig(final ModelRouterProperties.LoadBalanceConfig cfg) {
        return configurationValidator.validateLoadBalanceConfig(cfg);
    }
    
    public boolean validateFallbackConfig(final ModelRouterProperties.FallbackConfig cfg) {
        return cfg != null && cfg.getEnabled() != null;
    }
    
    /** #890：降级配置没写 cache-size 时使用的缓存容量，与 {@code FallbackConfig#cacheSize} 的默认值一致. */
    public static final int DEFAULT_FALLBACK_CACHE_SIZE = 100;

    /**
     * 创建降级策略
     * @param config 降级配置
     * @param serviceType 服务类型
     * @return 降级策略实现
     */
    public FallbackStrategy<ResponseEntity<?>> createFallbackStrategy(
            final ModelRouterProperties.FallbackConfig config, 
            final String serviceType) {
        if (config == null || !Boolean.TRUE.equals(config.getEnabled())) {
            return null;
        }
        
        // #890：strategy / cacheSize 都是包装类型，YAML 写空值或控制台传 null 时会是 null；
        // 修改前直接 config.getStrategy().toLowerCase() / getCacheSize() 拆箱会抛 NPE，
        // 而这段代码跑在降级路径上 —— 一个配置笔误会把「有降级」变成「降级时 500」
        final String configuredStrategy = config.getStrategy();
        final String strategyName = configuredStrategy == null || configuredStrategy.isBlank()
                ? "default"
                : configuredStrategy.trim().toLowerCase();
        final Integer configuredCacheSize = config.getCacheSize();
        final int cacheSize = configuredCacheSize == null ? DEFAULT_FALLBACK_CACHE_SIZE : configuredCacheSize;

        return switch (strategyName) {
            // #872：cache-ttl 配置此前没有任何消费方，条目永不过期；这里把它接到策略上
            case "cache" -> new CacheFallbackStrategy(serviceType, cacheSize,
                    config.getCacheTtl() == null ? CacheFallbackStrategy.DEFAULT_TTL_MILLIS : config.getCacheTtl());
            case "default" -> new DefaultFallbackStrategy(serviceType);
            default -> new DefaultFallbackStrategy(serviceType);
        };
    }
    
    /* ---------------- CircuitBreaker ---------------- */
    
    /**
     * 创建熔断器
     * @param instanceId 实例ID
     * @param failureThreshold 失败阈值
     * @param timeout 超时时间
     * @param successThreshold 成功阈值
     * @return 熔断器实例
     */
    public org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker createCircuitBreaker(
            final String instanceId, final int failureThreshold, final long timeout, final int successThreshold) {
        org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker circuitBreaker = 
                new org.unreal.modelrouter.router.circuitbreaker.DefaultCircuitBreaker(
                        instanceId, failureThreshold, timeout, successThreshold);
        return wrapWithTracing(circuitBreaker, instanceId);
    }
    
    /* ---------------- 追踪包装器集成方法 ---------------- */
    
    /**
     * 为LoadBalancer添加追踪包装器
     * 
     * @param loadBalancer 原始LoadBalancer
     * @return 包装后的LoadBalancer
     */
    private LoadBalancer wrapWithTracing(final LoadBalancer loadBalancer) {
        if (tracingWrapperFactory != null && loadBalancer != null) {
            try {
                return tracingWrapperFactory.wrapLoadBalancer(loadBalancer);
            } catch (Exception e) {
                logger.warn("为LoadBalancer添加追踪包装器失败: {}", e.getMessage(), e);
            }
        }
        return loadBalancer;
    }
    
    /**
     * 为RateLimiter添加追踪包装器
     * 
     * @param rateLimiter 原始RateLimiter
     * @return 包装后的RateLimiter
     */
    private RateLimiter wrapWithTracing(final RateLimiter rateLimiter) {
        if (tracingWrapperFactory != null && rateLimiter != null) {
            try {
                return tracingWrapperFactory.wrapRateLimiter(rateLimiter);
            } catch (Exception e) {
                logger.warn("为RateLimiter添加追踪包装器失败: {}", e.getMessage(), e);
            }
        }
        return rateLimiter;
    }
    
    /**
     * 为CircuitBreaker添加追踪包装器
     * 
     * @param circuitBreaker 原始CircuitBreaker
     * @param instanceId 实例ID
     * @return 包装后的CircuitBreaker
     */
    private org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker wrapWithTracing(
            final org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker circuitBreaker, final String instanceId) {
        if (tracingWrapperFactory != null && circuitBreaker != null) {
            try {
                return tracingWrapperFactory.wrapCircuitBreaker(circuitBreaker, instanceId);
            } catch (Exception e) {
                logger.warn("为CircuitBreaker添加追踪包装器失败: {}", e.getMessage(), e);
            }
        }
        return circuitBreaker;
    }
    
    /**
     * 检查追踪功能是否启用
     * 
     * @return 如果追踪功能启用返回true
     */
    public boolean isTracingEnabled() {
        return tracingWrapperFactory != null;
    }
    
    /**
     * 获取组件工厂统计信息
     * 
     * @return 统计信息Map
     */
    public java.util.Map<String, Object> getFactoryStatistics() {
        java.util.Map<String, Object> stats = new java.util.HashMap<>();
        stats.put("factory_class", this.getClass().getSimpleName());
        stats.put("tracing_enabled", isTracingEnabled());
        
        if (tracingWrapperFactory != null) {
            stats.putAll(tracingWrapperFactory.getWrapperStatistics());
        }
        
        return stats;
    }
}
