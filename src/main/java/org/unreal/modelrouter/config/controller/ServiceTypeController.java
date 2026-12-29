package org.unreal.modelrouter.config.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.util.ClientIpResolver;
import org.unreal.modelrouter.common.exception.ClientErrors;
import org.unreal.modelrouter.common.exception.ClientFacingException;
import org.unreal.modelrouter.config.core.ConfigurationService;
import org.unreal.modelrouter.config.core.ServiceConfigManager;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.core.ConfigurationValidator;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.config.dto.UpdateServiceConfigRequest;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型管理控制器 - 重构版
 * 提供完整的服务和实例管理REST API
 * 支持服务的增删改查、实例的增删改查、以及批量操作
 */
@RestController
@RequestMapping("/api/config/type")
@CrossOrigin(origins = "*")
@Tag(name = "服务类型管理", description = "提供服务类型的增删改查及相关配置管理接口")
public class ServiceTypeController {

    private static final Logger logger = LoggerFactory.getLogger(ServiceTypeController.class);

    private final ConfigurationService configurationService;
    private final ServiceConfigManager serviceConfigManager;  // 新增
    private final ConfigurationValidator configurationValidator;

    @Autowired
    public ServiceTypeController(final ConfigurationService configurationService,
                                  final ServiceConfigManager serviceConfigManager,  // 新增
                                  final ConfigurationValidator configurationValidator) {
        this.configurationService = configurationService;
        this.serviceConfigManager = serviceConfigManager;  // 新增
        this.configurationValidator = configurationValidator;
    }

    // ==================== 全局配置管理 ====================

