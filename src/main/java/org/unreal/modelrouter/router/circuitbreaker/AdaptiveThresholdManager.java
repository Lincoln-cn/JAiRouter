package org.unreal.modelrouter.router.circuitbreaker;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.persistence.jpa.entity.CircuitBreakerMetricsEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CircuitBreakerMetricsRepository;

import lombok.RequiredArgsConstructor;

/**
 * 自适应熔断阈值管理器
 * 
 * 根据历史统计数据动态调整每个实例的熔断阈值：
 * - 低失败率：适当放宽阈值
 * - 高失败率：收紧阈值
 *
 * <p><b>多副本下的阈值统一（#1367 后续）</b>：评估由 {@link ScheduledTaskLock} 排他，同一时刻只有
 * 一个副本在算；算出的结果写进共享阈值表（{@value #SHARED_THRESHOLD_KEY}），<b>所有副本</b>每轮
 * {@link #evaluateAndAdjustThresholds()} 开头都回读并落到本地熔断器，各副本因此用同一套阈值。
 * 没开自适应的副本同样会回读 —— 它们不产出阈值，但要跟着集群的阈值走。</p>
 * 
 * @author JAiRouter Team
 * @since v2.6.12
 */
@Service
@RequiredArgsConstructor
public class AdaptiveThresholdManager {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveThresholdManager.class);

    // 阈值边界
    private static final int MIN_FAILURE_THRESHOLD = 2;
    private static final int MAX_FAILURE_THRESHOLD = 20;
    private static final int DEFAULT_FAILURE_THRESHOLD = 5;

    // 评估周期（毫秒）：`@Scheduled` 的触发周期，同时用作集群排他锁的周期（租约=90%）
    private static final long EVALUATE_INTERVAL_MS = 300000;

    /**
     * 集群共享的自适应阈值表（#1367 后续）：Redis hash，field = instanceId，value = 阈值的十进制字符串。
     *
     * <p>只有持锁副本评估后写入，**所有副本**每轮读取并落到本地熔断器 —— 这是「各副本收敛到同一套
     * 阈值」的唯一通道。评估仍由 {@link ScheduledTaskLock} 排他，写入者因此也是串行的。</p>
     */
    static final String SHARED_THRESHOLD_KEY = "jairouter:circuit:adaptive:thresholds";

    /** 共享存储读写的阻塞上限，避免 Redis 抖动拖住调度线程（与 {@link ScheduledTaskLock} 同量级）。 */
    private static final Duration SYNC_TIMEOUT = Duration.ofSeconds(2);

    // 失败率阈值
    private static final double LOW_FAILURE_RATE = 0.01;      // 1%
    private static final double MEDIUM_FAILURE_RATE = 0.05;   // 5%
    private static final double HIGH_FAILURE_RATE = 0.10;     // 10%

    // 调整系数
    private static final double RELAX_FACTOR = 1.1;    // 放宽 10%
    private static final double TIGHTEN_FACTOR = 0.8;  // 收紧 20%
    private static final double SEVERE_TIGHTEN_FACTOR = 0.6;  // 严重收紧 40%

    private final CircuitBreakerMetricsRepository metricsRepository;
    private final CircuitBreakerManager circuitBreakerManager;
    private final ScheduledTaskLock scheduledTaskLock;
    private final PlatformTransactionManager transactionManager;

    /**
     * 共享阈值表所在的 Redis（#1367 后续）。与 {@link ScheduledTaskLock} 一样用
     * {@link ObjectProvider} 惰性取用：未配 Redis 时 {@code getIfAvailable()} 为 {@code null}，
     * 同步与写入整体退化成「各副本各自的阈值」，不阻断、不报错。
     */
    private final ObjectProvider<ReactiveStringRedisTemplate> redisProvider;

    // 实时统计数据缓存（内存）
    private final Map<String, InstanceMetrics> metricsCache = new ConcurrentHashMap<>();

    /**
     * 本轮刚写进共享存储的实例（#1367 后续）：紧随其后的那次同步跳过它们。
     *
     * <p>写完立刻读回时，Redis 主从延迟可能让本副本读到**自己上一版**的值，把刚生效的新阈值
     * 覆盖回旧值（来回抖动）。跳过一次即可避开，且该集合由 {@code remove} 一次性消费、不会增长。</p>
     */
    private final Set<String> recentlyWritten = ConcurrentHashMap.newKeySet();

    /** 共享存储同步的降级告警只打一次，避免每 5 分钟刷屏（同 {@link ScheduledTaskLock} 的做法）。 */
    private final AtomicBoolean syncDegradedWarned = new AtomicBoolean();

    // 是否启用自适应调整
    private volatile boolean adaptiveEnabled = false;

    /**
     * 记录调用成功
     */
    public void recordSuccess(final String instanceId, final String instanceName, final String serviceType) {
        InstanceMetrics metrics = metricsCache.computeIfAbsent(instanceId, 
                k -> new InstanceMetrics(instanceId, instanceName, serviceType));
        metrics.recordSuccess();
    }

    /**
     * 记录调用失败
     */
    public void recordFailure(final String instanceId, final String instanceName, final String serviceType) {
        InstanceMetrics metrics = metricsCache.computeIfAbsent(instanceId,
                k -> new InstanceMetrics(instanceId, instanceName, serviceType));
        metrics.recordFailure();
    }

    /**
     * 设置是否启用自适应调整
     */
    public void setAdaptiveEnabled(final boolean enabled) {
        this.adaptiveEnabled = enabled;
        log.info("自适应阈值调整已{}", enabled ? "启用" : "禁用");
    }

    /**
     * 获取是否启用自适应调整
     */
    public boolean isAdaptiveEnabled() {
        return adaptiveEnabled;
    }

    /**
     * 定时执行阈值评估（每5分钟）。
     *
     * <p><b>#1367：集群内同一时刻只有一个副本执行评估。</b>多副本部署下本方法原本
     * 在每个副本各跑一遍，各自调整、互相覆盖，阈值在副本间长期不一致；这里用
     * {@link ScheduledTaskLock} 串行化，取不到锁的副本直接跳过本轮。</p>
     *
     * <p><b>先取锁、再进入事务</b>：取不到锁就返回，不开任何事务（原先 {@code @Transactional}
     * 挂在本方法上，会把取锁动作也包进事务，且取锁失败时事务已经开启）。评估整体在一个
     * 事务内完成。锁在 {@code finally} 里释放，评估抛异常同样会释放。</p>
     */
    @Scheduled(scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME, fixedRate = EVALUATE_INTERVAL_MS, initialDelay = 60000)
    public void evaluateAndAdjustThresholds() {
        // #1367 后续：所有副本（**含 adaptiveEnabled=false 的**）每轮先从共享存储收敛本地阈值。
        // 这一步必须排在 adaptiveEnabled 判断之前 —— 未开启自适应的副本也要跟着集群的阈值走，
        // 否则集群里仍会有一批副本按各自的旧阈值熔断，「统一阈值体系」就不成立。
        syncThresholdsFromSharedStore();

        if (!adaptiveEnabled) {
            return;
        }

        // 锁的租约按触发周期推导（90%），足以覆盖一次评估的耗时
        final String taskName = "circuitbreaker.adaptive-threshold";
        final ScheduledTaskLock.Lease lease = scheduledTaskLock.acquire(taskName, Duration.ofMillis(EVALUATE_INTERVAL_MS));
        if (lease == null) {
            log.debug("自适应阈值评估正由其他副本执行，本副本跳过");
            return;
        }

        // 本轮调出的阈值；事务提交后再写共享存储，别的副本读到的才是已落库的值
        final Map<String, Integer> adjustedThisRound = new HashMap<>();

        try {
            log.debug("开始执行自适应阈值评估...");

            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                // 1. 持久化当前统计数据
                persistCurrentMetrics();

                // 2. 分析历史数据并调整阈值
                adjustedThisRound.putAll(analyzeAndAdjust());

                // 3. 重置统计数据（开始新的时间窗口）
                resetMetricsCache();
            });

            // 4.（#1367 后续）把本轮结果广播给集群：持锁副本是唯一的写入者，写入因此被锁串行化
            persistThresholdsToSharedStore(adjustedThisRound);

            log.debug("自适应阈值评估完成");
        } catch (Exception e) {
            log.error("自适应阈值评估失败", e);
        } finally {
            lease.close();
        }
    }

    /**
     * 持久化当前统计数据到数据库
     */
    private void persistCurrentMetrics() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime windowStart = now.minusMinutes(5);

        for (InstanceMetrics metrics : metricsCache.values()) {
            if (metrics.getTotalCalls() == 0) {
                continue;
            }

            CircuitBreakerMetricsEntity entity = CircuitBreakerMetricsEntity.builder()
                    .instanceId(metrics.instanceId)
                    .instanceName(metrics.instanceName)
                    .serviceType(metrics.serviceType)
                    .windowStart(windowStart)
                    .windowEnd(now)
                    .totalCalls(metrics.getTotalCalls())
                    .failureCalls(metrics.getFailureCalls())
                    .successCalls(metrics.getSuccessCalls())
                    .failureRate(metrics.getFailureRate())
                    .currentFailureThreshold(getCurrentThreshold(metrics.instanceId))
                    .build();

            metricsRepository.save(entity);
        }
    }

    /**
     * 分析历史数据并调整阈值。
     *
     * @return 本轮**真正调过**的 {@code instanceId -> 新阈值}（供写入共享存储）。阈值未变、
     *         样本不足的实例不在其中 —— 共享表里上一轮写下的值仍然有效，不需要重写
     */
    private Map<String, Integer> analyzeAndAdjust() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime analysisStart = now.minusMinutes(30); // 分析最近30分钟的数据

        List<CircuitBreakerMetricsEntity> recentMetrics = metricsRepository.findByWindowEndBetween(analysisStart, now);

        // 按实例分组统计
        Map<String, AggregatedMetrics> aggregated = aggregateMetrics(recentMetrics);

        // 对每个实例进行阈值调整
        Map<String, Integer> adjusted = new HashMap<>();
        for (Map.Entry<String, AggregatedMetrics> entry : aggregated.entrySet()) {
            String instanceId = entry.getKey();
            AggregatedMetrics agg = entry.getValue();

            Integer newThreshold = adjustThresholdForInstance(instanceId, agg);
            if (newThreshold != null) {
                adjusted.put(instanceId, newThreshold);
            }
        }
        return adjusted;
    }

    /**
     * 聚合统计数据
     */
    private Map<String, AggregatedMetrics> aggregateMetrics(final List<CircuitBreakerMetricsEntity> metricsList) {
        Map<String, AggregatedMetrics> result = new HashMap<>();

        for (CircuitBreakerMetricsEntity entity : metricsList) {
            AggregatedMetrics agg = result.computeIfAbsent(entity.getInstanceId(), 
                    k -> new AggregatedMetrics());

            agg.totalCalls += entity.getTotalCalls() != null ? entity.getTotalCalls() : 0;
            agg.failureCalls += entity.getFailureCalls() != null ? entity.getFailureCalls() : 0;
            agg.successCalls += entity.getSuccessCalls() != null ? entity.getSuccessCalls() : 0;
            agg.sampleCount++;
        }

        return result;
    }

    /**
     * 调整单个实例的阈值。
     *
     * @return 真正调下来的新阈值；未调整（样本不足 / 阈值不变）时返回 {@code null}
     */
    private Integer adjustThresholdForInstance(final String instanceId, final AggregatedMetrics agg) {
        if (agg.totalCalls < 10) {
            // 调用次数太少，不调整
            log.debug("实例 {} 调用次数不足 ({})，跳过阈值调整", instanceId, agg.totalCalls);
            return null;
        }

        double failureRate = (double) agg.failureCalls / agg.totalCalls;
        int currentThreshold = getCurrentThreshold(instanceId);
        int newThreshold = calculateNewThreshold(currentThreshold, failureRate);

        if (newThreshold != currentThreshold) {
            applyThresholdAdjustment(instanceId, currentThreshold, newThreshold, failureRate);
            return newThreshold;
        }
        return null;
    }

    /**
     * 计算新的阈值
     */
    private int calculateNewThreshold(final int currentThreshold, final double failureRate) {
        int newThreshold = currentThreshold;

        if (failureRate < LOW_FAILURE_RATE) {
            // 失败率 < 1%：放宽阈值
            newThreshold = (int) Math.ceil(currentThreshold * RELAX_FACTOR);
        } else if (failureRate < MEDIUM_FAILURE_RATE) {
            // 失败率 1-5%：保持当前阈值
            newThreshold = currentThreshold;
        } else if (failureRate < HIGH_FAILURE_RATE) {
            // 失败率 5-10%：收紧阈值
            newThreshold = (int) Math.ceil(currentThreshold * TIGHTEN_FACTOR);
        } else {
            // 失败率 > 10%：严重收紧阈值
            newThreshold = (int) Math.ceil(currentThreshold * SEVERE_TIGHTEN_FACTOR);
        }

        // 确保在边界范围内
        return Math.max(MIN_FAILURE_THRESHOLD, Math.min(MAX_FAILURE_THRESHOLD, newThreshold));
    }

    /**
     * 应用阈值调整
     */
    private void applyThresholdAdjustment(final String instanceId, final int oldThreshold,
            final int newThreshold, final double failureRate) {
        final String reason = String.format("自适应调整: 失败率 %.2f%%, 阈值 %d -> %d",
                failureRate * 100, oldThreshold, newThreshold);

        log.info("实例 {} 阈值调整: {} -> {}（失败率 {}%）", instanceId,
                oldThreshold, newThreshold, String.format("%.2f", failureRate * 100));

        // v3.5.4（#653）：先真正写进熔断器，再按实际结果落库（此前这里只记日志、DB 永远 applied=false）
        final boolean applied = updateCircuitBreakerThreshold(instanceId, newThreshold);

        metricsRepository.findFirstByInstanceIdOrderByWindowEndDesc(instanceId)
                .ifPresent(entity -> {
                    entity.setAdjustedFailureThreshold(newThreshold);
                    entity.setAdjustmentReason(reason);
                    entity.setAdjustmentApplied(applied);
                    metricsRepository.save(entity);
                });
    }

    /**
     * 获取实例当前阈值
     */
    private int getCurrentThreshold(final String instanceId) {
        Map<String, Object> detail = circuitBreakerManager.getCircuitBreakerDetail(instanceId);
        if (detail != null && detail.containsKey("failureThreshold")) {
            return (Integer) detail.get("failureThreshold");
        }
        return DEFAULT_FAILURE_THRESHOLD;
    }

    /**
     * 更新熔断器阈值
     */
    boolean updateCircuitBreakerThreshold(final String instanceId, final int newThreshold) {
        if (instanceId == null || instanceId.isBlank()) {
            return false;
        }
        try {
            final Map<String, Object> detail = circuitBreakerManager.getCircuitBreakerDetail(instanceId);
            if (detail == null) {
                log.debug("实例 {} 尚无熔断器，阈值 {} 会在创建时通过覆盖表生效", instanceId, newThreshold);
                return circuitBreakerManager.updateFailureThreshold(instanceId, null, newThreshold);
            }
            final int current = ((Number) detail.get("failureThreshold")).intValue();
            if (current == newThreshold) {
                return true;
            }
            // 旧实现只 resetCircuitBreaker，newThreshold 从未写入；而且每个调整周期都会清空一次熔断状态
            final boolean applied = circuitBreakerManager.updateFailureThreshold(instanceId, null, newThreshold);
            if (applied) {
                log.debug("已更新实例 {} 的熔断器阈值: {} -> {}", instanceId, current, newThreshold);
            }
            return applied;
        } catch (RuntimeException e) {
            log.warn("更新实例 {} 熔断器阈值失败: {}", instanceId, e.getMessage());
            return false;
        }
    }

    // ==================== 集群共享阈值（#1367 后续） ====================

    /**
     * 从共享存储读回集群阈值，逐个落到本地熔断器（**所有副本都跑**）。
     *
     * <p>这是「各副本收敛到同一套阈值」的唯一通道：评估被 {@link ScheduledTaskLock} 串行化，
     * 只有持锁副本会算并写；其余副本（以及**没开自适应的**副本）靠本方法跟上。</p>
     *
     * <p><b>fail-open</b>：Redis 缺失 / 读取异常 / 值非法时告警一次并跳过本轮，本地已有阈值
     * 原封不动 —— 宁可暂时不收敛，也不让共享存储故障把本地阈值搅乱。</p>
     *
     * <p>用 {@code updateFailureThreshold} 而不是直接改熔断器，是为了让尚未创建的实例也能在
     * 创建时取到集群阈值（覆盖表 #653 语义）。</p>
     */
    void syncThresholdsFromSharedStore() {
        final ReactiveStringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }

        final List<Map.Entry<Object, Object>> raw;
        try {
            raw = redis.opsForHash()
                    .entries(SHARED_THRESHOLD_KEY)
                    .collectList()
                    .blockOptional(SYNC_TIMEOUT)
                    .orElse(List.of());
        } catch (RuntimeException e) {
            warnSyncDegradedOnce("读取共享阈值异常（" + e.getClass().getSimpleName() + "）");
            return;
        }

        for (final Map.Entry<Object, Object> item : raw) {
            final String instanceId = item.getKey() == null ? null : String.valueOf(item.getKey()).trim();
            final Object rawValue = item.getValue();
            if (instanceId == null || instanceId.isEmpty() || rawValue == null) {
                continue;
            }
            // 本副本刚写进去的条目跳过一次：Redis 主从延迟可能让这里读到上一版的值，
            // 若照单全收会把刚生效的新阈值覆盖回旧值，来回抖动
            if (recentlyWritten.remove(instanceId)) {
                log.debug("实例 {} 的阈值本轮由本副本写入，跳过一次回读", instanceId);
                continue;
            }
            final int threshold;
            try {
                threshold = Integer.parseInt(String.valueOf(rawValue).trim());
            } catch (NumberFormatException e) {
                log.warn("共享阈值表里实例 {} 的值不是合法整数，忽略该条: {}", instanceId, rawValue);
                continue;
            }
            circuitBreakerManager.updateFailureThreshold(instanceId, null, threshold);
        }
    }

    /**
     * 把本轮调出的阈值广播进共享存储（**只有持锁副本**调用）。
     *
     * <p>hash 是累积快照：只写本轮变动的条目，其余保留上一轮的值，因此「本轮没调」不等于
     * 「从共享表里删掉」。Redis 缺失或写失败时跳过并告警一次 —— 集群暂时收敛不了，但本地阈值是对的。</p>
     *
     * @param adjusted 本轮真正调过的 {@code instanceId -> 新阈值}
     */
    private void persistThresholdsToSharedStore(final Map<String, Integer> adjusted) {
        if (adjusted.isEmpty()) {
            return;
        }
        final ReactiveStringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            final Map<String, String> hash = new HashMap<>(adjusted.size());
            for (final Map.Entry<String, Integer> entry : adjusted.entrySet()) {
                hash.put(entry.getKey(), String.valueOf(entry.getValue()));
            }
            redis.opsForHash().putAll(SHARED_THRESHOLD_KEY, hash).block(SYNC_TIMEOUT);
            // 记下写过的条目，让紧接着的那次回读跳过它们（见 syncThresholdsFromSharedStore）
            recentlyWritten.addAll(adjusted.keySet());
        } catch (RuntimeException e) {
            warnSyncDegradedOnce("写入共享阈值异常（" + e.getClass().getSimpleName() + "）");
        }
    }

    /** 共享存储降级只告警一次，避免每 5 分钟刷屏（同 {@link ScheduledTaskLock} 的处理）。 */
    private void warnSyncDegradedOnce(final String reason) {
        if (syncDegradedWarned.compareAndSet(false, true)) {
            log.warn("集群共享阈值同步已降级：{}。多副本部署下各副本的熔断阈值不再收敛，"
                    + "恢复 Redis 后会自动回到统一阈值。", reason);
        } else {
            log.debug("集群共享阈值同步降级（已告警过）：{}", reason);
        }
    }

    /**
     * 重置统计数据缓存
     */
    private void resetMetricsCache() {
        for (InstanceMetrics metrics : metricsCache.values()) {
            metrics.reset();
        }
    }

    /**
     * 获取所有实例的当前统计数据
     */
    public Map<String, InstanceMetrics> getAllMetrics() {
        return new HashMap<>(metricsCache);
    }

    /**
     * 获取单个实例的统计数据
     */
    public InstanceMetrics getMetrics(final String instanceId) {
        return metricsCache.get(instanceId);
    }

    // ==================== 内部类 ====================

    /**
     * 实例统计数据（内存）
     */
    public static class InstanceMetrics {
        private final String instanceId;
        private final String instanceName;
        private final String serviceType;
        private final AtomicLong totalCalls = new AtomicLong(0);
        private final AtomicLong failureCalls = new AtomicLong(0);
        private final AtomicLong successCalls = new AtomicLong(0);
        private final AtomicLong totalResponseTime = new AtomicLong(0);

        public InstanceMetrics(final String instanceId, final String instanceName, final String serviceType) {
            this.instanceId = instanceId;
            this.instanceName = instanceName;
            this.serviceType = serviceType;
        }

        public void recordSuccess() {
            totalCalls.incrementAndGet();
            successCalls.incrementAndGet();
        }

        public void recordFailure() {
            totalCalls.incrementAndGet();
            failureCalls.incrementAndGet();
        }

        public void reset() {
            totalCalls.set(0);
            failureCalls.set(0);
            successCalls.set(0);
            totalResponseTime.set(0);
        }

        public long getTotalCalls() {
            return totalCalls.get();
        }

        public long getFailureCalls() {
            return failureCalls.get();
        }

        public long getSuccessCalls() {
            return successCalls.get();
        }

        public double getFailureRate() {
            long total = totalCalls.get();
            return total > 0 ? (double) failureCalls.get() / total : 0.0;
        }
    }

    /**
     * 聚合统计数据
     */
    private static class AggregatedMetrics {
        long totalCalls = 0;
        long failureCalls = 0;
        long successCalls = 0;
        int sampleCount = 0;
    }
}
