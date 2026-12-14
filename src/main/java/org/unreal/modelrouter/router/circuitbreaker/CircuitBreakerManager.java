package org.unreal.modelrouter.router.circuitbreaker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.scheduler.Schedulers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.config.event.CircuitBreakerStateChangeEvent;
import org.unreal.modelrouter.router.adapter.metrics.UpstreamFormatAnomalyDetector;
import org.unreal.modelrouter.router.circuitbreaker.monitor.CircuitBreakerMonitorService;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 熔断器管理器
 * 负责管理所有服务实例的熔断器
 */
@Component
public class CircuitBreakerManager {
    private static final Logger logger = LoggerFactory.getLogger(CircuitBreakerManager.class);

    /**
     * #1870：仅当共享 hash 里该字段仍等于本副本发布的值时才删除。
     * 其它副本已把字段刷新成更晚的 until 时保留新值，避免提前恢复。
     */
    private static final DefaultRedisScript<Long> COMPARE_AND_DELETE_HASH_FIELD = new DefaultRedisScript<>(
            "local current = redis.call('HGET', KEYS[1], ARGV[1])\n"
                    + "if current == false then return 1 end\n"
                    + "if current == ARGV[2] then return redis.call('HDEL', KEYS[1], ARGV[1]) end\n"
                    + "return 0",
            Long.class);

    // 默认熔断器配置
    private static final int DEFAULT_FAILURE_THRESHOLD = 5;
    private static final long DEFAULT_TIMEOUT = 60000; // 60秒
    private static final int DEFAULT_SUCCESS_THRESHOLD = 2;

    // 存储所有实例的熔断器
    private final Map<String, CircuitBreaker> circuitBreakers = new ConcurrentHashMap<>();

    // v3.5.4（#653）：自适应阈值按实例覆盖全局配置，在熔断器创建（含重建）时生效
    private final Map<String, Integer> adaptiveFailureThresholds = new ConcurrentHashMap<>();

    // 全局熔断器配置
    private int failureThreshold = DEFAULT_FAILURE_THRESHOLD;
    private long timeout = DEFAULT_TIMEOUT;
    private int successThreshold = DEFAULT_SUCCESS_THRESHOLD;

    // 事件发布器（可选，用于发布状态变化事件）
    private ApplicationEventPublisher eventPublisher;

    // 自适应阈值管理器（可选，通过 setter 注入）
    private AdaptiveThresholdManager adaptiveThresholdManager;

    // 监控服务（可选，通过 setter 注入）
    private CircuitBreakerMonitorService monitorService;

    /** issue #1436: 上游响应格式错误的软摘除检测器（可选，未注入时该能力不生效）。 */
    @Autowired(required = false)
    private UpstreamFormatAnomalyDetector formatAnomalyDetector;

    /** 跨副本熔断打开视图（#1462）：默认关闭，开关见 {@code circuit-breaker.shared-state.enabled}。 */
    private final SharedCircuitBreakerStateView sharedStateView = new SharedCircuitBreakerStateView();

    /** 本副本最近一次发布到共享存储的打开时刻（键 → 解除时刻），用于过期清理。 */
    private final Map<String, Long> publishedOpenUntil = new ConcurrentHashMap<>();

    private static final String SHARED_OPEN_KEY = "jairouter:circuit-breaker:open";

    /** 共享存储读写的阻塞上限，避免 Redis 抖动拖住调度线程（与 {@link AdaptiveThresholdManager} 同量级）。 */
    private static final Duration SHARED_SYNC_TIMEOUT = Duration.ofSeconds(2);

    /** 共享状态对账周期：一个副本打开熔断后，其他副本最多在一个周期后跟上。 */
    private static final long SHARED_RECONCILE_INTERVAL_MS = 5000L;

    @Autowired(required = false)
    private ObjectProvider<ReactiveStringRedisTemplate> redisProvider;

    private volatile boolean sharedStateEnabled = false;

    /** 共享状态最近一次降级告警的时刻，避免 Redis 抖动时每轮都刷 warn。 */
    private volatile long sharedStateDegradedWarnedAt = 0L;

    public CircuitBreakerManager() {
        // 默认构造函数
    }

