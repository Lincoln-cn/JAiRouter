package org.unreal.modelrouter.config.core;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.config.event.ConfigSyncEvent;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.config.core.manager.ConfigValidator;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.core.manager.InstanceManager;
import org.unreal.modelrouter.config.core.manager.TracingConfigManager;
import org.unreal.modelrouter.config.dto.UpdateServiceConfigRequest;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.persistence.store.StoreManager;
import org.unreal.modelrouter.monitor.tracing.config.SamplingConfigurationValidator;
import org.unreal.modelrouter.common.util.SecurityUtils;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ClientFacingException;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.unreal.modelrouter.config.core.manager.ConfigComparisonService;
import org.unreal.modelrouter.config.core.service.ConfigQueryService;
import org.unreal.modelrouter.config.core.service.InstanceOperationService;
import org.unreal.modelrouter.config.core.service.ServiceConfigUpdateService;

/**
 * 配置管理服务 - 重构版
 * 
 * 提供完整的服务配置增删改查功能，支持服务、实例的动态管理，支持配置版本管理。
 * 
 * <h2>职责分层</h2>
 * 
 * <h3>【配置协调层】协调器职责，管理配置生命周期</h3>
 * <ul>
 *   <li>postConstructInit() - 初始化配置</li>
 *   <li>setModelServiceRegistry() / setConfigSyncService() - 延迟注入避免循环依赖</li>
 *   <li>saveAsNewVersionIfChanged() - 保存为新版本（委托到 InstanceConfigService）</li>
 *   <li>batchUpdateConfigurations() - 批量更新配置</li>
 *   <li>resetToDefaultConfig() - 重置为默认配置</li>
 *   <li>hasPersistedConfig() - 检查是否有持久化配置</li>
 *   <li>cleanVersion() - 清理版本</li>
 * </ul>
 * 
 * <h3>【配置查询层】提供配置查询功能</h3>
 * <ul>
 *   <li>getAllConfigurations() - 获取所有配置</li>
 *   <li>getAvailableServiceTypes() - 获取可用服务类型</li>
 *   <li>getAvailableModels() - 获取指定服务类型的可用模型</li>
 *   <li>getTraceConfig() - 获取追踪配置</li>
 *   <li>getTracingSamplingConfig() - 获取追踪采样配置</li>
 * </ul>
 * 
 * <h3>【配置更新层】提供配置更新功能</h3>
 * <ul>
 *   <li>updateServiceConfigDto() - 更新服务配置DTO</li>
 *   <li>addServiceInstance() - 添加服务实例（委托到 InstanceConfigService）</li>
 *   <li>batchUpdateServiceInstances() - 批量更新服务实例（委托到 InstanceConfigService）</li>
 *   <li>updateTraceConfig() - 更新追踪配置</li>
 *   <li>deleteTraceConfig() - 删除追踪配置</li>
 *   <li>updateTracingSamplingConfig() - 更新追踪采样配置</li>
 * </ul>
 * 
 * <h2>依赖组件</h2>
 * <ul>
 *   <li>InstanceConfigService - 实例配置管理服务</li>
 *   <li>ConfigMergeService - 配置合并服务</li>
 *   <li>ServiceConfigManager - 服务配置管理器</li>
 *   <li>InstanceManager - 实例管理器</li>
 *   <li>ConfigVersionManager - 配置版本管理器</li>
 *   <li>StoreManager - 存储管理器</li>
 * </ul>
 * 
 * @since v1.0.0
 * @see InstanceConfigService
 * @see ConfigMergeService
 * @see ServiceConfigManager
 * @see InstanceManager
 */
@Service
@DependsOn("jpaDatabaseInitializer")
public class ConfigurationService {

    private static final Logger logger = LoggerFactory.getLogger(ConfigurationService.class);

    /** issue #1343: {@code config_change_audit_log.config_type} 的口径值 —— 服务配置。 */
    private static final String AUDIT_CONFIG_TYPE = "SERVICE_CONFIG";

    /** 主配置在存储层中的键 */
    private static final String CURRENT_CONFIG_KEY = "model-router-config";

