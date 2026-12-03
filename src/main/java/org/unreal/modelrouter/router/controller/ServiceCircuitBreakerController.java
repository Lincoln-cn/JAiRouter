package org.unreal.modelrouter.router.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.common.util.SecurityUtils;
import org.unreal.modelrouter.config.core.ServiceConfigManager;
import org.unreal.modelrouter.config.core.dto.CircuitBreakerConfiguration;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.Map;

/**
 * 服务级熔断配置管理控制器
 * 
 * <p>提供熔断配置的查询和更新接口，基于 ServiceConfigManager 进行配置管理。</p>
 * 
 * <p>v2.7.6: 简单配置接口，使用 ServiceConfigManager 统一管理服务级配置</p>
 * 
 * <p>v2.8.0: 重构为RESTful API</p>
 *
 * <p>issue #1363: PUT 原为简化实现（只回显请求体，不落库、不刷缓存、不广播），
 * GET/重启/其他副本都看不到修改。现改为真实持久化：</p>
 * <ol>
 *   <li>{@link ServiceConfigManager#updateServiceConfig} 写 model-router-config 并刷新本机单服务运行时</li>
 *   <li>{@link ConfigVersionManager#saveAsNewVersion} 分配版本号并通过 clusterEventBus 广播</li>
 *   <li>{@link ModelServiceRegistry#refreshFromMergedConfig()} 全量重建本机运行时缓存，熔断配置立即生效</li>
 * </ol>
 * <p>注意：不调用 resetCircuitBreaker 清状态——清状态会让正在恢复的实例重新计数。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/services/{serviceType}/circuitbreaker")
@RequiredArgsConstructor
public class ServiceCircuitBreakerController {

    private final ServiceConfigManager serviceConfigManager;
    private final StoreConfigRepository storeConfigRepository;
    private final ConfigVersionManager configVersionManager;
    private final ModelServiceRegistry modelServiceRegistry;

    /**
     * 获取指定服务的熔断配置
     * 
     * @param serviceType 服务类型
     * @return 熔断配置，无配置时返回空Map
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> getCircuitBreakerConfig(
            @PathVariable final String serviceType) {
        log.debug("Getting circuit breaker config for service: {}", serviceType);

        ServiceConfiguration serviceConfig = serviceConfigManager.getServiceConfiguration(serviceType);
        if (serviceConfig == null) {
            return ResponseEntity.ok(Map.of());
        }

        CircuitBreakerConfiguration circuitBreakerConfig = serviceConfig.circuitBreaker();
        if (circuitBreakerConfig == null) {
            return ResponseEntity.ok(Map.of());
        }

        return ResponseEntity.ok(circuitBreakerConfig.toMap());
    }

    /**
     * 更新指定服务的熔断配置
     * 
     * @param serviceType 服务类型
     * @param circuitBreakerConfig 熔断配置（部分字段可选，null 字段不覆盖已有配置）
     * @return 更新结果
     */
    @PutMapping
    public ResponseEntity<Map<String, Object>> updateCircuitBreakerConfig(
            @PathVariable final String serviceType,
            @RequestBody final Map<String, Object> circuitBreakerConfig) {
        log.info("Updating circuit breaker config for service: {}", serviceType);

        if (circuitBreakerConfig == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        validatePositive(circuitBreakerConfig, "failureThreshold");
        validatePositive(circuitBreakerConfig, "timeout");
        validatePositive(circuitBreakerConfig, "successThreshold");

        // issue #1363：真写链路——落库/刷缓存/广播/本机立即生效，缺一步 GET 或重启后就看不到修改。
        // CircuitBreakerConfiguration.fromMap 的 null 不覆盖语义配合 ConfigMerger 块内合并实现部分更新。
        // 注意（issue #1102 教训）：updates 显式携带 existing.sticky()，避免 merge 丢 sticky 字段；
        // 其余字段传 null，由 merger 的「null 不覆盖」语义保留原值。
        ServiceConfiguration existing = serviceConfigManager.getServiceConfiguration(serviceType);
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "服务配置不存在：" + serviceType);
        }
        ServiceConfiguration updates = new ServiceConfiguration(
                null, null, null, null,
                CircuitBreakerConfiguration.fromMap(circuitBreakerConfig),
                null,
                existing.sticky());

        // ① 写 model-router-config + 刷新本机单服务运行时（ServiceConfigManager 内部 configRepository.save + refreshServiceConfig）
        try {
            serviceConfigManager.updateServiceConfig(serviceType, updates);
        } catch (ServiceConfigManager.NotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }

        // ② 分配版本号 + clusterEventBus 广播 CONFIG_CHANGED（其他副本按版本收敛）
        configVersionManager.saveAsNewVersion(
                storeConfigRepository.getConfigAsMap(),
                "更新熔断配置: " + serviceType,
                SecurityUtils.getCurrentUserId());

        // ③ 广播/刷新：全量重建本机运行时缓存，熔断配置立即生效
        modelServiceRegistry.refreshFromMergedConfig();

        return ResponseEntity.ok(circuitBreakerConfig);
    }

    /**
     * 数值字段校验：请求体中出现的字段必须为正数（其余字段/类型由 fromMap 容错忽略）
     */
    private static void validatePositive(final Map<String, Object> config, final String field) {
        Object value = config.get(field);
        if (value instanceof Number number && number.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " must be > 0");
        }
    }
}