    /**
     * 设置事件发布器
     * 通过 setter 注入避免循环依赖
     */
    public void setEventPublisher(final ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    /**
     * 设置自适应阈值管理器
     * 通过 setter 注入避免循环依赖
     */
    public void setAdaptiveThresholdManager(final AdaptiveThresholdManager adaptiveThresholdManager) {
        this.adaptiveThresholdManager = adaptiveThresholdManager;
    }

    /**
     * 设置监控服务
     * 通过 setter 注入避免循环依赖
     */
    public void setMonitorService(final CircuitBreakerMonitorService monitorService) {
        this.monitorService = monitorService;
    }

    /**
     * 根据配置初始化熔断器参数
     * @param properties 配置属性
     */
    public void initialize(final ModelRouterProperties properties) {
        if (properties.getCircuitBreaker() != null) {
            ModelRouterProperties.CircuitBreakerConfig config = properties.getCircuitBreaker();
            if (config.getFailureThreshold() != null) {
                this.failureThreshold = config.getFailureThreshold();
            }
            if (config.getTimeout() != null) {
                this.timeout = config.getTimeout();
            }
            if (config.getSuccessThreshold() != null) {
                this.successThreshold = config.getSuccessThreshold();
            }
            if (config.getSharedState() != null) {
                this.sharedStateEnabled = Boolean.TRUE.equals(config.getSharedState().getEnabled());
            }
        }

        logger.info("CircuitBreakerManager initialized with failureThreshold: {}, timeout: {}, successThreshold: {}, "
                        + "sharedStateEnabled: {}",
                this.failureThreshold, this.timeout, this.successThreshold, this.sharedStateEnabled);
    }

    /**
     * 把全局熔断配置的变更应用到已存在的熔断器（#1362）。
     *
     * <p>此前 {@code failureThreshold}/{@code timeout}/{@code successThreshold} 只在
     * {@link #initialize} 与熔断器创建时被拷贝进实例，配置热更新对已存在的熔断器完全无效：
     * 页面回显改了、库也写了，熔断判定仍按旧阈值走。本方法逐项比较后就地更新全局字段，
     * 并重建已存在的熔断器，让它们拿到新的阈值。</p>
     *
     * <p><b>三值都没变时直接返回，不重建</b>——重建会把失败计数清零，
     * 无谓的重建会让「已累计的失败」在每次配置刷新时归零。</p>
     *
     * <p><b>实例级覆盖（#653）不受影响</b>：带 {@code adaptiveFailureThresholds} 覆盖的
     * 熔断器不参与重建，其阈值仍取覆盖值（{@code resolveFailureThreshold} 在重建时刻写入）。
     * <p><b>只重建已关闭的熔断器（#1463）</b>：处于打开/半开状态的实例保留原对象与失败计数——
     * 它们的 {@code timeout}/{@code successThreshold} 仍是旧全局值，等其自然恢复后按需重建即可。
     * 重建打开中的实例等于把「正在生效的熔断」静默解除，代价远大于「参数暂时滞后」。</p>
     *
     * <b>取舍说明（「半新半旧」）</b>：这些熔断器的 {@code timeout}/{@code successThreshold}
     * 仍是上一次重建时的全局值，不跟随本次更新——因为要换上新值只能连状态一起重建，
     * 而重建会清零自适应调整积累的失败计数，代价大于收益。若后续认定这一取舍不可接受，
     * 需要连同实例级覆盖的语义一并重新设计。</p>
     *
     * @param config 新的全局熔断配置；为 {@code null} 时直接返回
     */
    public synchronized void applyConfig(final ModelRouterProperties.CircuitBreakerConfig config) {
        if (config == null) {
            return;
        }

        final boolean failureThresholdChanged = config.getFailureThreshold() != null
                && config.getFailureThreshold().intValue() != this.failureThreshold;
        final boolean timeoutChanged = config.getTimeout() != null
                && config.getTimeout().longValue() != this.timeout;
        final boolean successThresholdChanged = config.getSuccessThreshold() != null
                && config.getSuccessThreshold().intValue() != this.successThreshold;

        if (!failureThresholdChanged && !timeoutChanged && !successThresholdChanged) {
            return;
        }

        final int oldFailureThreshold = this.failureThreshold;
        final long oldTimeout = this.timeout;
        final int oldSuccessThreshold = this.successThreshold;

        if (failureThresholdChanged) {
            this.failureThreshold = config.getFailureThreshold();
        }
        if (timeoutChanged) {
            this.timeout = config.getTimeout();
        }
        if (successThresholdChanged) {
            this.successThreshold = config.getSuccessThreshold();
        }

        final int before = circuitBreakers.size();
        // #1463：只重建「已关闭」的熔断器。处于打开/半开状态的实例保留原对象，
        // 否则一次全局阈值调整就会把正在熔断中的实例清回 CLOSED、失败计数归零。
        final int[] preservedNonClosed = {0};
        circuitBreakers.entrySet().removeIf(entry -> {
            if (adaptiveFailureThresholds.containsKey(entry.getKey())) {
                return false;
            }
            if (entry.getValue().getState() != CircuitBreaker.State.CLOSED) {
                preservedNonClosed[0]++;
                return false;
            }
            return true;
        });
        final int rebuilt = before - circuitBreakers.size();

        logger.info("全局熔断配置已更新（#1362）：failureThreshold {} -> {}，timeout {} -> {}，"
                        + "successThreshold {} -> {}；重建熔断器 {} 个，实例级覆盖 {} 个未受影响，"
                        + "打开/半开状态 {} 个保留未重建",
                oldFailureThreshold, this.failureThreshold,
                oldTimeout, this.timeout,
                oldSuccessThreshold, this.successThreshold,
                rebuilt, adaptiveFailureThresholds.size(), preservedNonClosed[0]);
    }

    /**
     * 获取指定实例的熔断器
     * @param instanceId 实例ID
     * @param instanceUrl 实例URL
     * @return 熔断器实例
     */
    public CircuitBreaker getCircuitBreaker(final String instanceId, final String instanceUrl) {
        // 使用实例ID作为唯一标识符，如果ID为空则使用URL
        String key = resolveKey(instanceId, instanceUrl);

        return circuitBreakers.computeIfAbsent(key,
                k -> new LockFreeCircuitBreaker(k, resolveFailureThreshold(k), timeout, successThreshold));
    }

    /**
     * 按实例更新熔断失败阈值（v3.5.4，#653；#1367 后续改为**就地更新、不再重建**）。
     *
     * <p>阈值写进 {@link #adaptiveFailureThresholds}（供**尚未创建**的熔断器在创建时取用），
     * 同时对**已存在**的熔断器调 {@link LockFreeCircuitBreaker#setFailureThreshold(int)} 直接换上
     * 新阈值。两者都到，才能让「已经在跑的熔断器」和「之后才创建的熔断器」拿到同一个值。</p>
     *
     * <p><b>不再 {@code circuitBreakers.remove(key)} 重建</b>：旧实现在这里丢弃熔断器、下次取用时
     * 重建，等于把该实例的失败计数与状态清零。自适应每 5 分钟调一轮，每轮都清一次的话
     * 「已累计的失败」会凭空消失，监控视图里的实例还会闪没。阈值收敛只改判定基准，不该动计数。</p>
     *
     * <p>实例级覆盖（#653）的语义不变：覆盖值优先生效，全局配置更新（{@link #applyConfig}）
     * 不碰这些实例。</p>
     *
     * @param instanceId 实例 ID
     * @param instanceUrl 实例 URL（instanceId 为空时作为键）
     * @param newFailureThreshold 新的失败阈值，&lt;=0 时忽略
     * @return 是否已接受该调整
     */
    public boolean updateFailureThreshold(final String instanceId, final String instanceUrl,
                                          final int newFailureThreshold) {
        if (newFailureThreshold <= 0) {
            logger.warn("忽略非法的熔断失败阈值: {}", newFailureThreshold);
            return false;
        }
        final String key = resolveKey(instanceId, instanceUrl);
        adaptiveFailureThresholds.put(key, newFailureThreshold);
        final CircuitBreaker existing = circuitBreakers.get(key);
        if (existing instanceof LockFreeCircuitBreaker lockFreeCircuitBreaker) {
            lockFreeCircuitBreaker.setFailureThreshold(newFailureThreshold);
        }
        logger.info("实例 {} 的熔断失败阈值已更新为 {}（就地生效，保留失败计数）", key, newFailureThreshold);
        return true;
    }

    /**
     * 实例键：优先 instanceId，缺失时退化成 instanceUrl（与 {@link #getCircuitBreaker} 一致）。
     */
    private String resolveKey(final String instanceId, final String instanceUrl) {
        String key = instanceId != null && !instanceId.trim().isEmpty() ? instanceId : instanceUrl;
        if (key == null || key.trim().isEmpty()) {
            throw new IllegalArgumentException("Both instanceId and instanceUrl cannot be null or empty");
        }
        return key;
    }

    private int resolveFailureThreshold(final String key) {
        Integer override = adaptiveFailureThresholds.get(key);
        return override != null ? override : failureThreshold;
    }

    /**
     * 记录调用成功
     * @param instanceId 实例ID
     * @param instanceUrl 实例URL
     */
    public void recordSuccess(final String instanceId, final String instanceUrl) {
        recordSuccess(instanceId, instanceUrl, null, null);
    }

    /**
     * 记录调用成功（带实例信息）
     * @param instanceId 实例ID
     * @param instanceUrl 实例URL
     * @param instanceName 实例名称
     * @param serviceType 服务类型
     */
    public void recordSuccess(final String instanceId, final String instanceUrl,
            final String instanceName, final String serviceType) {
        try {
            CircuitBreaker cb = getCircuitBreaker(instanceId, instanceUrl);
            CircuitBreaker.State previousState = cb.getState();
            cb.onSuccess();
            CircuitBreaker.State currentState = cb.getState();
            if (sharedStateEnabled && currentState == CircuitBreaker.State.CLOSED
                    && previousState != CircuitBreaker.State.CLOSED) {
                // #1462：本副本已恢复，立即停止对外发布打开信号（其他副本下一轮对账跟上）
                sharedStateView.clearLocal(resolveKey(instanceId, instanceUrl));
            }
            logger.debug("Recorded success for instance: {}", instanceUrl != null ? instanceUrl : instanceId);

            // 记录到自适应阈值管理器
            if (adaptiveThresholdManager != null) {
                adaptiveThresholdManager.recordSuccess(
                        instanceId != null ? instanceId : instanceUrl,
                        instanceName,
                        serviceType);
            }

            // 记录到监控服务
            if (monitorService != null && cb instanceof LockFreeCircuitBreaker) {
                Map<String, Object> detail = ((LockFreeCircuitBreaker) cb).getStateDetail();
                if (detail != null) {
                    monitorService.recordSuccess(
                            instanceId != null ? instanceId : instanceUrl,
                            instanceName,
                            serviceType,
                            (Integer) detail.getOrDefault("failureCount", 0),
                            (Integer) detail.getOrDefault("successCount", 0));
                }
            }

            // 如果状态发生变化（HALF_OPEN -> CLOSED），发布事件
            if (previousState != currentState) {
                logger.info("熔断器状态变化: instance={}, {} -> {}",
                    instanceUrl != null ? instanceUrl : instanceId, previousState, currentState);
                publishStateChangeEvent(instanceId, instanceUrl, previousState, currentState,
                        "SUCCESS_THRESHOLD", cb);
            }
        } catch (Exception e) {
            logger.warn("Failed to record success for instance: {}",
                    instanceUrl != null ? instanceUrl : instanceId, e);
        }
    }

    /**
     * 记录调用失败
     * @param instanceId 实例ID
     * @param instanceUrl 实例URL
     */
    public void recordFailure(final String instanceId, final String instanceUrl) {
        recordFailure(instanceId, instanceUrl, null, null);
    }

    /**
     * 记录调用失败（带实例信息）
     * @param instanceId 实例ID
     * @param instanceUrl 实例URL
     * @param instanceName 实例名称
     * @param serviceType 服务类型
     */
    public void recordFailure(final String instanceId, final String instanceUrl,
            final String instanceName, final String serviceType) {
        recordFailure(instanceId, instanceUrl, instanceName, serviceType, null, null);
    }

    /**
     * 记录调用失败（带失败详情，issue #1010）：reason/exceptionClass 透传给熔断器，
     * 供 503 响应体与管理端点回显真实失败原因。
     *
     * @param reason 失败原因标识（如错误码 CONNECT_FAILED / TIMEOUT），可空
     * @param exceptionClass 异常类名（如 ConnectException），可空
     * @since v3.8.0
     */
    public void recordFailure(final String instanceId, final String instanceUrl,
            final String instanceName, final String serviceType,
            final String reason, final String exceptionClass) {
        try {
            CircuitBreaker cb = getCircuitBreaker(instanceId, instanceUrl);
            CircuitBreaker.State previousState = cb.getState();
            cb.onFailure(reason, exceptionClass);
            CircuitBreaker.State currentState = cb.getState();
            if (sharedStateEnabled && currentState == CircuitBreaker.State.OPEN
                    && previousState != CircuitBreaker.State.OPEN) {
                // #1462：本副本把实例打开了，把解除时刻广播出去，其他副本下一轮对账跟上
                sharedStateView.markLocalOpen(resolveKey(instanceId, instanceUrl),
                        System.currentTimeMillis() + this.timeout);
            }
            logger.debug("记录调用失败: instance={}, previousState={}, currentState={}",
                instanceUrl != null ? instanceUrl : instanceId, previousState, currentState);

            // 记录到自适应阈值管理器
            if (adaptiveThresholdManager != null) {
                adaptiveThresholdManager.recordFailure(
                        instanceId != null ? instanceId : instanceUrl,
                        instanceName,
                        serviceType);
            }

            // 记录到监控服务
            if (monitorService != null && cb instanceof LockFreeCircuitBreaker) {
                Map<String, Object> detail = ((LockFreeCircuitBreaker) cb).getStateDetail();
                if (detail != null) {
                    monitorService.recordFailure(
                            instanceId != null ? instanceId : instanceUrl,
                            instanceName,
                            serviceType,
                            (Integer) detail.getOrDefault("failureCount", 0),
                            (Integer) detail.getOrDefault("successCount", 0));
                }
            }

            // 如果状态发生变化，记录详细信息并发布事件
            if (previousState != currentState) {
                logger.info("熔断器状态变化: instance={}, {} -> {}",
                    instanceUrl != null ? instanceUrl : instanceId, previousState, currentState);
                publishStateChangeEvent(instanceId, instanceUrl, previousState, currentState,
                        "FAILURE_THRESHOLD", cb);
            }
        } catch (Exception e) {
            logger.warn("记录调用失败时出错: instance={}",
                instanceUrl != null ? instanceUrl : instanceId, e);
        }
    }

    /**
     * 发布状态变化事件
     */
    private void publishStateChangeEvent(
            final String instanceId,
            final String instanceUrl,
            final CircuitBreaker.State previousState,
            final CircuitBreaker.State currentState,
            final String triggerReason,
            final CircuitBreaker cb) {
        if (eventPublisher != null) {
            try {
                String key = instanceId != null && !instanceId.trim().isEmpty() ? instanceId : instanceUrl;
                Integer failureCount = null;
                Integer successCount = null;
                
                if (cb instanceof LockFreeCircuitBreaker) {
                    Map<String, Object> detail = ((LockFreeCircuitBreaker) cb).getStateDetail();
                    if (detail != null) {
                        failureCount = (Integer) detail.get("failureCount");
                        successCount = (Integer) detail.get("successCount");
                    }
                }
                
                CircuitBreakerStateChangeEvent event = CircuitBreakerStateChangeEvent.of(
                        this, key, previousState, currentState, triggerReason, 
                        failureCount, successCount);
                
                eventPublisher.publishEvent(event);
            } catch (Exception e) {
                logger.warn("Failed to publish circuit breaker state change event: {}", e.getMessage());
            }
        }
    }

    /**
     * 检查实例是否可以执行请求
     * @param instanceId 实例ID
     * @param instanceUrl 实例URL
     * @return 是否可以执行
     */
    public boolean canExecute(final String instanceId, final String instanceUrl) {
        try {
            // issue #1436: 上游响应格式错误不计入熔断，由独立检测器按「全局对比」软摘除；
            // 这里先短路，使「格式错误的坏实例」不再进入选择池。
            if (formatAnomalyDetector != null && formatAnomalyDetector.isSuspended(instanceId)) {
                logger.debug("实例因上游响应格式错误被摘除: instance={}",
                        instanceUrl != null ? instanceUrl : instanceId);
                return false;
            }
            CircuitBreaker cb = getCircuitBreaker(instanceId, instanceUrl);
            boolean canExecute = cb.canExecute();
            if (canExecute && sharedStateEnabled
                    && sharedStateView.isOpen(resolveKey(instanceId, instanceUrl), System.currentTimeMillis())) {
                // #1462：本副本自己还没打开，但集群里已有副本报告该实例不可用
                logger.debug("实例被其他副本的熔断信号阻止: instance={}",
                        instanceUrl != null ? instanceUrl : instanceId);
                canExecute = false;
            }
            if (!canExecute) {
                logger.debug("实例被熔断器阻止: instance={}, state={}",
                        instanceUrl != null ? instanceUrl : instanceId, cb.getState());
            } else {
                logger.trace("实例可以执行: instance={}, state={}",
                        instanceUrl != null ? instanceUrl : instanceId, cb.getState());
            }
            return canExecute;
        } catch (Exception e) {
            logger.warn("检查熔断器状态时出错: instance={}",
                    instanceUrl != null ? instanceUrl : instanceId, e);
            // 出错时默认允许执行
            return true;
        }
    }

    /**
     * #1850: 只读可用性判据——过滤/诊断路径使用，不占用 HALF_OPEN 探针名额。
     *
     * <p>与 {@link #canExecute(String, String)} 的差异：</p>
     * <ul>
     *   <li>本地熔断器调用 {@link CircuitBreaker#isAvailable()}（只读，不转 HALF_OPEN）；</li>
     *   <li>共享视图检查仍然生效（其他副本已打开则不可用）。</li>
     * </ul>
     */
    public boolean isAvailable(final String instanceId, final String instanceUrl) {
        try {
            if (formatAnomalyDetector != null && formatAnomalyDetector.isSuspended(instanceId)) {
                return false;
            }
            CircuitBreaker cb = getCircuitBreaker(instanceId, instanceUrl);
            boolean available = cb.isAvailable();
            if (available && sharedStateEnabled
                    && sharedStateView.isOpen(resolveKey(instanceId, instanceUrl), System.currentTimeMillis())) {
                available = false;
            }
            return available;
        } catch (RuntimeException e) {
            logger.warn("检查熔断器可用性时出错: instance={}",
                    instanceUrl != null ? instanceUrl : instanceId, e);
            return true;
        }
    }

    /**
     * 获取实例的熔断器状态
     * @param instanceId 实例ID
     * @param instanceUrl 实例URL
     * @return 熔断器状态
     */
    public CircuitBreaker.State getState(final String instanceId, final String instanceUrl) {
        try {
            CircuitBreaker cb = getCircuitBreaker(instanceId, instanceUrl);
            CircuitBreaker.State state = cb.getState();
            // #1462：其他副本已打开而本副本尚未打开时，展示上也要一致，避免「我这里看是好的」
            if (state == CircuitBreaker.State.CLOSED && sharedStateEnabled
                    && sharedStateView.isOpen(resolveKey(instanceId, instanceUrl), System.currentTimeMillis())) {
                return CircuitBreaker.State.OPEN;
            }
            return state;
        } catch (Exception e) {
            logger.warn("Error getting circuit breaker state for instance: {}",
                    instanceUrl != null ? instanceUrl : instanceId, e);
            return CircuitBreaker.State.CLOSED;
        }
    }

    /**
     * 获取所有熔断器的状态信息
     * @return 熔断器状态映射
     */
    public Map<String, CircuitBreaker.State> getAllCircuitBreakerStates() {
        Map<String, CircuitBreaker.State> states = new ConcurrentHashMap<>();
        final long now = System.currentTimeMillis();
        circuitBreakers.forEach((key, circuitBreaker) -> {
            CircuitBreaker.State state = circuitBreaker.getState();
            // #1462：把其他副本的打开信号也投影进视图
            if (state == CircuitBreaker.State.CLOSED && sharedStateEnabled
                    && sharedStateView.isOpen(key, now)) {
                state = CircuitBreaker.State.OPEN;
            }
            states.put(key, state);
        });
        return states;
    }

    /**
     * 获取指定实例熔断器的详细信息
     * @param instanceId 实例ID
     * @return 熔断器详细信息，如果不存在返回 null
     */
    public Map<String, Object> getCircuitBreakerDetail(final String instanceId) {
        CircuitBreaker cb = circuitBreakers.get(instanceId);
        if (cb instanceof LockFreeCircuitBreaker) {
            return ((LockFreeCircuitBreaker) cb).getStateDetail();
        }
        return null;
    }

    /**
     * 获取所有熔断器的详细信息
     * @return 熔断器详细信息列表
     */
    public Map<String, Map<String, Object>> getAllCircuitBreakerDetails() {
        Map<String, Map<String, Object>> details = new ConcurrentHashMap<>();
        circuitBreakers.forEach((key, circuitBreaker) -> {
            if (circuitBreaker instanceof LockFreeCircuitBreaker) {
                details.put(key, ((LockFreeCircuitBreaker) circuitBreaker).getStateDetail());
            }
        });
        return details;
    }

    /**
     * 移除指定实例的熔断器（下次调用时按最新配置重建）
     *
     * <p>该语义用于「配置已变更，旧的阈值/地址不再适用」的场景：实例更新与熔断配置更新都会调用它。
     * 手动重置请使用 {@link #resetCircuitBreakerInPlace(String)}，后者会把实例保留在监控视图中。</p>
     *
     * @param instanceId 实例ID（UUID）
     * @param instanceUrl 实例URL（仅在 instanceId 为空时作为 key）
     * @return 重置前的状态；该实例没有熔断器时返回 {@code null}
     */
    public CircuitBreaker.State resetCircuitBreaker(final String instanceId, final String instanceUrl) {
        // 与 getCircuitBreaker 保持一致的 key 选择逻辑：优先 instanceId
        String key = instanceId != null && !instanceId.trim().isEmpty() ? instanceId : instanceUrl;
        if (key == null || key.trim().isEmpty()) {
            return null;
        }
        CircuitBreaker removed = circuitBreakers.remove(key);
        // issue #1383: 自适应阈值与熔断器同生命周期，实例 ID 复用时不得把旧阈值带到新实例
        adaptiveFailureThresholds.remove(key);
        clearSharedOpenState(key);
        if (removed != null) {
            CircuitBreaker.State previous = removed.getState();
            logger.info("Removed circuit breaker for instance: key={}, id={}, url={}, previousState={}",
                    key, instanceId, instanceUrl, previous);
            return previous;
        }
        logger.debug("No circuit breaker found to reset: key={}, id={}, url={}", key, instanceId, instanceUrl);
        return null;
    }

    /**
     * 就地重置指定实例的熔断器（保留在监控视图中）
     *
     * <p>与 {@link #resetCircuitBreaker(String, String)} 的区别：不把实例从注册表移除，而是调用
     * {@link LockFreeCircuitBreaker#reset()} 把状态置为 {@code CLOSED} 并清零失败/成功计数，
     * 因此运维在监控页重置后仍能看到该实例（状态为 CLOSED、计数为 0）。</p>
     *
     * @param instanceId 实例ID（UUID）
     * @return 重置前的状态；该实例没有熔断器时返回 {@code null}
     */
    public CircuitBreaker.State resetCircuitBreakerInPlace(final String instanceId) {
        if (instanceId == null || instanceId.trim().isEmpty()) {
            return null;
        }
        CircuitBreaker breaker = circuitBreakers.get(instanceId);
        if (breaker == null) {
            logger.debug("No circuit breaker found to reset in place: id={}", instanceId);
            return null;
        }
        CircuitBreaker.State previous = breaker.getState();
        if (breaker instanceof LockFreeCircuitBreaker lockFreeCircuitBreaker) {
            lockFreeCircuitBreaker.reset();
        }
        // #1577：就地重置同样要清共享打开状态。此前只重置本地状态机，共享视图与 Redis 条目残留，
        // 之后 canExecute/getState 仍投影为 OPEN（最长一个 timeout），管理端「重置」看起来无效。
        clearSharedOpenState(instanceId);
        logger.info("Reset circuit breaker in place: id={}, previousState={}, currentState={}",
                instanceId, previous, breaker.getState());
        return previous;
    }

    /**
     * 清除所有熔断器
     */
    public void clearAllCircuitBreakers() {
        circuitBreakers.clear();
        adaptiveFailureThresholds.clear();
        sharedStateView.clearAll();
        publishedOpenUntil.clear();
        if (sharedStateEnabled) {
            final ReactiveStringRedisTemplate redis = redisTemplate();
            if (redis != null) {
                try {
                    redis.delete(SHARED_OPEN_KEY).block(SHARED_SYNC_TIMEOUT);
                } catch (RuntimeException e) {
                    warnSharedDegraded("清空共享熔断条目：" + e.getClass().getSimpleName());
                }
            }
        }
        logger.info("Cleared all circuit breakers");
    }

    /**
     * 获取熔断器数量
     * @return 熔断器数量
     */
    public int getCircuitBreakerCount() {
        return circuitBreakers.size();
    }

    public ModelRouterProperties.CircuitBreakerConfig getDefaultCircuitBreakerConfig() {
        return new ModelRouterProperties.CircuitBreakerConfig();
    }

    // ---------------------------------------------------------------------------
    // 跨副本熔断状态共享（#1462）
    // ---------------------------------------------------------------------------

    /**
     * 与其他副本对账「谁把谁打开了」。
     *
     * <p>两件事：把本副本因失败打开的熔断（连同解除时刻）写进共享 hash；
     * 再把共享 hash 里的全量快照读回，作为 {@link #canExecute} 的第二道否决。
     * 周期刻意短于最小 {@code timeout}（5s 对 60s 默认值），保证「一个副本打开、其他副本
     * 最多晚一个周期跟上」，而不会在被打开的实例恢复前就把信号丢掉。</p>
     *
     * <p><b>fail-open</b>：Redis 缺失、异常或数据非法时保持本地判定不变，只告警一次
     * （60s 内不重复刷），恢复后自动重新收敛。</p>
     */
    @Scheduled(scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME, fixedDelay = SHARED_RECONCILE_INTERVAL_MS, initialDelay = 15000)
    void reconcileSharedOpenStates() {
        if (!sharedStateEnabled) {
            return;
        }
        final ReactiveStringRedisTemplate redis = redisTemplate();
        if (redis == null) {
            return;
        }
        final long now = System.currentTimeMillis();
        try {
            publishLocalOpen(redis, now);
            dropExpiredPublishedEntries(redis, now);
            adoptRemoteSnapshot(redis, now);
        } catch (RuntimeException e) {
            warnSharedDegraded("对账共享熔断状态：" + e.getClass().getSimpleName());
        }
    }

    private void publishLocalOpen(final ReactiveStringRedisTemplate redis, final long now) {
        final Map<String, Long> publishable = sharedStateView.collectPublishable(now);
        if (publishable.isEmpty()) {
            return;
        }
        final Map<String, String> payload = new HashMap<>();
        publishable.forEach((key, until) -> payload.put(key, String.valueOf(until)));
        redis.opsForHash().putAll(SHARED_OPEN_KEY, payload).block(SHARED_SYNC_TIMEOUT);
        publishedOpenUntil.putAll(publishable);
    }

    private void dropExpiredPublishedEntries(final ReactiveStringRedisTemplate redis, final long now) {
        final List<Map.Entry<String, Long>> expired = publishedOpenUntil.entrySet().stream()
                .filter(entry -> entry.getValue() <= now)
                .map(entry -> Map.entry(entry.getKey(), entry.getValue()))
                .toList();
        if (expired.isEmpty()) {
            return;
        }
        for (final Map.Entry<String, Long> entry : expired) {
            final String breakerKey = entry.getKey();
            final Long publishedUntil = entry.getValue();
            // #1870：无条件 HDEL 会删掉其它副本刚刷新的更晚 until；只删仍等于本副本发布值的字段。
            redis.execute(COMPARE_AND_DELETE_HASH_FIELD, List.of(SHARED_OPEN_KEY),
                            breakerKey, String.valueOf(publishedUntil))
                    .next()
                    .block(SHARED_SYNC_TIMEOUT);
            // 本地记录也只在值未变化时移除，防止删除刚被重新发布的新记录。
            publishedOpenUntil.remove(breakerKey, publishedUntil);
        }
    }

    private void adoptRemoteSnapshot(final ReactiveStringRedisTemplate redis, final long now) {
        final List<Map.Entry<Object, Object>> raw = redis.opsForHash()
                .entries(SHARED_OPEN_KEY)
                .collectList()
                .blockOptional(SHARED_SYNC_TIMEOUT)
                .orElse(List.of());
        final Map<String, Long> snapshot = new HashMap<>();
        for (final Map.Entry<Object, Object> item : raw) {
            if (item.getKey() == null || item.getValue() == null) {
                continue;
            }
            try {
                snapshot.put(String.valueOf(item.getKey()).trim(),
                        Long.parseLong(String.valueOf(item.getValue()).trim()));
            } catch (NumberFormatException e) {
                logger.debug("共享熔断条目值非法，忽略: key={}, value={}", item.getKey(), item.getValue());
            }
        }
        sharedStateView.updateRemote(snapshot, now);
    }

    /**
     * 用一份远端快照重置共享打开视图（包可见，供测试与对账路径复用）。
     *
     * @param snapshot 熔断器键 → 解除时刻（epoch 毫秒）
     * @param now 当前时刻，用于过滤已过期条目
     */
    void applySharedRemoteSnapshot(final Map<String, Long> snapshot, final long now) {
        sharedStateView.updateRemote(snapshot, now);
    }

    /** 本副本的该熔断器被重置：立刻停止发布并从共享 hash 删除，避免其他副本继续按旧信号否决。 */
    private void clearSharedOpenState(final String breakerKey) {
        sharedStateView.clearLocal(breakerKey);
        // #1577：重置是「运维明确要求立刻恢复」，远端视图里的旧条目也要就地清掉，
        // 否则 canExecute/getState 仍投影为 OPEN，直到下一轮对账或过期。
        sharedStateView.clearRemote(breakerKey);
        publishedOpenUntil.remove(breakerKey);
        if (!sharedStateEnabled) {
            return;
        }
        final ReactiveStringRedisTemplate redis = redisTemplate();
        if (redis == null) {
            return;
        }
        // #1578：该路径由同步控制器（实例更新/删除、管理端重置）在 Reactor NIO 线程上调用，
        // 原先的 .block() 会抛 IllegalStateException 被吞成降级告警、Redis 条目不被删除。
        // 改为在 boundedElastic 上异步删除，失败只做限频告警（降级不阻断主流程）。
        redis.opsForHash().remove(SHARED_OPEN_KEY, breakerKey)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(null, e -> warnSharedDegraded("删除共享熔断条目：" + e.getClass().getSimpleName()));
    }

    private ReactiveStringRedisTemplate redisTemplate() {
        final ObjectProvider<ReactiveStringRedisTemplate> provider = redisProvider;
        return provider == null ? null : provider.getIfAvailable();
    }

    private void warnSharedDegraded(final String reason) {
        final long now = System.currentTimeMillis();
        if (now - sharedStateDegradedWarnedAt < 60_000L) {
            return;
        }
        sharedStateDegradedWarnedAt = now;
        logger.warn("熔断状态共享降级（{}）：本轮按本地状态判定，恢复 Redis 后会自动重新收敛。", reason);
    }
}