    private final StoreManager storeManager;
    private final ConfigConverterHelper configConverterHelper;
    private final ConfigMergeService configMergeService;
    private final ServiceStateManager serviceStateManager;
    private final SamplingConfigurationValidator samplingValidator;
    private final ServiceConfigManager serviceConfigManager;
    private final InstanceManager instanceManager;
    // v1.5.1: 移除 DatabaseConfigService 依赖
    private final ConfigVersionManager configVersionManager;
    private final ConfigValidator configValidator;
    private final TracingConfigManager tracingConfigManager;
    private final ConfigQueryService configQueryService;
    private final InstanceOperationService instanceOperationService;
    private final ServiceConfigUpdateService serviceConfigUpdateService;
    // issue #1343: 配置变更审计（改动前后值落库）；审计只旁路记录，失败不得影响写入
    private final ConfigChangeAuditService configChangeAuditService;
    private ModelServiceRegistry modelServiceRegistry; // 延迟注入避免循环依赖
    // v1.5.6: 配置同步服务，用于版本回滚时同步实例到数据库
    private ConfigSyncService configSyncService;
    private final ConfigComparisonService configComparisonService;

    // v2.12.4: 事件发布器，用于发布配置同步事件
    @Autowired
    private ApplicationEventPublisher eventPublisher;

    // v2.30.0: 实例配置管理服务，从本类提取实例管理方法
    private InstanceConfigService instanceConfigService;

    @Autowired
    public ConfigurationService(final StoreManager storeManager,
                                final ConfigConverterHelper configConverterHelper,
                                final ConfigMergeService configMergeService,
                                final ServiceStateManager serviceStateManager,
                                final SamplingConfigurationValidator samplingValidator,
                                final ServiceConfigManager serviceConfigManager,
                                final InstanceManager instanceManager,
                                final ConfigVersionManager configVersionManager,
                                final ConfigValidator configValidator,
                                final TracingConfigManager tracingConfigManager,
                                final ConfigComparisonService configComparisonService,
                                final ConfigQueryService configQueryService,
                                final InstanceOperationService instanceOperationService,
                                final ServiceConfigUpdateService serviceConfigUpdateService,
                                final ConfigChangeAuditService configChangeAuditService) {
        this.storeManager = storeManager;
        this.configConverterHelper = configConverterHelper;
        this.configMergeService = configMergeService;
        this.serviceStateManager = serviceStateManager;
        this.samplingValidator = samplingValidator;
        this.serviceConfigManager = serviceConfigManager;
        this.instanceManager = instanceManager;
        this.configVersionManager = configVersionManager;
        this.configValidator = configValidator;
        this.tracingConfigManager = tracingConfigManager;
        this.configComparisonService = configComparisonService;
        this.configQueryService = configQueryService;
        this.instanceOperationService = instanceOperationService;
        this.serviceConfigUpdateService = serviceConfigUpdateService;
        this.configChangeAuditService = configChangeAuditService;
        // 版本控制初始化移到 @PostConstruct 中，确保 JpaDatabaseInitializer 先执行
    }

    /**
     * 初始化版本控制（在 JpaDatabaseInitializer 之后执行）
     * v1.5.5: 移到 @PostConstruct 确保初始化顺序正确
     */
    @PostConstruct
    public void postConstructInit() {
        configVersionManager.initializeVersionControl();
    }

    /**
     * 设置ModelServiceRegistry引用 用于避免循环依赖问题
     *
     * @param modelServiceRegistry ModelServiceRegistry实例
     */
    public void setModelServiceRegistry(final ModelServiceRegistry modelServiceRegistry) {
        this.modelServiceRegistry = modelServiceRegistry;
    }

    /**
     * 设置ConfigSyncService引用 用于避免循环依赖问题
     * v1.5.6: 用于版本回滚时同步实例到数据库
     *
     * @param configSyncService ConfigSyncService实例
     */
    @Autowired
    public void setConfigSyncService(final ConfigSyncService configSyncService) {
        this.configSyncService = configSyncService;
    }

    /**
     * 设置InstanceConfigService引用
     * v2.30.0: 实例管理方法已迁移到 InstanceConfigService
     *
     * @param instanceConfigService InstanceConfigService实例
     */
    @Autowired
    public void setInstanceConfigService(final InstanceConfigService instanceConfigService) {
        this.instanceConfigService = instanceConfigService;
    }

    // ==================== 版本管理 ====================
    // v2.28.0: 版本管理方法已迁移到 ConfigVersionManager

    /**
     * 条件性保存为新版本（如果配置发生变化）
     * v2.30.0: 委托到 InstanceConfigService
     *
     * @param config      配置内容
     * @param description 描述信息
     * @param userId      用户ID
     * @return 版本号（如果创建了新版本则返回新版本号，否则返回当前版本号）
     */
    public int saveAsNewVersionIfChanged(final Map<String, Object> config,
                                         final String description, final String userId) {
        return instanceConfigService.saveAsNewVersionIfChanged(config, description, userId);
    }

