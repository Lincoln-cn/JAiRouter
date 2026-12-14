package org.unreal.modelrouter.router.circuitbreaker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 无锁实现的熔断器
 * 使用 AtomicReference 和 AtomicInteger 实现无锁状态管理
 * 提升并发性能，避免 synchronized 阻塞
 */
public class LockFreeCircuitBreaker implements CircuitBreaker {
    
    private static final Logger logger = LoggerFactory.getLogger(LockFreeCircuitBreaker.class);
    private final String instanceId;

    /**
     * 失败阈值（可运行时更新，#1367 后续）。
     *
     * <p>不再是 {@code final}：集群共享阈值要求换上新阈值时**就地生效**，不能靠重建熔断器
     * —— 重建会清零失败计数，让「已累计的失败」在阈值收敛时凭空消失。用 {@code volatile}
     * 保证更新对判定线程立即可见；判定处 {@code newFailureCount >= failureThreshold} 只读一次，
     * 与 {@link #setFailureThreshold(int)} 之间不需要原子配对。</p>
     */
    private volatile int failureThreshold;
    private final long timeout;
    private final int successThreshold;

    // 使用 AtomicReference 存储状态，实现无锁状态切换
    private final AtomicReference<State> stateRef;
    
    // 使用 AtomicInteger 计数器，避免同步
    private final AtomicInteger failureCount;
    private final AtomicInteger successCount;
    
    // 使用 AtomicLong 记录时间戳
    private final AtomicLong lastFailureTime;

    // issue #1010：最近一次失败详情（原因标识 / 异常类名 / 发生时刻），供 503 响应体与管理端点回显真实失败原因
    private final AtomicReference<FailureDetail> lastFailure;

    // issue #1010：当前熔断打开时刻（0 = 未打开或已重置）
    private final AtomicLong openedAt;

    // #870：半开态只放行一个探测请求。熔断打开到超时后如果全部并发放行，
    // 故障实例会在恢复窗口被重新打满，等于熔断在恢复期失效。
    private final AtomicBoolean halfOpenProbeInFlight;

    // 探测开始时间：探测方异常退出（没回报成功/失败）时，超过 timeout 允许下一轮探测，避免永久拒绝。
    private final AtomicLong halfOpenProbeStartedAt;

    @Autowired(required = false)
    private MetricsCollector metricsCollector;

    public LockFreeCircuitBreaker(final String instanceId, final int failureThreshold,
                                   final long timeout, final int successThreshold) {
        this.instanceId = instanceId;
        this.failureThreshold = failureThreshold;
        this.timeout = timeout;
        this.successThreshold = successThreshold;
        this.stateRef = new AtomicReference<>(State.CLOSED);
        this.failureCount = new AtomicInteger(0);
        this.successCount = new AtomicInteger(0);
        this.lastFailureTime = new AtomicLong(0);
        this.lastFailure = new AtomicReference<>(null);
        this.openedAt = new AtomicLong(0);
        this.halfOpenProbeInFlight = new AtomicBoolean(false);
        this.halfOpenProbeStartedAt = new AtomicLong(0);
    }

    /**
     * 运行时更新失败阈值（#1367 后续，集群共享阈值）。
     *
     * <p><b>只接受正数</b>：{@code <= 0} 视为非法输入，警告后忽略，保留原阈值。</p>
     *
     * <p><b>值不变时静默返回</b>：每 5 分钟一轮的集群同步会反复喂同一批阈值，不该每轮都刷日志。</p>
     *
     * <p><b>不清零失败计数、不改状态</b>：阈值收敛只改变「多少次失败算熔断」这个判定基准，
     * 已累计的失败仍然有效。清零会让阈值收紧时本该立刻打开的熔断器凭空拿到一次宽限。</p>
     *
     * @param threshold 新的失败阈值，必须 &gt; 0
     */
    public void setFailureThreshold(final int threshold) {
        if (threshold <= 0) {
            logger.warn("忽略非法的熔断失败阈值：instanceId={}, threshold={}", instanceId, threshold);
            return;
        }
        final int old = this.failureThreshold;
        if (old == threshold) {
            return;
        }
        this.failureThreshold = threshold;
        logger.info("熔断失败阈值已更新（保留失败计数与状态）：instanceId={}, {} -> {}，failureCount={}",
                instanceId, old, threshold, failureCount.get());
    }

