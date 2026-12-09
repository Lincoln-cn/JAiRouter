package org.unreal.modelrouter.persistence.store.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 组合状态持久化服务 - 三层退坡策略实现
 * 
 * 实现 Redis → H2 → File 三层退坡策略:
 * 1. Tier 1 (Redis): 最高优先级，用于分布式共享状态
 * 2. Tier 2 (H2): 默认退坡层，复用现有 StoreManager 框架
 * 3. Tier 3 (File): 兜底方案，极端情况下使用文件存储
 * 
 * @author JAiRouter Team
 * @since 2.4.4
 */
@Service
@Primary
public class CompositeStatePersistenceServiceImpl implements StatePersistenceService {

    private static final Logger logger = LoggerFactory.getLogger(CompositeStatePersistenceServiceImpl.class);
    private static final int TIER_PRIORITY = 0;

    /** R3-P1：冷路径 isHealthy.block 超时，避免挂死启动/健康检查 */
    public static final java.time.Duration BLOCK_TIMEOUT = java.time.Duration.ofSeconds(5);

    private final List<StatePersistenceService> persistenceServices = new java.util.ArrayList<>();
    private volatile StatePersistenceService activeService;
    /** 选层在后台线程写、健康检查/管理端点并发读，不能用 HashMap（#1652）。 */
    private final Map<String, Boolean> healthStatusCache = new ConcurrentHashMap<>();
    /** 选层只跑一次；ApplicationReadyEvent 由多个上下文重复触发时不会重复排任务。 */
    private final AtomicBoolean initializationScheduled = new AtomicBoolean(false);

    /** #1652：异步选层完成闩，供启动后期待命（测试与诊断用，不阻塞事件线程）。 */
    private final CountDownLatch initializationCompleted = new CountDownLatch(1);

    @Autowired(required = false)
    private RedisStatePersistenceServiceImpl redisService;

    @Autowired
    private H2StatePersistenceServiceImpl h2Service;

    @Autowired(required = false)
    private FileStatePersistenceServiceImpl fileService;