    // ==================== 查询操作 ====================

    /**
     * 获取所有配置（合并后的最终配置）
     * v2.6.14: 委托到 ConfigQueryService
     *
     * @return 完整配置Map
     */
    public Map<String, Object> getAllConfigurations() {
        return configQueryService.getAllConfigurations();
    }

    /**
     * 获取所有可用服务类型
     * v2.6.14: 委托到 ConfigQueryService
     *
     * @return 服务类型列表
     */
    public Set<String> getAvailableServiceTypes() {
        return configQueryService.getAvailableServiceTypes();
    }

    /**
     * 获取指定服务的所有可用模型名称
     * v2.6.14: 委托到 ConfigQueryService
     *
     * @param serviceType 服务类型
     * @return 模型名称集合
     */
    public Set<String> getAvailableModels(final String serviceType) {
        return configQueryService.getAvailableModels(serviceType);
    }

    // ==================== 服务管理操作 ====================

    /**
     * 使用强类型 DTO 更新服务配置
     * v2.6.15: 委托到 ServiceConfigUpdateService
     *
     * @param operatorIp 操作人 IP（issue #1433：由 controller 层经 ClientIpResolver 从请求解析，无对端地址时为 "unknown"）
     * @param reason 变更原因（issue #1433：取自请求头 X-Change-Reason，不存在则为 null）
     */
    @SuppressWarnings("unchecked")
    public void updateServiceConfigDto(final String serviceType, final UpdateServiceConfigRequest request,
            final String operatorIp, final String reason) {
        logger.info("更新服务配置(DTO)：serviceType={}", serviceType);

        try {
            validateServiceConfigUpdate(serviceType, request);
            // #1658：读-改-写放在存储层行锁内，两个管理员同时改不同服务时不会互相整份覆盖。
            final Map<String, Object>[] previousServiceConfig = new Map[1];
            final Map<String, Object>[] newServiceConfig = new Map[1];
            final Map<String, Object>[] writtenConfig = new Map[1];
            storeManager.updateConfig(CURRENT_CONFIG_KEY, currentConfig -> {
                Map<String, Object> base = currentConfig;
                if (base == null || base.isEmpty()) {
                    base = configMergeService.getDefaultConfig();
                }
                final Map<String, Object> services = instanceConfigService.getServicesFromConfig(base);
                final Map<String, Object> existingServiceConfig =
                        (Map<String, Object>) services.get(serviceType);
                // 委托到 ServiceConfigUpdateService（用副本合并、不就地改旧 Map）
                final Map<String, Object> newConfig =
                        serviceConfigUpdateService.buildServiceConfigUpdate(existingServiceConfig, request);
                services.put(serviceType, newConfig);
                previousServiceConfig[0] = existingServiceConfig;
                newServiceConfig[0] = newConfig;
                writtenConfig[0] = base;
                return base;
            });
            final Map<String, Object> currentConfig = writtenConfig[0];
            final Map<String, Object> existingServiceConfig = previousServiceConfig[0];
            final Map<String, Object> newConfig = newServiceConfig[0];

            // 当前配置已在行锁内写入，这里只追加版本行，避免锁释放后再整份回写覆盖并发改动
            configVersionManager.saveAsNewVersion(
                    currentConfig, "更新服务配置: " + serviceType, SecurityUtils.getCurrentUserId(), false);

            // issue #1343: 更新审计（改动前值 = existingServiceConfig，改动后值 = newConfig）
            // buildServiceConfigUpdate 用副本合并、不就地改旧 Map，两份引用此刻都干净
            auditSafely(() -> configChangeAuditService.recordConfigUpdate(
                    serviceType, AUDIT_CONFIG_TYPE, existingServiceConfig, newConfig,
                    SecurityUtils.getCurrentUserId(), operatorIp, reason));

            // #707: 落库成功后立刻让本机运行时缓存跟上（只重建这一个服务），否则控制台报成功、
            // 路由仍按旧 adapter/LB/限流跑，直到重启才生效
            refreshLocalRuntimeConfig(Collections.singleton(serviceType));

            instanceConfigService.refreshRuntimeConfig();

            logger.info("服务 {} 配置更新成功", serviceType);

        } catch (ClientFacingException e) {
            logger.warn("拒绝非法服务配置更新：serviceType={}, error={}", serviceType, e.getMessage());
            throw e;
        } catch (Exception e) {
            logger.error("更新服务配置失败：serviceType={}, error={}", serviceType, e.getMessage(), e);
            throw new RuntimeException("更新服务配置失败：" + e.getMessage(), e);
        }
    }

