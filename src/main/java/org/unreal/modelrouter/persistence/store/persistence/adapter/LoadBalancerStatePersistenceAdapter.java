package org.unreal.modelrouter.persistence.store.persistence.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.LeastConnectionsLoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.impl.ConsistentHashLoadBalancer;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.persistence.store.persistence.StatePersistenceService;
import org.unreal.modelrouter.persistence.store.persistence.StatePersistenceService.StateType;
import reactor.core.publisher.Mono;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 负载均衡器状态持久化适配器（只读面）。
 *
 * <p><b>当前能力边界（#1650）</b>：本类只提供<b>读取 / 恢复 / 管理</b>能力，
 * 供 {@code StateRecoveryService} 启动恢复与 {@code StatePersistenceManagementController}
 * 管理端点使用。<b>写入链路尚未实现</b> —— 历史上这里有一套
 * {@code saveLoadBalancerState} / {@code onInstanceSelected} / {@code syncPendingStates}
 * 事件驱动写入口，但全仓从未接线，已按 #1650 移除；因此重启时
 * {@code StateType.LOAD_BALANCER} 下通常没有可恢复的数据。
 *
 * <p>若要真正落地「重启后恢复连接计数 / 策略」，需要新的设计：写入点、
 * 同步频率、以及恢复后陈旧计数的收敛策略都要一并定案（见后续 issue），
 * 不能直接把旧方法接上高频请求路径。
 *
 * @author JAiRouter Team
 * @since 2.4.4
 */
@Component
public class LoadBalancerStatePersistenceAdapter {

    private static final Logger logger = LoggerFactory.getLogger(LoadBalancerStatePersistenceAdapter.class);

    private static final String STRATEGY_KEY = "strategy";
    private static final String CONNECTION_COUNTS_KEY = "connectionCounts";
    private static final String TIMESTAMP_KEY = "timestamp";

    @Autowired
    @Qualifier("compositeStatePersistenceServiceImpl")
    private StatePersistenceService persistenceService;



    /**
     * 加载负载均衡器状态
     * 
     * @param serviceType 服务类型
     * @return 状态数据
     */
    public Mono<Map<String, Object>> loadLoadBalancerState(
            final ModelServiceRegistry.ServiceType serviceType) {
        
        String key = serviceType.name().toLowerCase();
        
        return persistenceService.load(StateType.LOAD_BALANCER, key)
                .doOnNext(data -> {
                    if (!data.isEmpty()) {
                        logger.debug("Load balancer state loaded: {} (tier: {})", 
                                serviceType, persistenceService.getTierName());
                    }
                });
    }

    /**
     * 恢复负载均衡器状态
     * 
     * @param serviceType 服务类型
     * @param loadBalancer 负载均衡器实例
     * @return 是否恢复成功
     */
    public Mono<Boolean> restoreLoadBalancerState(
            final ModelServiceRegistry.ServiceType serviceType,
            final LoadBalancer loadBalancer) {
        
        return loadLoadBalancerState(serviceType)
                .flatMap(stateData -> {
                    if (stateData.isEmpty()) {
                        logger.info("No saved state found for load balancer: {}", serviceType);
                        return Mono.just(false);
                    }

                    try {
                        applyLoadBalancerState(loadBalancer, stateData);
                        logger.info("Load balancer state restored: {} (strategy: {})", 
                                serviceType, stateData.get(STRATEGY_KEY));
                        return Mono.just(true);
                    } catch (Exception e) {
                        logger.error("Failed to restore load balancer state: {}", serviceType, e);
                        return Mono.just(false);
                    }
                });
    }

    /**
     * 删除负载均衡器状态
     * 
     * @param serviceType 服务类型
     * @return 删除结果
     */
    public Mono<Boolean> deleteLoadBalancerState(final ModelServiceRegistry.ServiceType serviceType) {
        String key = serviceType.name().toLowerCase();
        
        logger.info("Deleting load balancer state for service: {}", serviceType);
        
        return persistenceService.delete(StateType.LOAD_BALANCER, key)
                .doOnSuccess(deleted ->
                        logger.info("Load balancer state deleted: {} (deleted={})", serviceType, deleted));
    }


    /**
     * 获取所有负载均衡器状态
     * 
     * @return 服务类型 -> 状态数据映射
     */
    public Mono<Map<ModelServiceRegistry.ServiceType, Map<String, Object>>> getAllLoadBalancerStates() {
        return persistenceService.getAllKeys(StateType.LOAD_BALANCER)
                .flatMap(keys -> {
                    Map<String, Map<String, Object>> states = new HashMap<>();
                    for (String key : keys) {
                        Map<String, Object> data = persistenceService
                                .load(StateType.LOAD_BALANCER, key).block(org.unreal.modelrouter.common.util.ReactorTimeouts.BLOCK);
                        if (data != null && !data.isEmpty()) {
                            states.put(key, data);
                        }
                    }

                    // 转换为 ServiceType 映射
                    Map<ModelServiceRegistry.ServiceType, Map<String, Object>> result = 
                            new EnumMap<>(ModelServiceRegistry.ServiceType.class);
                    for (Map.Entry<String, Map<String, Object>> entry : states.entrySet()) {
                        try {
                            ModelServiceRegistry.ServiceType serviceType = 
                                    ModelServiceRegistry.ServiceType.valueOf(entry.getKey().toUpperCase());
                            result.put(serviceType, entry.getValue());
                        } catch (IllegalArgumentException e) {
                            logger.warn("Unknown service type in state: {}", entry.getKey());
                        }
                    }

                    return Mono.just(result);
                });
    }

    /**
     * 清除所有负载均衡器状态
     */
    public Mono<Boolean> clearAllLoadBalancerStates() {
        logger.warn("Clearing all load balancer states");
        return persistenceService.clearAll(StateType.LOAD_BALANCER)
                .doOnSuccess(cleared ->
                        logger.info("All load balancer states cleared: {}", cleared));
    }


    /**
     * 应用负载均衡器状态数据。
     *
     * <p><b>恢复语义（#1674 定案：只恢复可观测信息，不恢复陈旧计数）</b>：
     * 持久化的连接计数是「某个时刻的快照」，重启后各实例的真实在途连接已归零，
     * 把旧计数值套回去会让选择器长期偏向当时负载低的实例，属于制造新的错误。
     * 因此这里<b>丢弃连接计数</b>（计数器由适配器实例从 0 自然重建），只保留
     * 策略/时间戳等诊断信息并打 WARN，让运维知道「快照没有生效」。
     *
     * @param loadBalancer 目标负载均衡器
     * @param stateData    持久化的状态快照
     */
    private void applyLoadBalancerState(final LoadBalancer loadBalancer, final Map<String, Object> stateData) {
        Object counts = stateData.get(CONNECTION_COUNTS_KEY);
        if (counts instanceof Map<?, ?> snapshot && !snapshot.isEmpty()) {
            logger.warn("Discarding stale connection counts from persisted snapshot for {} "
                            + "({} entries); counters restart from zero to avoid skewed selection",
                    loadBalancer.getClass().getSimpleName(), snapshot.size());
        }
        // ConsistentHash 哈希环可动态重建，无需恢复
    }
}
