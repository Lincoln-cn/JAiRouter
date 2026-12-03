package org.unreal.modelrouter.config.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.core.helper.SensitiveHeaderMasker;
import org.unreal.modelrouter.common.dto.ServiceInstanceDTO;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ClientErrors;
import org.unreal.modelrouter.common.dto.InstanceRateLimitDTO;
import org.unreal.modelrouter.common.dto.InstanceCircuitBreakerDTO;
import org.unreal.modelrouter.config.dto.CreateServiceInstanceRequest;
import org.unreal.modelrouter.persistence.jpa.entity.InstanceCircuitBreakerEntity;
import org.unreal.modelrouter.persistence.jpa.entity.InstanceRateLimitEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceConfigEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;
import org.unreal.modelrouter.persistence.jpa.repository.InstanceCircuitBreakerRepository;
import org.unreal.modelrouter.persistence.jpa.repository.InstanceRateLimitRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.common.util.SecurityUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 服务实例管理器
 * v1.5.2: 使用 JPA 实现服务实例管理，使用 DTO 替代 Map
 * v1.5.3: 添加版本管理支持，同步更新配置表
 * v1.7.1: 添加运行时配置刷新，确保实例变更后立即生效
 */
@Slf4j
@Service
public class ServiceInstanceManager {

    private final ServiceInstanceRepository serviceInstanceRepository;
    private final InstanceRateLimitRepository rateLimitRepository;
    private final InstanceCircuitBreakerRepository circuitBreakerRepository;
    private final ServiceConfigRepository serviceConfigRepository;
    private final ConfigurationService configurationService;
    private final ConfigVersionManager configVersionManager;  // 新增
    private final ModelServiceRegistry modelServiceRegistry;
    private final CircuitBreakerManager circuitBreakerManager;