    /**
     * 启动就绪时**不在事件线程上串行探测**各层健康（#1652）。
     *
     * <p>原先这里同步调用 {@code isHealthy().block(5s)}，Redis 不可达时启动要多等 5s×N，
     * K8s readiness 探针在这段窗口内 503/超时。现在先把本地 H2 作为即时可用层，
     * 选层放到 boundedElastic 上完成；选中后 {@code activeService} 原子替换。</p>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!initializationScheduled.compareAndSet(false, true)) {
            return;
        }
        activeService = h2Service;
        reactor.core.scheduler.Schedulers.boundedElastic().schedule(() -> {
            try {
                initializeActiveService();
            } catch (RuntimeException e) {
                // 选层失败保持 H2 兜底，不能让启动路径因状态层不可达而中断
                logger.warn("状态持久化选层失败，保持 H2 兜底: {}", e.getMessage(), e);
            } finally {
                initializationCompleted.countDown();
            }
        });
    }

    /**
     * #1652：等待异步选层完成（最多 {@code timeout}）。
     *
     * <p>仅供测试与诊断使用：启动路径本身绝不等待，超时后调用方自行处理。</p>
     *
     * @param timeout 最长等待时间
     * @return 是否在超时前完成
     * @throws InterruptedException 等待被中断
     */
    boolean awaitInitialization(final Duration timeout) throws InterruptedException {
        return initializationCompleted.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void initializeActiveService() {
        logger.info("Initializing state persistence service with fallback strategy");

        persistenceServices.clear();
        if (redisService != null) {
            persistenceServices.add(redisService);
        }
        persistenceServices.add(h2Service);
        if (fileService != null) {
            persistenceServices.add(fileService);
        }

        persistenceServices.sort((a, b) -> a.getTierPriority() - b.getTierPriority());
        selectBestAvailableService();

        logger.info("State persistence initialized. Active tier: {}", getActiveTierName());
    }

    private void selectBestAvailableService() {
        for (StatePersistenceService service : persistenceServices) {
            Boolean cachedHealth = healthStatusCache.get(service.getTierName());
            if (cachedHealth != null && cachedHealth) {
                activeService = service;
                logger.debug("Using cached healthy service: {}", service.getTierName());
                return;
            }

            Boolean isHealthy = service.isHealthy().block(BLOCK_TIMEOUT);
            healthStatusCache.put(service.getTierName(), Boolean.TRUE.equals(isHealthy));

            if (Boolean.TRUE.equals(isHealthy)) {
                activeService = service;
                logger.info("Selected healthy service: {} (priority: {})", 
                        service.getTierName(), service.getTierPriority());
                return;
            } else {
                logger.warn("Service {} is unhealthy, trying next tier", service.getTierName());
            }
        }

        activeService = h2Service;
        logger.warn("All persistence services unhealthy, falling back to H2 as default");
    }

    @Override
    public Mono<Boolean> save(final StateType stateType, final String key, final Map<String, Object> stateData) {
        // #1662 第 3 条：H2/File 写失败用 false 表示（不抛异常），必须与异常一样触发降级，
        // 否则熔断状态会静默不落库、故障切层也一并失效。
        return executeWithFallback(
                () -> activeService.save(stateType, key, stateData),
                stateType, key, true);
    }

    @Override
    public Mono<Map<String, Object>> load(final StateType stateType, final String key) {
        return executeWithFallbackRead(stateType, key);
    }

    @Override
    public Mono<Boolean> delete(final StateType stateType, final String key) {
        return executeWithFallback(
                () -> activeService.delete(stateType, key),
                stateType, key);
    }

    @Override
    public Mono<Boolean> exists(final StateType stateType, final String key) {
        return activeService.exists(stateType, key);
    }

    @Override
    public Mono<Iterable<String>> getAllKeys(final StateType stateType) {
        return activeService.getAllKeys(stateType);
    }

    @Override
    public Mono<Integer> saveBatch(final StateType stateType, final Map<String, Map<String, Object>> states) {
        return executeWithFallbackBatch(
                () -> activeService.saveBatch(stateType, states),
                stateType);
    }

    @Override
    public Mono<Map<String, Map<String, Object>>> loadBatch(final StateType stateType, final Iterable<String> keys) {
        return executeWithFallbackReadBatch(stateType, keys);
    }

    @Override
    public Mono<Boolean> clearAll(final StateType stateType) {
        return executeWithFallback(
                () -> activeService.clearAll(stateType),
                stateType, null);
    }

    @Override
    public Mono<Boolean> isHealthy() {
        return activeService != null ? activeService.isHealthy() : Mono.just(false);
    }

    @Override
    public String getTierName() {
        return "composite";
    }

    @Override
    public int getTierPriority() {
        return TIER_PRIORITY;
    }

    public String getActiveTierName() {
        return activeService != null ? activeService.getTierName() : "none";
    }

    public int getActiveTierPriority() {
        return activeService != null ? activeService.getTierPriority() : Integer.MAX_VALUE;
    }

    public boolean switchTier(final String tierName) {
        for (StatePersistenceService service : persistenceServices) {
            if (service.getTierName().equalsIgnoreCase(tierName)) {
                Boolean isHealthy = service.isHealthy().block(BLOCK_TIMEOUT);
                if (Boolean.TRUE.equals(isHealthy)) {
                    activeService = service;
                    logger.info("Manually switched to tier: {}", tierName);
                    return true;
                } else {
                    logger.warn("Cannot switch to unhealthy tier: {}", tierName);
                    return false;
                }
            }
        }
        logger.warn("Unknown tier name: {}", tierName);
        return false;
    }

    public void refreshHealthStatus() {
        healthStatusCache.clear();
        for (StatePersistenceService service : persistenceServices) {
            Boolean isHealthy = service.isHealthy().block(BLOCK_TIMEOUT);
            healthStatusCache.put(service.getTierName(), Boolean.TRUE.equals(isHealthy));
            logger.debug("Health status refreshed for {}: {}", service.getTierName(), isHealthy);
        }
        selectBestAvailableService();
    }

    public Map<String, Boolean> getAllTierStatus() {
        Map<String, Boolean> status = new HashMap<>();
        for (StatePersistenceService service : persistenceServices) {
            Boolean cached = healthStatusCache.get(service.getTierName());
            if (cached == null) {
                cached = service.isHealthy().block(BLOCK_TIMEOUT);
                healthStatusCache.put(service.getTierName(), Boolean.TRUE.equals(cached));
            }
            status.put(service.getTierName(), cached);
        }
        return status;
    }

    private Mono<Boolean> executeWithFallback(
            java.util.function.Supplier<Mono<Boolean>> operation,
            final StateType stateType, final String key) {
        return executeWithFallback(operation, stateType, key, false);
    }

    /**
     * 执行并降级。
     *
     * @param falseMeansFailure 写操作传 {@code true}：返回 {@code false} 与抛异常同等对待
     *                          （H2/File 的 save 用返回值表达失败，见 #1662 第 3 条）；
     *                          delete/exists 的 {@code false} 是正常语义，不能降级
     */
    private Mono<Boolean> executeWithFallback(
            java.util.function.Supplier<Mono<Boolean>> operation,
            final StateType stateType, final String key, final boolean falseMeansFailure) {
        Mono<Boolean> execute = operation.get();
        if (falseMeansFailure) {
            execute = execute.flatMap(ok -> {
                if (Boolean.TRUE.equals(ok)) {
                    return Mono.just(true);
                }
                logger.warn("Write on tier {} returned false, trying fallback", getActiveTierName());
                return tryFallbackOperation(operation, stateType, key);
            });
        }
        return execute
                .onErrorResume(e -> {
                    logger.warn("Operation failed on tier {}, trying fallback: {}",
                            getActiveTierName(), e.getMessage());
                    return tryFallbackOperation(operation, stateType, key);
                });
    }

    private Mono<Boolean> tryFallbackOperation(
            java.util.function.Supplier<Mono<Boolean>> originalOperation,
            final StateType stateType, final String key) {
        int currentPriority = getActiveTierPriority();
        
        List<StatePersistenceService> lowerTierServices = persistenceServices.stream()
                .filter(s -> s.getTierPriority() > currentPriority)
                .collect(Collectors.toList());

        for (StatePersistenceService fallbackService : lowerTierServices) {
            Boolean isHealthy = fallbackService.isHealthy().block(BLOCK_TIMEOUT);
            if (Boolean.TRUE.equals(isHealthy)) {
                logger.info("Falling back to tier {}", fallbackService.getTierName());
                activeService = fallbackService;
                return originalOperation.get();
            }
        }

        logger.error("No healthy fallback service available");
        return Mono.just(false);
    }

    private Mono<Map<String, Object>> executeWithFallbackRead(final StateType stateType, final String key) {
        return activeService.load(stateType, key)
                .flatMap(data -> {
                    if (data.isEmpty()) {
                        logger.debug("No data in tier {} for key {}, trying lower tiers", 
                                getActiveTierName(), key);
                        return tryFallbackRead(stateType, key);
                    }
                    return Mono.just(data);
                })
                .onErrorResume(e -> {
                    logger.warn("Load failed on tier {}, trying fallback: {}", 
                            getActiveTierName(), e.getMessage());
                    return tryFallbackRead(stateType, key);
                });
    }

    private Mono<Map<String, Object>> tryFallbackRead(final StateType stateType, final String key) {
        int currentPriority = getActiveTierPriority();
        
        List<StatePersistenceService> lowerTierServices = persistenceServices.stream()
                .filter(s -> s.getTierPriority() > currentPriority)
                .collect(Collectors.toList());

        for (StatePersistenceService fallbackService : lowerTierServices) {
            Boolean isHealthy = fallbackService.isHealthy().block(BLOCK_TIMEOUT);
            if (Boolean.TRUE.equals(isHealthy)) {
                logger.info("Reading from fallback tier {} for key {}", 
                        fallbackService.getTierName(), key);
                
                return fallbackService.load(stateType, key)
                        .doOnNext(data -> {
                            if (!data.isEmpty()) {
                                activeService = fallbackService;
                            }
                        });
            }
        }

        logger.warn("No data found in any tier for key: {}", key);
        return Mono.just(new HashMap<>());
    }

    private Mono<Integer> executeWithFallbackBatch(
            java.util.function.Supplier<Mono<Integer>> operation,
            final StateType stateType) {
        return operation.get()
                .onErrorResume(e -> {
                    logger.warn("Batch operation failed on tier {}, trying fallback: {}", 
                            getActiveTierName(), e.getMessage());
                    
                    int currentPriority = getActiveTierPriority();
                    for (StatePersistenceService fallbackService : persistenceServices) {
                        if (fallbackService.getTierPriority() > currentPriority) {
                            Boolean isHealthy = fallbackService.isHealthy().block(BLOCK_TIMEOUT);
                            if (Boolean.TRUE.equals(isHealthy)) {
                                activeService = fallbackService;
                                return operation.get();
                            }
                        }
                    }
                    
                    return Mono.just(0);
                });
    }

    private Mono<Map<String, Map<String, Object>>> executeWithFallbackReadBatch(
            final StateType stateType, final Iterable<String> keys) {
        return activeService.loadBatch(stateType, keys)
                .onErrorResume(e -> {
                    logger.warn("Batch load failed on tier {}, trying fallback: {}", 
                            getActiveTierName(), e.getMessage());
                    
                    int currentPriority = getActiveTierPriority();
                    for (StatePersistenceService fallbackService : persistenceServices) {
                        if (fallbackService.getTierPriority() > currentPriority) {
                            Boolean isHealthy = fallbackService.isHealthy().block(BLOCK_TIMEOUT);
                            if (Boolean.TRUE.equals(isHealthy)) {
                                activeService = fallbackService;
                                return fallbackService.loadBatch(stateType, keys);
                            }
                        }
                    }
                    
                    return Mono.just(new HashMap<>());
                });
    }
}
