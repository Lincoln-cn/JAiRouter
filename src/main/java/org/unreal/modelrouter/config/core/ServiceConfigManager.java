package org.unreal.modelrouter.config.core;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ClientErrors;
import org.unreal.modelrouter.common.util.JacksonHelper;
import org.unreal.modelrouter.common.util.SecurityUtils;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.dto.ServiceConfigDTO;
import org.unreal.modelrouter.config.dto.CreateServiceConfigRequest;
import org.unreal.modelrouter.config.dto.UpdateServiceConfigRequest;
import org.unreal.modelrouter.common.dto.LoadBalanceConfig;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceConfigEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.config.sync.converter.ServiceConfigConverter;
import org.unreal.modelrouter.config.sync.merger.ConfigMerger;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.config.sync.validator.ServiceConfigValidator;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import tools.jackson.core.type.TypeReference;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * 服务配置管理器 - 协调层 (Facade)
 *
 * 协调各组件完成服务配置管理：
 * - ServiceConfigValidator: 配置验证
 * - ConfigMerger: 配置合并
 * - ServiceConfigConverter: DTO 转换
 * - ServiceConfigRepository: 数据访问（StoreManager）
 *
 * 同时保留 JPA 数据库操作以支持现有 API。
 *
 * @author JAiRouter Team
 * @since v2.2.6
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ServiceConfigManager {

    // 新组件依赖
    private final ServiceConfigValidator validator;
    private final ConfigMerger merger;
    private final ServiceConfigConverter converter;
    private final StoreConfigRepository configRepository;

    // JPA Repository (保留现有数据库操作)
    private final ServiceConfigRepository jpaRepository;

    // #776: 写入/删除成功后刷新运行时缓存；此前本类只写持久化，运行时按旧配置继续路由
    private final ModelServiceRegistry modelServiceRegistry;

    // issue #1343: 配置变更审计（改动前后值落库）；审计只旁路记录，失败不得影响写入
    private final ConfigChangeAuditService configChangeAuditService;

    // issue #1365: 写路径统一分配配置版本（含集群广播），否则其他副本检测不到变化（轮询按版本号判定）
    private final ConfigVersionManager configVersionManager;

    /** issue #1343: {@code config_change_audit_log.config_type} 的口径值 —— 服务配置。 */
    private static final String AUDIT_CONFIG_TYPE = "SERVICE_CONFIG";

    // ========== API 层方法 (DTO 方式) ==========

    /**
     * 获取所有服务配置 (API 用)
     */
    public List<ServiceConfigDTO> getAllServiceConfigs() {
        List<ServiceConfigEntity> entities = jpaRepository.findAllByIsLatestTrue();
        return entities.stream()
                .map(converter::toDTO)
                .collect(Collectors.toList());
    }

    /**
     * 获取指定服务类型的配置 (API 用)
     */
    public Optional<ServiceConfigDTO> getServiceConfig(final String serviceType) {
        return jpaRepository
                .findFirstByServiceTypeAndIsLatestTrue(serviceType)
                .map(converter::toDTO);
    }

    /**
     * 保存服务配置 (API 用)
     */
    @Transactional
    public ServiceConfigDTO saveServiceConfig(final String serviceType, final CreateServiceConfigRequest request) {
        log.info("保存服务配置：serviceType={}", serviceType);

        // 1. 验证服务类型
        validator.validateServiceType(serviceType);

        // 2. 转换请求为领域对象
        ServiceConfiguration config = converter.fromCreateRequest(request);

        // 3. 验证配置
        validator.validateConfiguration(config);

        // 4. 保存到数据库
        ServiceConfigEntity entity = ServiceConfigEntity.builder()
                .configKey("model-router-config")
                .serviceType(serviceType)
                .adapter(request.getAdapter())
                .loadBalanceType(request.getLoadBalanceType())
                .version(1)
                .isLatest(true)
                .build();

        ServiceConfigEntity saved = jpaRepository.save(entity);
        log.info("服务配置保存成功：id={}", saved.getId());

        // 5. 同步到 StoreManager
        // issue #1374: 双写失败必须向上抛（全局异常处理器映射为 5xx），
        // 否则接口返回 200 而数据库与 StoreManager 状态分叉；@Transactional 下抛出即全链回滚。
        try {
            configRepository.save(serviceType, config);
        } catch (RuntimeException e) {
            throw ClientErrors.api(e, ErrorCode.INTERNAL_ERROR, "同步配置到 StoreManager 失败");
        }

        // 6. #776: 刷新运行时缓存（否则本次进程仍按旧配置路由）
        refreshRuntimeConfig(serviceType);

        // issue #1365: 写后分配配置版本并广播，否则其他副本永远检测不到变化
        saveVersionAndRefresh("保存服务配置: " + serviceType);

        return converter.toDTO(saved);
    }

    /**
     * 删除服务配置 (API 用)
     */
    @Transactional
    public void deleteServiceConfig(final String serviceType) {
        log.info("删除服务配置：serviceType={}", serviceType);

        // 1. 从 StoreManager 删除
        // issue #1374: 删除失败必须向上抛（与保存路径同口径），否则接口返回 200 而删除未在
        // StoreManager 生效、状态分叉；@Transactional 下抛出即全链回滚。
        try {
            configRepository.delete(serviceType);
        } catch (RuntimeException e) {
            throw ClientErrors.api(e, ErrorCode.INTERNAL_ERROR, "从 StoreManager 删除服务配置失败");
        }

        // 2. 从数据库删除
        jpaRepository.deleteAllByServiceType(serviceType);

        // 3. #776: 刷新运行时缓存（服务已不存在 ⇒ 对应缓存条目被移除）
        refreshRuntimeConfig(serviceType);

        // issue #1365: 写后分配配置版本并广播
        saveVersionAndRefresh("删除服务配置: " + serviceType);
    }

    /**
     * 更新服务配置（不含实例）(API 用)
     */
    @Transactional
    public void updateServiceConfig(final String serviceType, final UpdateServiceConfigRequest request) {
        log.info("更新服务配置：serviceType={}, adapter={}", serviceType, request.getAdapter());

        // 1. 获取现有配置（从 StoreManager）
        Optional<ServiceConfiguration> existingOpt = configRepository.findById(serviceType);

        ServiceConfiguration updated;
        if (existingOpt.isPresent()) {
            // 2. 部分更新
            ServiceConfiguration existing = existingOpt.get();
            updated = converter.fromUpdateRequest(existing, request);

            // 3. 验证
            validator.validateConfiguration(updated);

            // 4. 保存到 StoreManager
            configRepository.save(serviceType, updated);
        } else {
            // 创建新配置
            updated = converter.fromUpdateRequest(ServiceConfiguration.defaultConfig(), request);
            validator.validateConfiguration(updated);
            configRepository.save(serviceType, updated);
        }

        // 5. 同步到数据库
        updateDatabaseEntity(serviceType, request);

        // 6. #776: 刷新运行时缓存
        refreshRuntimeConfig(serviceType);

        // issue #1365: 写后分配配置版本并广播
        saveVersionAndRefresh("更新服务配置: " + serviceType);
        log.info("服务配置更新成功：serviceType={}", serviceType);
    }

    // ========== 业务层方法 (领域对象方式) ==========

    /**
     * 获取服务配置 (业务用)
     */
    public ServiceConfiguration getServiceConfiguration(final String serviceType) {
        return configRepository.findById(serviceType)
                .orElseThrow(() -> new NotFoundException("服务配置不存在：" + serviceType));
    }

    /**
     * 获取所有服务配置 (业务用)
     */
    public Map<String, ServiceConfiguration> getAllServiceConfigurations() {
        return configRepository.findAll();
    }

    /**
     * 创建服务配置 (业务用)
     *
     * @param operatorIp 操作人 IP（issue #1433：由 controller 层经 ClientIpResolver 从请求解析，无对端地址时为 "unknown"）
     * @param reason 变更原因（issue #1433：取自请求头 X-Change-Reason，不存在则为 null）
     */
    @Transactional
    public void createService(final String serviceType, final ServiceConfiguration config,
            final String operatorIp, final String reason) {
        log.info("创建服务配置：serviceType={}", serviceType);

        // 1. 验证服务类型
        validator.validateServiceType(serviceType);

        // 2. 验证配置
        validator.validateConfiguration(config);

        // 3. 验证实例
        if (config.instances() != null) {
            validator.validateInstances(config.instances());
        }

        // 4. 检查是否已存在
        if (configRepository.exists(serviceType)) {
            throw new IllegalArgumentException("服务类型已存在：" + serviceType);
        }

        // 5. 保存
        configRepository.save(serviceType, config);
        // issue #1343: 创建审计（改动后值 = 新配置；改动前值不存在，传 null）
        auditSafely(() -> configChangeAuditService.recordConfigCreation(
                serviceType, AUDIT_CONFIG_TYPE, toConfigMap(config),
                SecurityUtils.getCurrentUserId(), operatorIp, reason));
        // 6. #776: 刷新运行时缓存
        refreshRuntimeConfig(serviceType);

        // issue #1365: 写后分配配置版本并广播
        saveVersionAndRefresh("创建服务配置: " + serviceType);
        log.info("服务配置创建成功：serviceType={}", serviceType);
    }

    /**
     * 更新服务配置 (业务用)
     */
    @Transactional
    public ServiceConfiguration updateServiceConfig(
            final String serviceType,
            final ServiceConfiguration updates) {

        log.info("更新服务配置：serviceType={}", serviceType);

        // 1. 获取现有配置
        ServiceConfiguration existing = configRepository.findById(serviceType)
                .orElseThrow(() -> new NotFoundException("服务配置不存在：" + serviceType));

        // 2. 合并配置
        ServiceConfiguration merged = merger.merge(existing, updates);

        // 3. 验证
        validator.validateConfiguration(merged);

        // 4. 验证实例
        if (merged.instances() != null) {
            validator.validateInstances(merged.instances());
        }

        // 5. 保存
        configRepository.save(serviceType, merged);
        // 6. #776: 刷新运行时缓存
        refreshRuntimeConfig(serviceType);

        // issue #1365: 写后分配配置版本并广播
        saveVersionAndRefresh("更新服务配置: " + serviceType);
        log.info("服务配置更新成功：serviceType={}", serviceType);

        return merged;
    }

    /**
     * 删除服务 (业务用)
     *
     * @param operatorIp 操作人 IP（issue #1433：由 controller 层经 ClientIpResolver 从请求解析，无对端地址时为 "unknown"）
     * @param reason 变更原因（issue #1433：取自请求头 X-Change-Reason，不存在则为 null）
     */
    @Transactional
    public void deleteService(final String serviceType, final String operatorIp, final String reason) {
        log.info("删除服务：serviceType={}", serviceType);

        // 1. 检查是否存在（顺带取出被删配置，供变更审计记录「改动前值」，issue #1343）
        ServiceConfiguration deleted = configRepository.findById(serviceType)
                .orElseThrow(() -> new NotFoundException("服务配置不存在：" + serviceType));

        // 2. 删除
        configRepository.delete(serviceType);
        // 3. #776: 刷新运行时缓存（服务已不存在 ⇒ 对应缓存条目被移除）
        refreshRuntimeConfig(serviceType);
        // issue #1365: 写后分配配置版本并广播
        saveVersionAndRefresh("删除服务配置: " + serviceType);
        // issue #1343: 删除审计（改动前值 = 被删配置；改动后值不存在，传 null）
        auditSafely(() -> configChangeAuditService.recordConfigDeletion(
                serviceType, AUDIT_CONFIG_TYPE, toConfigMap(deleted),
                SecurityUtils.getCurrentUserId(), operatorIp, reason));
        log.info("服务删除成功：serviceType={}", serviceType);
    }

    // ==================== 辅助方法 ====================

    /**
     * issue #1365: 服务级配置写路径的统一保存入口（raw Map 形态）。
     *
     * <p>updater 只负责替换目标字段（如 {@code rateLimit}），服务既有的 sticky / circuitBreaker /
     * fallback 等字段原样保留 —— 不用 {@link ConfigMerger} 做整段合并替换，避免 issue #1102
     * 的「丢字段」覆辙。写完统一分配配置版本（含集群广播）并刷新本机运行时，否则其他副本
     * 检测不到变化（{@code JpaStoreManager.saveConfig} 不新增版本行，轮询兜底按版本号判定）。</p>
     *
     * @param serviceType 服务类型（{@code chat} / {@code embedding} 等）
     * @param updater     目标字段替换函数：入参为该服务既有配置 Map 的副本，返回更新后的 Map
     */
    @Transactional
    public void saveServiceConfigRaw(final String serviceType, final UnaryOperator<Map<String, Object>> updater) {
        // issue #1373: 读-改-写整体在 StoreConfigRepository 的 per-key 锁内完成，
        // 与 save/delete/saveRateLimitRaw 共用同一把锁，互相不再丢更新
        configRepository.mutateCurrentConfig(currentConfig -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> services = currentConfig.get("services") instanceof Map
                    ? (Map<String, Object>) currentConfig.get("services")
                    : new HashMap<>();
            Map<String, Object> serviceMap = new HashMap<>();
            if (services.get(serviceType) instanceof Map<?, ?> existingMap) {
                for (Map.Entry<?, ?> entry : existingMap.entrySet()) {
                    serviceMap.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            services.put(serviceType, updater.apply(serviceMap));
            currentConfig.put("services", services);
            return currentConfig;
        });
        // issue #1365: 写后分配配置版本并广播 + 刷新本机运行时
        saveVersionAndRefresh("更新服务配置: " + serviceType);
    }

    /**
     * issue #1365: 写入后把完整主配置交给 {@link ConfigVersionManager#saveAsNewVersion(Map, String, String)}
     * 分配新版本（内部同时写版本行、更新主配置并广播 config.changed 事件），再整体刷新本机运行时。
     *
     * <p>issue #1374 明确保留此处的旁路语义：版本分配与广播是「写入已落库之后」的旁路副作用，
     * 失败只告警不回滚、不把已持久化的写入包装成失败（否则客户端重试会撞上 409/重复创建）。
     * 这与 {@code ServiceInstanceManager.saveVersion}（#1374 起失败改为向上抛、参与事务回滚）有意不同：
     * 那里的版本写入是实例管理事务的一部分，失败必须让调用方感知；这里是 API 写入成功后的独立收尾。</p>
     */
    private void saveVersionAndRefresh(final String description) {
        try {
            Map<String, Object> fullConfig = configRepository.getConfigAsMap();
            configVersionManager.saveAsNewVersion(fullConfig, description, SecurityUtils.getCurrentUserId());
            log.info("版本已保存: {}", description);
            modelServiceRegistry.refreshFromMergedConfig();
            log.info("运行时配置已刷新");
        } catch (RuntimeException e) {
            // issue #1374 有意保留：版本号与广播属旁路副作用，失败不阻断已落库的主配置写入，但必须留痕。
            log.warn("保存版本失败: {}", e.getMessage(), e);
        }
    }

    /**
     * #776: 写入/删除成功后立即刷新运行时缓存，避免「接口返回成功、路由仍按旧配置工作」。
     *
     * <p>刷新精确到单个服务（{@link ModelServiceRegistry#refreshServiceConfig(String)}，沿用 #707
     * 的实现），不重建其它服务的缓存条目；该服务在合并配置里已不存在时（删除路径），对应缓存条目
     * 会被移除，避免已删除的服务继续参与路由。</p>
     *
     * <p>刷新失败不改变写入结果：配置已经落库，这里只补一条错误日志说明「本次写入尚未在运行时生效」，
     * 不把「已持久化」的写入包装成失败（那样客户端重试只会撞上 409/重复创建）。</p>
     *
     * @param serviceType 服务类型（{@code chat} / {@code embedding} 等）
     */
    private void refreshRuntimeConfig(final String serviceType) {
        try {
            final boolean refreshed = modelServiceRegistry.refreshServiceConfig(serviceType);
            if (!refreshed) {
                log.info("运行时缓存中没有该服务的条目（已删除或配置里不含该服务）：serviceType={}", serviceType);
            }
        } catch (RuntimeException e) {
            log.error("服务配置已保存，但运行时缓存刷新失败，本次写入尚未生效：serviceType={}", serviceType, e);
        }
    }

    /**
     * issue #1343: 审计是旁路记录 —— 落库失败只记 warn，绝不反过来打断配置写操作。
     *
     * <p>{@link ConfigChangeAuditService} 实现自身已兜底，这里再包一层是把「审计不影响业务」
     * 的语义钉在调用点上：换一个会抛异常的实现（含测试桩）也拖不垮写入。</p>
     */
    private void auditSafely(final Runnable auditAction) {
        try {
            auditAction.run();
        } catch (RuntimeException e) {
            log.warn("配置变更审计未记录，不影响本次配置写入", e);
        }
    }

    /** issue #1343: {@link ServiceConfiguration} → 审计值 Map（脱敏在审计实现内做）。 */
    private static Map<String, Object> toConfigMap(final ServiceConfiguration config) {
        return config == null
                ? null
                : JacksonHelper.getObjectMapper().convertValue(config, new TypeReference<Map<String, Object>>() { });
    }


    /**
     * 更新数据库实体
     */
    private void updateDatabaseEntity(final String serviceType, final UpdateServiceConfigRequest request) {
        ServiceConfigEntity entity = jpaRepository
                .findFirstByServiceTypeAndIsLatestTrue(serviceType)
                .orElseGet(() -> ServiceConfigEntity.builder()
                        .configKey("model-router-config")
                        .serviceType(serviceType)
                        .version(1)
                        .isLatest(true)
                        .build());

        // 更新适配器
        if (request.getAdapter() != null) {
            entity.setAdapter(request.getAdapter());
        }

        // 更新负载均衡类型
        LoadBalanceConfig lb = request.getLoadBalance();
        if (lb != null && lb.getType() != null) {
            entity.setLoadBalanceType(lb.getType());
        }

        jpaRepository.save(entity);
    }

    /**
     * 未找到异常
     */
    public static class NotFoundException extends RuntimeException {
        public NotFoundException(final String message) {
            super(message);
        }
    }
}