    /**
     * issue #2101：先校验合并后的有效限流配置，非法时连存储层更新都不触发。
     *
     * <p>这一步只读取配置并在副本上演练合并，不修改存储或任何共享对象；
     * 真正的写入仍在 {@code updateConfig} 行锁内重新合并且再次校验，
     * 防止校验与写入之间被并发修改。</p>
     */
    @SuppressWarnings("unchecked")
    private void validateServiceConfigUpdate(final String serviceType,
            final UpdateServiceConfigRequest request) {
        if (request == null || request.getRateLimit() == null) {
            return;
        }
        final Map<String, Object> storedConfig = storeManager.getConfig(CURRENT_CONFIG_KEY);
        final Map<String, Object> source = storedConfig == null || storedConfig.isEmpty()
                ? configMergeService.getDefaultConfig()
                : storedConfig;
        final Map<String, Object> snapshot = source == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(source);
        final Map<String, Object> services = instanceConfigService.getServicesFromConfig(snapshot);
        final Map<String, Object> existingServiceConfig =
                (Map<String, Object>) services.get(serviceType);
        serviceConfigUpdateService.buildServiceConfigUpdate(existingServiceConfig, request);
    }

    /**
     * issue #1343: 审计是旁路记录 —— 落库失败只记 warn，绝不反过来打断配置写操作。
     *
     * <p>本类的更新方法整体包在 {@code catch (Exception) → rethrow} 里，审计若抛异常会被
     * 重新包装成「更新服务配置失败」反噬业务，因此调用点必须自带兜底。</p>
     */
    private void auditSafely(final Runnable auditAction) {
        try {
            auditAction.run();
        } catch (RuntimeException e) {
            logger.warn("配置变更审计未记录，不影响本次配置写入", e);
        }
    }

    // ==================== 实例管理操作 ====================

    /**
     * 添加服务实例（优化版本，可选择是否保存为新版本）
     * v2.30.0: 委托到 InstanceConfigService
     *
     * @param serviceType 服务类型
     * @param instanceConfig 实例配置
     */
    public void addServiceInstance(final String serviceType, final ModelRouterProperties.ModelInstance instanceConfig) {
        instanceConfigService.addServiceInstance(serviceType, instanceConfig);
    }

    /**
     * 批量更新服务实例（只创建一个版本）
     * v2.30.0: 委托到 InstanceConfigService
     *
     * @param serviceType 服务类型
     * @param operations  实例操作列表
     */
    public void batchUpdateServiceInstances(final String serviceType, final List<InstanceOperation> operations) {
        instanceConfigService.batchUpdateServiceInstances(serviceType, operations);
    }

    // ==================== 批量操作 ====================

    /**
     * 批量更新配置（自动保存为新版本）
     *
     * @param configs 配置Map
     */
    public void batchUpdateConfigurations(final Map<String, Object> configs) {
        logger.info("批量更新配置，包含 {} 个顶级配置项", configs.size());

        Map<String, Object> currentConfig = instanceConfigService.getCurrentPersistedConfig();

        // #707: 批量负载若整体替换 services 段，写入前存在、写入后消失的服务也要从缓存里摘掉，
        // 因此受影响的服务键 = 写入前 ∪ 写入后
        final Set<String> affectedServiceKeys = new HashSet<>();
        if (configs.containsKey("services")) {
            affectedServiceKeys.addAll(serviceKeysOf(currentConfig));
        }

        // 深度合并配置
        for (Map.Entry<String, Object> entry : configs.entrySet()) {
            currentConfig.put(entry.getKey(), entry.getValue());
        }

        // 保存为新版本并刷新配置
        configVersionManager.saveAsNewVersion(currentConfig);

        if (configs.containsKey("services")) {
            affectedServiceKeys.addAll(serviceKeysOf(currentConfig));
            refreshLocalRuntimeConfig(affectedServiceKeys);
        }

        instanceConfigService.refreshRuntimeConfig();

        logger.info("批量配置更新成功");
    }