    /**
     * issue #1010：失败详情（reason 沿 triggerReason 的「短标识」风格，如 CONNECT_FAILED）。
     */
    public record FailureDetail(String reason, String exceptionClass, long at) {
    }

    @Override
    public boolean canExecute() {
        State currentState = stateRef.get();
        
        switch (currentState) {
            case CLOSED:
                return true;
                
            case OPEN:
                // 检查是否可以转为半开状态
                long elapsed = System.currentTimeMillis() - lastFailureTime.get();
                if (elapsed >= timeout) {
                    // CAS 操作尝试转为半开状态
                    if (stateRef.compareAndSet(State.OPEN, State.HALF_OPEN)) {
                        successCount.set(0);
                        halfOpenProbeStartedAt.set(System.currentTimeMillis());
                        halfOpenProbeInFlight.set(true);
                        logger.debug("熔断器转为半开状态：instanceId={}, elapsed={}ms", instanceId, elapsed);
                        return true;
                    }
                    // CAS 失败说明状态已被其他线程修改，递归调用重新检查
                    return canExecute();
                }
                return false;
                
            case HALF_OPEN:
                // 只放行一个探测；其余请求快速拒绝，由上层换实例或直接失败
                if (halfOpenProbeInFlight.compareAndSet(false, true)) {
                    halfOpenProbeStartedAt.set(System.currentTimeMillis());
                    return true;
                }
                // 探测方没有回报（异常路径吞掉了 onSuccess/onFailure）时，超过 timeout 允许下一轮探测；
                // #1850: 超时分支也必须只放行一个——用 CAS 抢占时间戳，抢到的那一个更新开始时刻，其余拒绝。
                long startedAt = halfOpenProbeStartedAt.get();
                long now = System.currentTimeMillis();
                return now - startedAt >= timeout
                        && halfOpenProbeStartedAt.compareAndSet(startedAt, now);
                
            default:
                return true;
        }
    }

    /**
     * #1850: 只读可用性——不触发 OPEN → HALF_OPEN、不占用探测名额。
     */
    @Override
    public boolean isAvailable() {
        State currentState = stateRef.get();
        long now = System.currentTimeMillis();
        switch (currentState) {
            case CLOSED:
                return true;
            case OPEN:
                return now - lastFailureTime.get() >= timeout;
            case HALF_OPEN:
                return !halfOpenProbeInFlight.get()
                        || now - halfOpenProbeStartedAt.get() >= timeout;
            default:
                return true;
        }
    }

    @Override
    public void onSuccess() {
        State currentState = stateRef.get();
        
        switch (currentState) {
            case CLOSED:
                failureCount.set(0);
                recordCircuitBreakerEvent("success", "CLOSED");
                break;
                
            case OPEN:
                // 在 OPEN 状态下成功不应该发生，忽略
                break;
                
            case HALF_OPEN:
                halfOpenProbeInFlight.set(false);
                int newSuccessCount = successCount.incrementAndGet();
                if (newSuccessCount >= successThreshold) {
                    // CAS 操作尝试转为关闭状态
                    if (stateRef.compareAndSet(State.HALF_OPEN, State.CLOSED)) {
                        failureCount.set(0);
                        successCount.set(0);
                        logger.info("熔断器恢复正常：instanceId={}, successCount={}", instanceId, newSuccessCount);
                        recordCircuitBreakerEvent("state_change", "CLOSED");
                    } else {
                        // CAS 失败，重置成功计数
                        successCount.set(0);
                    }
                } else {
                    recordCircuitBreakerEvent("success", "HALF_OPEN");
                }
                break;
        }
    }