    /**
     * 适配器注册表，用于在查询时给出「适配器是否已注册」的诊断。
     *
     * <p>用 {@code required = false} 字段注入而不是加构造器参数：这个类有 8 个依赖、
     * 被大量测试直接 new，加参数会波及无关用例。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.unreal.modelrouter.router.adapter.AdapterRegistry adapterRegistry;

    public ServiceInstanceManager(
            final ServiceInstanceRepository serviceInstanceRepository,
            final InstanceRateLimitRepository rateLimitRepository,
            final InstanceCircuitBreakerRepository circuitBreakerRepository,
            final ServiceConfigRepository serviceConfigRepository,
            @Lazy final ConfigurationService configurationService,
            final ConfigVersionManager configVersionManager,
            final ModelServiceRegistry modelServiceRegistry,
            final CircuitBreakerManager circuitBreakerManager) {
        this.serviceInstanceRepository = serviceInstanceRepository;
        this.rateLimitRepository = rateLimitRepository;
        this.circuitBreakerRepository = circuitBreakerRepository;
        this.serviceConfigRepository = serviceConfigRepository;
        this.configurationService = configurationService;
        this.configVersionManager = configVersionManager;
        this.modelServiceRegistry = modelServiceRegistry;
        this.circuitBreakerManager = circuitBreakerManager;
    }

    /**
     * 获取服务下的所有实例
     */
    public List<ServiceInstanceDTO> getInstancesByServiceConfigId(final Long serviceConfigId) {
        return serviceInstanceRepository.findByServiceConfigId(serviceConfigId)
                .stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * 获取所有实例
     */
    public List<ServiceInstanceDTO> getAllInstances() {
        return serviceInstanceRepository.findAll()
                .stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * 获取单个实例
     */
    public Optional<ServiceInstanceDTO> getInstance(final Long id) {
        return serviceInstanceRepository.findById(id)
                .map(this::convertToDTO);
    }

    /**
     * 出站 baseUrl 写入侧校验：把 {@code UrlSecurityValidator} 抛出的 JDK
     * {@link java.lang.SecurityException} 归一为仓库的 {@code SecurityException}（400 + INVALID_BASE_URL）。
     *
     * <p>此前该异常直接冒泡到全局处理器：仓库的处理器只认
     * {@code org.unreal.modelrouter.common.exception.SecurityException}，JDK 那个走兜底分支
     * ⇒ 管理员配了个被拒的地址拿到的是「500 系统异常，请稍后重试」，既看不出原因也不像入参错误（issue #928）。</p>
     */
    private static String safeBaseUrl(final String rawBaseUrl) {
        try {
            return org.unreal.modelrouter.config.core.helper.SsrfGuard.validateOutboundBaseUrl(rawBaseUrl);
        } catch (java.lang.SecurityException ex) {
            throw new org.unreal.modelrouter.common.exception.SecurityException(
                    ex.getMessage(),
                    org.unreal.modelrouter.common.constants.ErrorCode.INVALID_BASE_URL.code(),
                    org.springframework.http.HttpStatus.BAD_REQUEST);
        }
    }

    /**
     * 出站 path 写入侧校验（issue #1280）：实例 path 只能是相对路径。
     *
     * <p>绝对 URL 的 path 会让 Spring 的 URI 构造丢弃 baseUrl、直接把 path 当目标地址，
     * 从而绕过对云元数据等地址的封禁；协议相对地址（{@code //host/...}）与控制字符同理。</p>
     *
     * @throws IllegalArgumentException path 违规（含原因的中文消息）
     */
    private static String safeInstancePath(final String rawPath) {
        return org.unreal.modelrouter.config.core.helper.InstancePathValidator.validateInstancePath(rawPath);
    }

    /**
     * 创建实例
     */
    @Transactional
    public ServiceInstanceDTO createInstance(final Long serviceConfigId, final CreateServiceInstanceRequest request) {
        // R3-P0 SSRF：落库前校验出站 baseUrl
        final String safeBaseUrl = safeBaseUrl(request.getBaseUrl());
        // v2.x: 生成 UUID 作为实例唯一标识符，用于熔断器等组件的 key
        String instanceUuid = java.util.UUID.randomUUID().toString();

        ServiceInstanceEntity entity = ServiceInstanceEntity.builder()
                .serviceConfigId(serviceConfigId)
                .instanceName(request.getName())
                .instanceId(instanceUuid)
                .baseUrl(safeBaseUrl)
                .path(safeInstancePath(request.getPath()))
                .weight(request.getWeight() != null ? request.getWeight() : 1)
                // issue #354：写入侧按词表校验/归一（非 active/inactive ⇒ 400），
                // 不再静默接受 "HEALTHY" 这类会让实例被可用性过滤排除的取值。
                .status(request.getStatus() != null
                        ? org.unreal.modelrouter.common.constants.InstanceStatus
                                .normalizeOrThrow(request.getStatus())
                        : org.unreal.modelrouter.common.constants.InstanceStatus.ACTIVE)
                .healthStatus("UNKNOWN")
                .adapter(request.getAdapter())
                .headers(request.getHeaders())
                .tags(request.getTags())
                .build();

        ServiceInstanceEntity saved = serviceInstanceRepository.save(entity);
        log.info("Created service instance: {} for config: {}", saved.getId(), serviceConfigId);
        
        // 保存版本
        saveVersion("添加服务实例: " + request.getName());
        
        return convertToDTO(saved);
    }

    /**
     * 更新实例
     * v2.x: 更新实例时重置熔断器状态（使用正确的 instanceId）
     */
    @Transactional
    public ServiceInstanceDTO updateInstance(final Long id, final CreateServiceInstanceRequest request) {
        ServiceInstanceEntity entity = serviceInstanceRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Instance not found: " + id));

        String instanceName = entity.getInstanceName();

        if (request.getName() != null) {
            entity.setInstanceName(request.getName());
        }
        if (request.getBaseUrl() != null) {
            // R3-P0 SSRF
            entity.setBaseUrl(safeBaseUrl(request.getBaseUrl()));
        }
        if (request.getPath() != null) {
            // issue #1280：path 只能是相对路径，落库前校验
            entity.setPath(safeInstancePath(request.getPath()));
        }
        if (request.getWeight() != null) {
            entity.setWeight(request.getWeight());
        }
        if (request.getStatus() != null) {
            // issue #354：更新路径同样校验/归一（原先只做 toUpperCase ⇒ 非法值静默落库）
            entity.setStatus(org.unreal.modelrouter.common.constants.InstanceStatus
                    .normalizeOrThrow(request.getStatus()));
        }
        if (request.getAdapter() != null) {
            entity.setAdapter(request.getAdapter());
        }
        if (request.getHeaders() != null) {
            // issue #1053：管理台会把读面的掩码回填到编辑表单再整份提交，
            // 这里把「等于库里原值掩码」的项还原为原值，避免掩码覆盖真实凭证。
            entity.setHeaders(SensitiveHeaderMasker.preserveMasked(request.getHeaders(), entity.getHeaders()));
        }
        if (request.getTags() != null) {
            entity.setTags(request.getTags());
        }

        ServiceInstanceEntity saved = serviceInstanceRepository.save(entity);
        log.info("Updated service instance: {}", id);

        // 重置该实例的熔断器状态
        // 使用 entity.getInstanceId()（UUID）而不是数据库 ID
        String circuitBreakerKey = saved.getInstanceId() != null ? saved.getInstanceId() : String.valueOf(id);
        String instanceUrl = saved.getBaseUrl() + saved.getPath();
        circuitBreakerManager.resetCircuitBreaker(circuitBreakerKey, instanceUrl);
        log.info("Reset circuit breaker for updated instance: dbId={}, instanceId={}, url={}", 
                id, circuitBreakerKey, instanceUrl);

        // 保存版本
        saveVersion("更新服务实例: " + instanceName);

        return convertToDTO(saved);
    }

    /**
     * 删除实例
     */
    @Transactional
    public void deleteInstance(final Long id) {
        // 获取实例名称用于版本描述
        ServiceInstanceEntity entity = serviceInstanceRepository.findById(id)
                .orElse(null);
        String instanceName = entity != null ? entity.getInstanceName() : String.valueOf(id);
        
        // 同时删除关联的限流器和熔断器配置
        rateLimitRepository.deleteByInstanceId(id);
        circuitBreakerRepository.deleteByInstanceId(id);
        serviceInstanceRepository.deleteById(id);

        // 内存里的熔断器也要移除（issue #1086）：只删数据库配置时，
        // CircuitBreakerManager 的注册表仍留着该实例，`/circuit-breaker/states`
        // 会持续回显已删除实例（实测删除两个实例后仍返回 5 条），运维据此会误判实例还在。
        if (entity != null && circuitBreakerManager != null) {
            circuitBreakerManager.resetCircuitBreaker(entity.getInstanceId(), entity.getBaseUrl());
        }

        log.info("Deleted service instance: {}", id);
        
        // 保存版本
        saveVersion("删除服务实例: " + instanceName);
    }

    /**
     * 更新健康状态
     */
    @Transactional
    public void updateHealthStatus(final Long id, final String healthStatus, final String errorMessage) {
        serviceInstanceRepository.findById(id).ifPresent(entity -> {
            entity.setHealthStatus(healthStatus);
            entity.setErrorMessage(errorMessage);
            serviceInstanceRepository.save(entity);
        });
    }

    // ==================== 限流器配置管理 ====================

    /**
     * 实例标识解析结果：数据库主键（内部关联用）+ 稳定 UUID（对外标识）。
     */
    public record InstanceRef(Long entityId, String instanceUuid) {
    }

    /**
     * 把调用方传入的实例标识解析为 {@link InstanceRef}。双轨兼容（issue #1009）：
     * <ul>
     *   <li>UUID —— 与 {@code service_instance.instance_id} 列比对（v3.8.0 起的规范形态）；</li>
     *   <li>纯数字 —— 数据库主键（v2.5~v3.7 的历史 API 形态），保留兼容旧调用方。</li>
     * </ul>
     * 历史数据 {@code instance_id} 为空时 {@code instanceUuid} 回退为主键的字符串形式。
     */
    public Optional<InstanceRef> resolveInstanceRef(final String rawInstanceId) {
        if (rawInstanceId == null || rawInstanceId.trim().isEmpty()) {
            return Optional.empty();
        }
        final String trimmed = rawInstanceId.trim();
        final Optional<ServiceInstanceEntity> entity;
        if (trimmed.chars().allMatch(Character::isDigit)) {
            final long id;
            try {
                id = Long.parseLong(trimmed);
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
            entity = serviceInstanceRepository.findById(id);
        } else {
            entity = serviceInstanceRepository.findByInstanceId(trimmed);
        }
        return entity.map(e -> new InstanceRef(e.getId(),
                e.getInstanceId() != null ? e.getInstanceId() : String.valueOf(e.getId())));
    }

    /**
     * 主键 → 对外 UUID（历史 instance_id 为空时回退主键字符串）。
     */
    private String instanceUuidOf(final Long entityId) {
        return serviceInstanceRepository.findById(entityId)
                .map(e -> e.getInstanceId() != null ? e.getInstanceId() : String.valueOf(e.getId()))
                .orElse(String.valueOf(entityId));
    }

    /**
     * 获取实例的限流器配置
     */
    public Optional<InstanceRateLimitDTO> getRateLimitConfig(final Long instanceId) {
        return rateLimitRepository.findByInstanceId(instanceId)
                .map(rateLimit -> convertRateLimitToDTO(rateLimit, instanceUuidOf(instanceId)));
    }

    /**
     * 保存或更新限流器配置
     */
    @Transactional
    public InstanceRateLimitDTO saveRateLimitConfig(final Long instanceId, final InstanceRateLimitDTO dto) {
        // 确保实例存在
        if (!serviceInstanceRepository.existsById(instanceId)) {
            throw new RuntimeException("Instance not found: " + instanceId);
        }

        InstanceRateLimitEntity entity = rateLimitRepository
                .findByInstanceId(instanceId)
                .orElse(InstanceRateLimitEntity.builder()
                        .instanceId(instanceId)
                        .enabled(false)
                        .algorithm("token-bucket")
                        .capacity(100)
                        .rate(10)
                        .scope("instance")
                        .clientIpEnable(false)
                        .build());

        // 更新字段
        if (dto.getEnabled() != null) {
            entity.setEnabled(dto.getEnabled());
        }
        if (dto.getAlgorithm() != null) {
            entity.setAlgorithm(dto.getAlgorithm());
        }
        if (dto.getCapacity() != null) {
            entity.setCapacity(dto.getCapacity());
        }
        if (dto.getRate() != null) {
            entity.setRate(dto.getRate());
        }
        if (dto.getScope() != null) {
            entity.setScope(dto.getScope());
        }
        if (dto.getKey() != null) {
            entity.setRateLimitKey(dto.getKey());
        }
        if (dto.getClientIpEnable() != null) {
            entity.setClientIpEnable(dto.getClientIpEnable());
        }

        // issue #1364: capacity/rate 必须为正数，0/负值会让限流行为未定义
        if (entity.getCapacity() == null || entity.getCapacity() <= 0) {
            throw new IllegalArgumentException("capacity 必须为正数");
        }
        if (entity.getRate() == null || entity.getRate() <= 0) {
            throw new IllegalArgumentException("rate 必须为正数");
        }

        InstanceRateLimitEntity saved = rateLimitRepository.save(entity);
        log.info("Saved rate limit config for instance: {}", instanceId);
        // issue #1364: 保存后写入新版本，让热改立即进入版本流程（运行时读 instances[].rateLimit）
        saveVersion("更新实例限流配置: " + instanceId);
        return convertRateLimitToDTO(saved, instanceUuidOf(instanceId));
    }

    /**
     * 删除限流器配置
     */
    @Transactional
    public void deleteRateLimitConfig(final Long instanceId) {
        rateLimitRepository.deleteByInstanceId(instanceId);
        log.info("Deleted rate limit config for instance: {}", instanceId);
    }

    // ==================== 熔断器配置管理 ====================

    /**
     * 获取实例的熔断器配置
     */
    public Optional<InstanceCircuitBreakerDTO> getCircuitBreakerConfig(final Long instanceId) {
        return circuitBreakerRepository.findByInstanceId(instanceId)
                .map(cb -> convertCircuitBreakerToDTO(cb, instanceUuidOf(instanceId)));
    }

    /**
     * 保存或更新熔断器配置
     * issue #1364: 只更新配置、写入新版本，不再重置内存中的熔断器状态（配置变更≠故障恢复）
     */
    @Transactional
    public InstanceCircuitBreakerDTO saveCircuitBreakerConfig(
            final Long instanceId, final InstanceCircuitBreakerDTO dto) {
        // 确保实例存在
        if (!serviceInstanceRepository.existsById(instanceId)) {
            throw new RuntimeException("Instance not found: " + instanceId);
        }

        InstanceCircuitBreakerEntity entity = circuitBreakerRepository
                .findByInstanceId(instanceId)
                .orElse(InstanceCircuitBreakerEntity.builder()
                        .instanceId(instanceId)
                        .enabled(false)
                        .failureThreshold(5)
                        .timeoutMs(60000)
                        .successThreshold(2)
                        .build());

        // 更新字段
        if (dto.getEnabled() != null) {
            entity.setEnabled(dto.getEnabled());
        }
        if (dto.getFailureThreshold() != null) {
            entity.setFailureThreshold(dto.getFailureThreshold());
        }
        if (dto.getTimeout() != null) {
            entity.setTimeoutMs(dto.getTimeout());
        }
        if (dto.getSuccessThreshold() != null) {
            entity.setSuccessThreshold(dto.getSuccessThreshold());
        }

        // issue #1364: 阈值必须为正数，0/负值会让熔断行为未定义
        if (entity.getFailureThreshold() == null || entity.getFailureThreshold() <= 0) {
            throw new IllegalArgumentException("failureThreshold 必须为正数");
        }
        if (entity.getTimeoutMs() == null || entity.getTimeoutMs() <= 0) {
            throw new IllegalArgumentException("timeout 必须为正数");
        }
        if (entity.getSuccessThreshold() == null || entity.getSuccessThreshold() <= 0) {
            throw new IllegalArgumentException("successThreshold 必须为正数");
        }

        InstanceCircuitBreakerEntity saved = circuitBreakerRepository.save(entity);
        log.info("Saved circuit breaker config for instance: {}", instanceId);

        // issue #1364: 保存后写入新版本，让热改立即进入版本流程（运行时读 instances[].circuitBreaker）
        saveVersion("更新实例熔断配置: " + instanceId);

        String parentUuid = instanceUuidOf(instanceId);
        return convertCircuitBreakerToDTO(saved, parentUuid);
    }

    /**
     * 删除熔断器配置
     */
    @Transactional
    public void deleteCircuitBreakerConfig(final Long instanceId) {
        circuitBreakerRepository.deleteByInstanceId(instanceId);
        log.info("Deleted circuit breaker config for instance: {}", instanceId);
    }

    // ==================== 转换方法 ====================

    /**
     * 实例的适配器是否已注册。注册表不可用时返回 {@code null}（未知，不误报）。
     */
    private Boolean resolveAdapterResolved(final String adapter) {
        if (adapterRegistry == null) {
            return null;
        }
        if (adapter == null || adapter.isBlank()) {
            return false;
        }
        return adapterRegistry.isAdapterSupported(adapter);
    }

    /**
     * 适配器未解析时给界面的一句话说明；正常时返回 {@code null}。
     */
    private String describeAdapterWarning(final String adapter) {
        if (adapterRegistry == null) {
            return null;
        }
        if (adapter == null || adapter.isBlank()) {
            return "实例没有生效的适配器，请求会在转发阶段失败；请在 model.services.<type>.adapter 或实例级 adapter 上配置";
        }
        if (!adapterRegistry.isAdapterSupported(adapter)) {
            return "适配器 '" + adapter + "' 未注册，请求会在转发阶段失败；可用适配器: "
                    + adapterRegistry.getBuiltinAdapterNames();
        }
        return null;
    }

    private ServiceInstanceDTO convertToDTO(final ServiceInstanceEntity entity) {
        // issue #1009：instanceId 统一为 UUID（与 service_instance.instance_id 列一致）；
        // 历史数据 instance_id 为空时回退为主键字符串（与运行时熔断器键的回退形态一致）。
        ServiceInstanceDTO dto = ServiceInstanceDTO.builder()
                .id(entity.getId())
                .instanceId(entity.getInstanceId() != null ? entity.getInstanceId() : String.valueOf(entity.getId()))
                .serviceConfigId(entity.getServiceConfigId())
                .name(entity.getInstanceName())
                .baseUrl(entity.getBaseUrl())
                .path(entity.getPath())
                .weight(entity.getWeight())
                .status(entity.getStatus())
                .healthStatus(entity.getHealthStatus())
                .errorMessage(entity.getErrorMessage())
                .adapter(entity.getAdapter())
                .adapterResolved(resolveAdapterResolved(entity.getAdapter()))
                .adapterWarning(describeAdapterWarning(entity.getAdapter()))
                // issue #1053：读面只回显敏感头的掩码值 —— 该端点只需 config:instances:read，
                // 而该权限同时授予 USER 与 VIEWER，明文回显等于把上游供应商凭证发给普通登录用户。
                .headers(SensitiveHeaderMasker.mask(entity.getHeaders()))
                .tags(entity.getTags())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();

        // 加载限流器配置
        rateLimitRepository.findByInstanceId(entity.getId())
                .ifPresent(rateLimit -> dto.setRateLimit(convertRateLimitToDTO(rateLimit, dto.getInstanceId())));

        // 加载熔断器配置
        circuitBreakerRepository.findByInstanceId(entity.getId())
                .ifPresent(cb -> dto.setCircuitBreaker(convertCircuitBreakerToDTO(cb, dto.getInstanceId())));

        return dto;
    }

    private InstanceRateLimitDTO convertRateLimitToDTO(final InstanceRateLimitEntity entity, final String instanceUuid) {
        return InstanceRateLimitDTO.builder()
                .id(entity.getId())
                .instanceId(instanceUuid)
                .enabled(entity.getEnabled())
                .algorithm(entity.getAlgorithm())
                .capacity(entity.getCapacity())
                .rate(entity.getRate())
                .scope(entity.getScope())
                .key(entity.getRateLimitKey())
                .clientIpEnable(entity.getClientIpEnable())
                .build();
    }

    private InstanceCircuitBreakerDTO convertCircuitBreakerToDTO(final InstanceCircuitBreakerEntity entity,
            final String instanceUuid) {
        InstanceCircuitBreakerDTO.InstanceCircuitBreakerDTOBuilder builder = InstanceCircuitBreakerDTO.builder()
                .id(entity.getId())
                .instanceId(instanceUuid)
                .enabled(entity.getEnabled())
                .failureThreshold(entity.getFailureThreshold())
                .timeout(entity.getTimeoutMs())
                .successThreshold(entity.getSuccessThreshold());
        // issue #1010：叠加运行时熔断状态与最近真实失败原因（配置 + 运行时一并暴露）
        try {
            Map<String, Object> detail = circuitBreakerManager.getCircuitBreakerDetail(instanceUuid);
            if (detail != null) {
                Object state = detail.get("state");
                Object openedAt = detail.get("openedAt");
                Object lastFailureReason = detail.get("lastFailureReason");
                builder.circuitState(state != null ? state.toString() : null)
                        .openedAt(openedAt instanceof Number number ? number.longValue() : null)
                        .lastFailureReason(lastFailureReason != null ? lastFailureReason.toString() : null);
            }
        } catch (RuntimeException e) {
            // 运行时状态查询失败不影响配置返回（静态配置字段仍完整）
        }
        return builder.build();
    }

    /**
     * 保存版本
     * v1.5.3: 在实例变更后保存版本
     * v1.5.4: 添加元数据字段用于版本列表显示
     * 从数据库构建完整配置（包含实例数据），然后保存到 config_data 表
     *
     * <p>issue #1374: 版本保存失败改为向上抛（包成 {@link ClientErrors#api} 的 {@code ApiException}
     * 由全局异常处理器映射为 5xx）：此前只打 warn、方法照常返回，导致「实例变更已提交、接口返回成功，
     * 却没有版本记录、其它副本收不到变更」的状态分叉。本方法的全部调用方
     * （createInstance/updateInstance/deleteInstance/saveRateLimitConfig/saveCircuitBreakerConfig）
     * 均为 {@code @Transactional}，抛出后整链回滚、与主写入保持一致。</p>
     */
    private void saveVersion(final String description) {
        try {
            // 从数据库构建完整配置
            Map<String, Object> fullConfig = buildFullConfigFromDatabase();

            // 添加元数据（用于版本列表显示操作类型和操作详情）
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("operation", "instanceChange");
            metadata.put("operationDetail", description);
            metadata.put("timestamp", System.currentTimeMillis());
            fullConfig.put("_metadata", metadata);

            // 保存为新版本 - 使用 ConfigVersionManager 替代废弃方法
            String userId = SecurityUtils.getCurrentUserId();
            configVersionManager.saveAsNewVersion(fullConfig, description, userId);
            log.info("版本已保存: {}", description);

            // 刷新运行时配置，确保实例变更立即生效
            modelServiceRegistry.refreshFromMergedConfig();
            log.info("运行时配置已刷新");
        } catch (RuntimeException e) {
            // issue #1374: 失败向上抛，不再吞掉（吞掉会让接口返回成功而版本缺失、副本间状态分叉）
            throw ClientErrors.api(e, ErrorCode.INTERNAL_ERROR, "保存配置版本失败");
        }
    }
    
    /**
     * 从数据库构建完整配置
     * 包含所有服务配置和实例数据
     */
    private Map<String, Object> buildFullConfigFromDatabase() {
        // 获取基础配置
        Map<String, Object> baseConfig = configurationService.getAllConfigurations();
        Map<String, Object> result = new HashMap<>(baseConfig);
        
        // 获取所有服务配置
        List<ServiceConfigEntity> serviceConfigs = serviceConfigRepository.findAllByIsLatestTrue();
        
        // 构建服务配置 Map
        Map<String, Object> servicesMap = new HashMap<>();

        // issue #1102：以现有服务配置为基线。
        // 本方法原先只写 adapter / loadBalance / instances 三个键，其余服务级字段
        // （sticky、服务级 rateLimit、服务级 circuitBreaker、fallback）会在保存新版本时被整段丢弃，
        // 于是「关闭会话粘性后再增删实例」会把粘性悄悄恢复成默认开启（读面还显示 true）。
        final Map<?, ?> existingServices = baseConfig.get("services") instanceof Map<?, ?>
                ? (Map<?, ?>) baseConfig.get("services")
                : Map.of();

        for (ServiceConfigEntity serviceConfig : serviceConfigs) {
            Map<String, Object> serviceMap = new LinkedHashMap<>();
            final Object existingService = existingServices.get(serviceConfig.getServiceType());
            if (existingService instanceof Map<?, ?> existingMap) {
                for (Map.Entry<?, ?> entry : existingMap.entrySet()) {
                    serviceMap.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }

            serviceMap.put("adapter", serviceConfig.getAdapter());

            // 负载均衡配置：type 以实体为准，其余键（hashAlgorithm 等）沿用现有值，
            // 不再硬编码 md5 —— 那会把用户配的 hashAlgorithm 悄悄改回默认。
            Map<String, Object> loadBalanceMap = new LinkedHashMap<>();
            if (serviceMap.get("loadBalance") instanceof Map<?, ?> existingLb) {
                for (Map.Entry<?, ?> entry : existingLb.entrySet()) {
                    loadBalanceMap.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            loadBalanceMap.put("type", serviceConfig.getLoadBalanceType() != null
                    ? serviceConfig.getLoadBalanceType() : "round-robin");
            serviceMap.put("loadBalance", loadBalanceMap);
            
            // 获取该服务的所有实例
            List<ServiceInstanceEntity> instances = serviceInstanceRepository
                    .findByServiceConfigId(serviceConfig.getId());
            
            List<Map<String, Object>> instancesList = new ArrayList<>();
            for (ServiceInstanceEntity instance : instances) {
                Map<String, Object> instanceMap = new HashMap<>();
                instanceMap.put("name", instance.getInstanceName());
                instanceMap.put("baseUrl", instance.getBaseUrl());
                instanceMap.put("path", instance.getPath());
                instanceMap.put("weight", instance.getWeight());
                instanceMap.put("status", instance.getStatus());
                // 使用实体的 instanceId（UUID），而非数据库 ID
                instanceMap.put("instanceId", instance.getInstanceId() != null
                        ? instance.getInstanceId() : String.valueOf(instance.getId()));
                instanceMap.put("adapter", instance.getAdapter());
                instanceMap.put("headers", instance.getHeaders());
                instanceMap.put("tags", instance.getTags());

                // 添加限流器配置
                rateLimitRepository.findByInstanceId(instance.getId())
                        .ifPresent(rateLimit -> {
                            Map<String, Object> rateLimitMap = new HashMap<>();
                            rateLimitMap.put("enabled", rateLimit.getEnabled());
                            rateLimitMap.put("algorithm", rateLimit.getAlgorithm());
                            rateLimitMap.put("capacity", rateLimit.getCapacity());
                            rateLimitMap.put("rate", rateLimit.getRate());
                            rateLimitMap.put("scope", rateLimit.getScope());
                            rateLimitMap.put("key", rateLimit.getRateLimitKey());
                            rateLimitMap.put("clientIpEnable", rateLimit.getClientIpEnable());
                            instanceMap.put("rateLimit", rateLimitMap);
                        });
                
                // 添加熔断器配置
                circuitBreakerRepository.findByInstanceId(instance.getId())
                        .ifPresent(cb -> {
                            Map<String, Object> cbMap = new HashMap<>();
                            cbMap.put("enabled", cb.getEnabled());
                            cbMap.put("failureThreshold", cb.getFailureThreshold());
                            cbMap.put("timeout", cb.getTimeoutMs());
                            cbMap.put("successThreshold", cb.getSuccessThreshold());
                            instanceMap.put("circuitBreaker", cbMap);
                        });
                
                instancesList.add(instanceMap);
            }
            
            serviceMap.put("instances", instancesList);
            servicesMap.put(serviceConfig.getServiceType(), serviceMap);
        }
        
        result.put("services", servicesMap);
        return result;
    }
}