    /**
     * 重置配置为YAML默认值
     *
     * @return 重置前配置的备份键；没有持久化配置可备份时返回 {@code null}
     * @throws IllegalStateException 清除持久化配置失败（此时运行时配置不会被刷新）
     */
    public String resetToDefaultConfig() {
        logger.info("重置配置为YAML默认值");

        // 清除持久化配置：失败会抛出，不会继续刷新运行时配置
        final String backupKey = configMergeService.resetToYamlConfig();

        // #707: 持久化配置已被整体清除，所有服务都回落到 YAML —— 这是「整体回退」，
        // 精确刷新按服务生效，不适用于这里，必须整量重读
        refreshLocalRuntimeConfig(null);

        // 刷新运行时配置
        instanceConfigService.refreshRuntimeConfig();

        logger.info("配置已重置为默认值，重置前配置备份键: {}", backupKey);
        return backupKey;
    }

    // ==================== 辅助方法 ====================

    /**
     * #707: 让本机 {@link ModelServiceRegistry} 的运行时缓存与刚写入的持久化配置对齐。
     *
     * <p>只重建本次写入涉及的服务条目（{@link ModelServiceRegistry#refreshServiceConfigs}）：写一个
     * 服务不该重建整张缓存，也不该重新初始化其它服务的负载均衡器。{@code serviceKeys} 为 {@code null}
     * 表示「整体回退/替换」，此时才整量重读（{@link ModelServiceRegistry#refreshFromMergedConfig()}）。</p>
     *
     * @param serviceKeys 本次写入涉及的服务键；{@code null} 表示整量重读
     */
    private void refreshLocalRuntimeConfig(final Collection<String> serviceKeys) {
        if (modelServiceRegistry == null) {
            logger.warn("ModelServiceRegistry 尚未注入，跳过本机运行时缓存刷新：serviceKeys={}", serviceKeys);
            return;
        }
        if (serviceKeys == null) {
            modelServiceRegistry.refreshFromMergedConfig();
            return;
        }
        final Set<String> refreshed = modelServiceRegistry.refreshServiceConfigs(serviceKeys);
        logger.info("本机运行时缓存已按写入刷新：requested={}, refreshed={}", serviceKeys, refreshed);
    }

    /**
     * #707: 取出配置里的服务键（{@code services} 段不是 Map 时返回空集合）。
     */
    @SuppressWarnings("unchecked")
    private Set<String> serviceKeysOf(final Map<String, Object> config) {
        if (config == null || !(config.get("services") instanceof Map)) {
            return Collections.emptySet();
        }
        return new HashSet<>(((Map<String, Object>) config.get("services")).keySet());
    }

    /**
     * 获取当前追踪配置
     * v2.6.14: 委托到 ConfigQueryService
     *
     * @return TraceConfig对象
     */
    public TraceConfig getTraceConfig() {
        return configQueryService.getTraceConfig();
    }

    // ==================== 追踪配置管理 ====================

    /**
     * 更新追踪配置
     * v2.6.15: 委托到 TracingConfigManager
     */
    public void updateTraceConfig(final TraceConfig traceConfig, final boolean createNewVersion) {
        tracingConfigManager.updateTraceConfig(traceConfig.toMap(), createNewVersion);
        instanceConfigService.refreshRuntimeConfig();
    }

    /**
     * 删除追踪配置
     * v2.6.15: 委托到 TracingConfigManager
     */
    public void deleteTraceConfig(final boolean createNewVersion) {
        tracingConfigManager.deleteTraceConfig(createNewVersion);
        instanceConfigService.refreshRuntimeConfig();
    }

    /**
     * 获取追踪采样配置
     * v2.22.0: 委托到 TracingConfigManager
     *
     * @return 采样配置Map
     */
    public Map<String, Object> getTracingSamplingConfig() {
        return tracingConfigManager.getTracingSamplingConfig();
    }

    /**
     * 更新追踪采样配置
     * v2.22.0: 委托到 TracingConfigManager
     *
     * @param samplingConfig 新的采样配置
     * @param createNewVersion 是否创建新版本
     */
    public void updateTracingSamplingConfig(final Map<String, Object> samplingConfig, final boolean createNewVersion) {
        tracingConfigManager.updateTracingSamplingConfig(samplingConfig, createNewVersion);
        instanceConfigService.refreshRuntimeConfig();
    }

    /**
     * 检查是否存在持久化配置
     * v2.6.14: 委托到 ConfigQueryService
     *
     * @return true如果存在持久化配置
     */
    public boolean hasPersistedConfig() {
        return configQueryService.hasPersistedConfig();
    }

    /**
     * 清理版本元数据和历史记录
     * v2.28.0: 委托到 ConfigVersionManager
     */
    public void cleanVersion() {
        configVersionManager.cleanVersion();
    }
}