    @Override
    public void onFailure() {
        onFailure(null, null);
    }

    @Override
    public void onFailure(final String reason, final String exceptionClass) {
        State currentState = stateRef.get();
        long now = System.currentTimeMillis();
        // issue #1010：无论状态如何，先记录最近一次失败详情（成功不清除——恢复后仍可回看「为什么熔断过」）
        lastFailure.set(new FailureDetail(reason, exceptionClass, now));

        switch (currentState) {
            case CLOSED:
                int newFailureCount = failureCount.incrementAndGet();
                lastFailureTime.set(now);

                if (newFailureCount >= failureThreshold) {
                    // CAS 操作尝试转为打开状态
                    if (stateRef.compareAndSet(State.CLOSED, State.OPEN)) {
                        openedAt.set(now);
                        logger.info("熔断器打开：instanceId={}, failureCount={}, failureThreshold={}",
                                instanceId, newFailureCount, failureThreshold);
                        recordCircuitBreakerEvent("state_change", "OPEN");
                    } else {
                        // CAS 失败，重置失败计数
                        failureCount.set(0);
                    }
                } else {
                    logger.debug("熔断器记录失败 (CLOSED 状态): instanceId={}, failureCount={}, failureThreshold={}",
                            instanceId, newFailureCount, failureThreshold);
                }
                break;

            case OPEN:
                lastFailureTime.set(now);
                logger.debug("熔断器记录失败 (OPEN 状态): instanceId={}", instanceId);
                break;

            case HALF_OPEN:
                lastFailureTime.set(now);
                halfOpenProbeInFlight.set(false);
                // 失败则重新进入打开状态
                if (stateRef.compareAndSet(State.HALF_OPEN, State.OPEN)) {
                    openedAt.set(now);
                    logger.info("熔断器重新打开：instanceId={}, failure in HALF_OPEN state", instanceId);
                    recordCircuitBreakerEvent("state_change", "OPEN");
                }
                break;
        }
    }

    @Override
    public State getState() {
        return stateRef.get();
    }

    /**
     * 重置熔断器到初始状态
     */
    public void reset() {
        stateRef.set(State.CLOSED);
        failureCount.set(0);
        successCount.set(0);
        lastFailureTime.set(0);
        // issue #1010：复位同时清空失败详情与打开时刻
        lastFailure.set(null);
        openedAt.set(0);
        halfOpenProbeInFlight.set(false);
        halfOpenProbeStartedAt.set(0);
        logger.info("熔断器已重置：instanceId={}", instanceId);
        recordCircuitBreakerEvent("reset", "CLOSED");
    }

    /**
     * 获取失败计数（用于测试）
     */
    public int getFailureCount() {
        return failureCount.get();
    }

    /**
     * 获取成功计数（用于测试）
     */
    public int getSuccessCount() {
        return successCount.get();
    }

    /**
     * 获取最后失败时间（用于测试）
     */
    public long getLastFailureTime() {
        return lastFailureTime.get();
    }

    /**
     * 记录熔断器指标
     */
    private void recordCircuitBreakerEvent(final String event, final String currentState) {
        if (metricsCollector != null) {
            try {
                metricsCollector.recordCircuitBreaker(instanceId, currentState, event);
            } catch (Exception e) {
                logger.warn("Failed to record circuit breaker metrics: {}", e.getMessage());
            }
        }
    }

    // ==================== v2.0.0 新增功能 ====================