    /**
     * 获取当前所有配置
     */
    @GetMapping
    @Operation(summary = "获取所有配置", description = "获取当前系统的所有配置信息")
    @ApiResponse(responseCode = "200", description = "成功获取配置",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public Mono<ResponseEntity<RouterResponse<Map<String, Object>>>> getAllConfigurations() {
        return Mono.fromSupplier(() -> configurationService.getAllConfigurations())
                .subscribeOn(Schedulers.boundedElastic())
                .map(configs -> ResponseEntity.ok(RouterResponse.success(configs, "获取配置成功")))
                .onErrorResume(e -> {
                    logger.error("获取所有配置失败", e);
                    return Mono.error(ClientErrors.api(e, ErrorCode.INTERNAL_ERROR, "获取配置失败"));
                });
    }

    /**
     * 获取指定服务的所有可用模型
     */
    @GetMapping("/{serviceType}/models")
    @Operation(summary = "获取服务可用模型", description = "根据服务类型获取该服务下的所有可用模型")
    @ApiResponse(responseCode = "200", description = "成功获取模型列表",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "400", description = "参数验证失败")
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public ResponseEntity<RouterResponse<Set<String>>> getAvailableModels(
            @Parameter(description = "服务类型", example = "chat")
            @PathVariable("serviceType") final String serviceType) {
        // 验证服务类型参数
        if (!configurationValidator.isValidServiceType(serviceType)) {
            throw new IllegalArgumentException("无效的服务类型: " + serviceType);
        }
        Set<String> models = configurationService.getAvailableModels(serviceType);
        return ResponseEntity.ok(RouterResponse.success(models, "获取模型列表成功"));

    }


    /**
     * 重置配置为默认值
     *
     * <p>重置会删除全部持久化配置版本且不可撤销，因此要求显式确认串 {@code confirm=RESET}；
     * 缺少或取值不符时抛 {@link IllegalArgumentException}（400），且不会触碰任何配置。
     * 清除失败时抛 {@link ApiException}（500），不再以「配置已重置为默认值」谎报成功。</p>
     */
    @PostMapping("/reset")
    @Operation(summary = "重置配置", description = "将系统配置重置为默认值（需显式确认 confirm=RESET）")
    @ApiResponse(responseCode = "200", description = "配置重置成功",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "400", description = "缺少确认参数 confirm=RESET")
    @ApiResponse(responseCode = "500", description = "重置失败，配置可能只被部分清除")
    public ResponseEntity<RouterResponse<Void>> resetToDefaultConfig(
            @Parameter(description = "显式确认串，必须为 RESET")
            @RequestParam(value = "confirm", required = false) final String confirm) {
        if (!"RESET".equals(confirm)) {
            throw new IllegalArgumentException("重置配置需要显式确认：请传 confirm=RESET");
        }
        final String backupKey;
        try {
            backupKey = configurationService.resetToDefaultConfig();
        } catch (IllegalStateException e) {
            // 只捕获「清除持久化配置失败」这一条已定性的失败路径；其余运行时异常继续冒泡，
            // 由全局异常处理器兜底，避免再新增一处裸 catch（见 BareCatchCeilingTest / #604）。
            logger.error("重置配置失败", e);
            throw ClientErrors.api(e, ErrorCode.INTERNAL_ERROR, "重置配置失败");
        }
        final String message = backupKey == null
                ? "配置已重置为默认值"
                : "配置已重置为默认值；重置前的配置已备份到键 " + backupKey
                        + "（没有一键恢复接口，恢复需在配置存储层手工操作；每次重置会覆盖上一次的备份）";
        return ResponseEntity.ok(RouterResponse.success(null, message));
    }

    /**
     * 验证服务配置参数
     * @param serviceType 服务类型
     * @param serviceConfig 服务配置
     * @return 验证结果，如果验证通过返回null，否则返回错误信息
     */
    private List<String> validateServiceConfiguration(
            final String serviceType, final Map<String, Object> serviceConfig) {
        // 验证服务类型参数
        if (!configurationValidator.isValidServiceType(serviceType)) {
            throw new IllegalArgumentException("无效的服务类型: " + serviceType);
        }

        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        configurationValidator.validateServiceConfig(serviceType, serviceConfig, errors, warnings);
        return errors;
    }

    /**
     * 获取所有服务类型及其配置（优化接口，减少前端请求次数）
     */
    @GetMapping("/services/batch")
    @Operation(summary = "批量获取所有服务类型及其配置", description = "批量获取系统中所有服务类型及其详细配置信息，用于优化前端性能，减少HTTP请求次数")
    @ApiResponse(responseCode = "200", description = "成功获取服务类型及配置",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public ResponseEntity<RouterResponse<Map<String, Map<String, Object>>>> getAllServicesWithConfig() {
        Set<String> serviceTypes = configurationService.getAvailableServiceTypes();
        Map<String, Map<String, Object>> result = new HashMap<>();

        // 获取每个服务类型的配置
        for (String serviceType : serviceTypes) {
            try {
                // 使用 ServiceConfigManager 替代废弃方法
                ServiceConfiguration config = serviceConfigManager.getServiceConfiguration(serviceType);
                Map<String, Object> serviceConfig = config != null ? config.toMap() : null;
                if (serviceConfig != null) {
                    result.put(serviceType, serviceConfig);
                } else {
                    // 如果服务配置为空，添加一个空的配置对象
                    result.put(serviceType, new HashMap<>());
                }
            } catch (Exception e) {
                logger.warn("获取服务 {} 配置时发生错误: {}", serviceType, e.getMessage());
                // 即使某个服务配置获取失败，也继续处理其他服务
                result.put(serviceType, new HashMap<>());
            }
        }

        return ResponseEntity.ok(RouterResponse.success(result, "获取所有服务类型及配置成功"));

    }

    /**
     * 获取所有可用服务类型
     */
    @GetMapping("/services")
    @Operation(summary = "获取所有服务类型", description = "获取系统中所有可用的服务类型")
    @ApiResponse(responseCode = "200", description = "成功获取服务类型",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public ResponseEntity<RouterResponse<Set<String>>> getAvailableServiceTypes() {
        Set<String> serviceTypes = configurationService.getAvailableServiceTypes();
        return ResponseEntity.ok(RouterResponse.success(serviceTypes, "获取服务类型成功"));

    }

    /**
     * 获取指定服务的配置
     */
    @GetMapping("/services/{serviceType}")
    @Operation(summary = "获取服务配置", description = "根据服务类型获取该服务的配置信息")
    @ApiResponse(responseCode = "200", description = "成功获取服务配置",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "400", description = "参数验证失败")
    @ApiResponse(responseCode = "404", description = "服务类型不存在")
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public ResponseEntity<RouterResponse<Map<String, Object>>> getServiceConfig(
            @Parameter(description = "服务类型", example = "chat")
            @PathVariable("serviceType") final String serviceType) {
        // 验证服务类型参数
        if (!configurationValidator.isValidServiceType(serviceType)) {
            throw new IllegalArgumentException("无效的服务类型: " + serviceType);
        }

        // 使用 ServiceConfigManager 替代废弃方法
        ServiceConfiguration config = serviceConfigManager.getServiceConfiguration(serviceType);
        Map<String, Object> serviceConfig = config != null ? config.toMap() : null;
        if (serviceConfig == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(RouterResponse.error("服务类型不存在: " + serviceType, ErrorCode.NOT_FOUND.code()));
        }
        return ResponseEntity.ok(RouterResponse.success(serviceConfig, "获取服务配置成功"));
    }

    /**
     * 创建新服务
     */
    @PostMapping("/services/{serviceType}")
    @Operation(summary = "创建新服务", description = "创建一个新的服务类型并配置相关信息")
    @ApiResponse(responseCode = "201", description = "服务创建成功",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "400", description = "参数验证失败")
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public ResponseEntity<RouterResponse<Void>> createService(
            @Parameter(description = "服务类型", example = "chat")
            @PathVariable("serviceType") final String serviceType,
            @io.swagger.v3.oas.annotations.parameters.RequestBody(description = "服务配置信息")
            @RequestBody Map<String, Object> serviceConfig,
            ServerHttpRequest httpRequest) {
        // 验证参数
        List<String> errors = validateServiceConfiguration(serviceType, serviceConfig);

        if (!errors.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(RouterResponse.error("参数验证失败: " + String.join(", ", errors),
                            ErrorCode.INVALID_REQUEST.code()));
        }

        // 使用 ServiceConfigManager 替代废弃方法，将 Map 转换为 ServiceConfiguration
        ServiceConfiguration config = ServiceConfiguration.fromMap(serviceConfig);
        serviceConfigManager.createService(serviceType, config,
                resolveOperatorIp(httpRequest), resolveChangeReason(httpRequest));
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(RouterResponse.success(null, "服务创建成功"));

    }

    /**
     * 更新服务配置（强类型 DTO 版本）
     */
    @PutMapping("/services/{serviceType}")
    @Operation(summary = "更新服务配置", description = "更新指定服务类型的配置信息")
    @ApiResponse(responseCode = "200", description = "服务配置更新成功",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "400", description = "参数验证失败")
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public ResponseEntity<RouterResponse<UpdateServiceConfigRequest>> updateServiceConfig(
            @Parameter(description = "服务类型", example = "chat")
            @PathVariable("serviceType") final String serviceType,
            @io.swagger.v3.oas.annotations.parameters.RequestBody(description = "服务配置信息")
            @RequestBody final UpdateServiceConfigRequest request,
            ServerHttpRequest httpRequest) {

        logger.info("更新服务配置: serviceType={}, adapter={}", serviceType, request.getAdapter());

        // 验证服务类型
        if (!configurationValidator.isValidServiceType(serviceType)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(RouterResponse.error("无效的服务类型: " + serviceType, ErrorCode.INVALID_REQUEST.code()));
        }

        // 更新配置
        try {
            configurationService.updateServiceConfigDto(serviceType, request,
                    resolveOperatorIp(httpRequest), resolveChangeReason(httpRequest));
        } catch (ClientFacingException e) {
            logger.warn("拒绝非法服务配置更新: serviceType={}, reason={}", serviceType, e.getMessage());
            String errorCode = e.getErrorCode() == null ? ErrorCode.INVALID_REQUEST.code() : e.getErrorCode();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(RouterResponse.error(e.getMessage(), errorCode));
        }

        return ResponseEntity.ok(RouterResponse.success(request, "服务配置更新成功"));
    }

    /**
     * 删除服务
     */
    @DeleteMapping("/services/{serviceType}")
    @Operation(summary = "删除服务", description = "删除指定的服务类型及其所有配置")
    @ApiResponse(responseCode = "200", description = "服务删除成功",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RouterResponse.class)))
    @ApiResponse(responseCode = "400", description = "参数验证失败")
    @ApiResponse(responseCode = "500", description = "服务器内部错误")
    public ResponseEntity<RouterResponse<Void>> deleteService(
            @Parameter(description = "服务类型", example = "chat")
            @PathVariable("serviceType") final String serviceType,
            ServerHttpRequest httpRequest) {
        // 验证服务类型参数
        if (!configurationValidator.isValidServiceType(serviceType)) {
            throw new IllegalArgumentException("无效的服务类型: " + serviceType);
        }

        // 使用 ServiceConfigManager 替代废弃方法
        serviceConfigManager.deleteService(serviceType,
                resolveOperatorIp(httpRequest), resolveChangeReason(httpRequest));
        return ResponseEntity.ok(RouterResponse.success(null, "服务删除成功"));

    }

    // ==================== issue #1433: 操作上下文取参 ====================

    /**
     * issue #1433: 操作人 IP 取自请求对端地址（经 {@link ClientIpResolver}，#151 口径：默认不信任
     * X-Forwarded-*，只有显式配置的受信代理才取转发头），绝不写死假值。
     */
    private static String resolveOperatorIp(final ServerHttpRequest request) {
        return ClientIpResolver.resolve(request);
    }

    /**
     * issue #1433: 变更原因取自请求头 X-Change-Reason，不存在则为 null（审计行如实记录「未提供」）。
     */
    private static String resolveChangeReason(final ServerHttpRequest request) {
        return request == null ? null : request.getHeaders().getFirst("X-Change-Reason");
    }
}