    /**
     * 获取熔断器详细状态信息
     *
     * @return 包含所有状态字段的 Map
     */
    public Map<String, Object> getStateDetail() {
        Map<String, Object> detail = new HashMap<>();
        detail.put("instanceId", instanceId);
        detail.put("state", stateRef.get().name());
        detail.put("failureCount", failureCount.get());
        detail.put("successCount", successCount.get());
        detail.put("lastFailureTime", lastFailureTime.get());
        detail.put("failureThreshold", failureThreshold);
        detail.put("successThreshold", successThreshold);
        detail.put("timeout", timeout);
        detail.put("elapsedTime", System.currentTimeMillis() - lastFailureTime.get());
        // issue #1010：真实失败原因与打开时刻（无失败详情/未打开时为 null/0）
        FailureDetail failureDetail = lastFailure.get();
        detail.put("lastFailureReason", failureDetail != null ? failureDetail.reason() : null);
        detail.put("lastFailureExceptionClass", failureDetail != null ? failureDetail.exceptionClass() : null);
        detail.put("lastFailureAt", failureDetail != null ? failureDetail.at() : null);
        detail.put("openedAt", openedAt.get());
        return detail;
    }

    /**
     * 获取熔断器性能指标
     *
     * @return 包含性能指标的 Map
     */
    public Map<String, Object> getMetrics() {
        Map<String, Object> metrics = new HashMap<>();
        metrics.put("instanceId", instanceId);
        metrics.put("currentState", stateRef.get().name());
        metrics.put("totalFailures", failureCount.get());
        metrics.put("totalSuccesses", successCount.get());
        metrics.put("failureRate", calculateFailureRate());
        metrics.put("avgResponseTime", 0); // 待后续实现
        metrics.put("stateChangedCount", 0); // 待后续实现
        metrics.put("lastStateChangeTime", lastFailureTime.get());
        return metrics;
    }

    /**
     * 计算失败率
     *
     * @return 失败率 (0.0-1.0)
     */
    private double calculateFailureRate() {
        int failures = failureCount.get();
        int successes = successCount.get();
        int total = failures + successes;
        return total > 0 ? (double) failures / total : 0.0;
    }

    /**
     * 持久化熔断器状态到 Map（用于存储到 H2/Redis）
     *
     * @return 包含状态信息的 Map
     */
    public Map<String, Object> persistState() {
        Map<String, Object> stateData = new HashMap<>();
        stateData.put("instanceId", instanceId);
        stateData.put("state", stateRef.get().name());
        stateData.put("failureCount", failureCount.get());
        stateData.put("successCount", successCount.get());
        stateData.put("lastFailureTime", lastFailureTime.get());
        stateData.put("timestamp", System.currentTimeMillis());
        logger.debug("熔断器状态已持久化：instanceId={}, state={}", instanceId, stateRef.get().name());
        return stateData;
    }

    /**
     * 从 Map 恢复熔断器状态
     *
     * @param stateData 包含状态信息的 Map
     */
    public void restoreState(final Map<String, Object> stateData) {
        if (stateData == null || !stateData.containsKey("instanceId")) {
            logger.warn("无效的状态数据，无法恢复熔断器状态");
            return;
        }

        String savedInstanceId = (String) stateData.get("instanceId");
        if (!savedInstanceId.equals(this.instanceId)) {
            logger.warn("实例 ID 不匹配，无法恢复状态：期望={}, 实际={}", this.instanceId, savedInstanceId);
            return;
        }

        try {
            // 恢复状态
            String stateName = (String) stateData.get("state");
            State savedState = State.valueOf(stateName);
            stateRef.set(savedState);

            // 恢复计数器
            if (stateData.containsKey("failureCount")) {
                failureCount.set(((Number) stateData.get("failureCount")).intValue());
            }
            if (stateData.containsKey("successCount")) {
                successCount.set(((Number) stateData.get("successCount")).intValue());
            }
            if (stateData.containsKey("lastFailureTime")) {
                lastFailureTime.set(((Number) stateData.get("lastFailureTime")).longValue());
            }

            logger.info("熔断器状态已恢复：instanceId={}, state={}, failureCount={}, successCount={}",
                    instanceId, savedState, failureCount.get(), successCount.get());
        } catch (Exception e) {
            logger.warn("恢复熔断器状态失败：{}", e.getMessage());
        }
    }
}
