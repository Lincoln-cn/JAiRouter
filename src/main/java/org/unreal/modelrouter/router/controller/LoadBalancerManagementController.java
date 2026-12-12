package org.unreal.modelrouter.router.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebInputException;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.util.SecurityUtils;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.ClientErrors;
import org.unreal.modelrouter.config.core.ServiceConfigManager;
import org.unreal.modelrouter.config.core.dto.LoadBalanceConfiguration;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.unreal.modelrouter.common.exception.ApiException;

/**
 * 负载均衡器管理控制器
 * 提供负载均衡器状态查询和配置管理功能
 *
 * @author JAiRouter Team
 * @since 2.4.3
 */
@Slf4j
@RestController
@RequestMapping("/api/loadbalancer")
@RequiredArgsConstructor
public class LoadBalancerManagementController {

    private final LoadBalancerManager loadBalancerManager;
    private final ModelRouterProperties properties;
    private final ServiceConfigManager serviceConfigManager;
    private final ConfigVersionManager configVersionManager;
    private final StoreConfigRepository storeConfigRepository;  // 替换 ConfigurationService

    /**
     * 获取所有负载均衡器状态
     */
    @GetMapping("/status")
    public ResponseEntity<RouterResponse<List<LoadBalancerStatusResponse>>> getAllStatus() {
        try {
            Map<ModelServiceRegistry.ServiceType, String> status = loadBalancerManager.getLoadBalancerStatus();
            List<LoadBalancerStatusResponse> responseList = status.entrySet().stream()
                    .map(entry -> {
                        ModelServiceRegistry.ServiceType type = entry.getKey();
                        LoadBalancer loadBalancer = loadBalancerManager.getLoadBalancer(type);

                        LoadBalancerStatusResponse response = new LoadBalancerStatusResponse();
                        response.serviceType = type.name().toLowerCase();

                        // 解包追踪包装器获取真实负载均衡器类
                        String realClassName = unwrapLoadBalancer(loadBalancer);
                        response.strategy = parseStrategyName(realClassName);
                        response.loadBalancerClass = realClassName;

                        // 获取配置信息 - 使用 ServiceConfigManager 替代废弃方法
                        try {
                            ServiceConfiguration serviceConfig =
                                    serviceConfigManager.getServiceConfiguration(type.name().toLowerCase());
                            if (serviceConfig != null && serviceConfig.loadBalance() != null) {
                                response.configType = serviceConfig.loadBalance().type();
                                response.hashAlgorithm = serviceConfig.loadBalance().hashAlgorithm();
                                // virtualNodes 从全局配置获取
                                ModelRouterProperties.LoadBalanceConfig globalConfig = properties.getLoadBalance();
                                response.virtualNodes = globalConfig != null && globalConfig.getVirtualNodes() != null
                                        ? globalConfig.getVirtualNodes() : 150;
                            }
                        } catch (Exception e) {
                            log.debug("获取服务 {} 配置信息失败: {}", type.name(), e.getMessage());
                        }

                        return response;
                    })
                    .collect(Collectors.toList());

            return ResponseEntity.ok(RouterResponse.success(responseList));
        } catch (Exception e) {
            log.error("获取负载均衡器状态失败: {}", e.getMessage());
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INTERNAL_ERROR.code()))
                    .body(ClientErrors.response(e, ErrorCode.INTERNAL_ERROR, "获取负载均衡器状态失败"));
        }
    }

    /**
     * 解包负载均衡器获取真实的类名
     */
    private String unwrapLoadBalancer(final LoadBalancer loadBalancer) {
        if (loadBalancer == null) {
            return "Unknown";
        }
        
        // 检查是否是追踪包装器
        if (loadBalancer.getClass().getSimpleName().contains("TracingWrapper")) {
            try {
                // 使用反射获取 delegate 字段
                java.lang.reflect.Field delegateField = loadBalancer.getClass().getDeclaredField("delegate");
                delegateField.setAccessible(true);
                LoadBalancer delegate = (LoadBalancer) delegateField.get(loadBalancer);
                if (delegate != null) {
                    return delegate.getClass().getSimpleName();
                }
            } catch (Exception e) {
                log.debug("解包负载均衡器失败: {}", e.getMessage());
            }
        }
        
        return loadBalancer.getClass().getSimpleName();
    }

    /**
     * 获取指定服务类型的负载均衡器状态
     */
    @GetMapping("/status/{serviceType}")
    public ResponseEntity<RouterResponse<LoadBalancerStatusResponse>> getStatusByServiceType(
            @PathVariable final String serviceType) {
        try {
            ModelServiceRegistry.ServiceType type = ModelServiceRegistry.ServiceType.valueOf(serviceType.toLowerCase());
            LoadBalancer loadBalancer = loadBalancerManager.getLoadBalancer(type);

            LoadBalancerStatusResponse response = new LoadBalancerStatusResponse();
            response.serviceType = serviceType.toLowerCase();
            response.strategy = parseStrategyName(loadBalancer.getClass().getSimpleName());
            response.loadBalancerClass = loadBalancer.getClass().getSimpleName();

            // 获取该服务类型的实例信息 - 使用 ServiceConfigManager 替代废弃方法
            ServiceConfiguration serviceConfig = serviceConfigManager.getServiceConfiguration(serviceType);
            if (serviceConfig != null && serviceConfig.loadBalance() != null) {
                response.configType = serviceConfig.loadBalance().type();
                response.hashAlgorithm = serviceConfig.loadBalance().hashAlgorithm();
                // virtualNodes 从全局配置获取
                ModelRouterProperties.LoadBalanceConfig globalConfig = properties.getLoadBalance();
                response.virtualNodes = globalConfig != null && globalConfig.getVirtualNodes() != null
                        ? globalConfig.getVirtualNodes() : 150;
            }

            return ResponseEntity.ok(RouterResponse.success(response));
        } catch (IllegalArgumentException e) {
            log.warn("无效的服务类型: {}", serviceType);
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INVALID_REQUEST.code()))
                    .body(RouterResponse.error("无效的服务类型: " + serviceType,
                            ErrorCode.INVALID_REQUEST.code()));
        } catch (Exception e) {
            log.error("获取负载均衡器状态失败: {}", e.getMessage());
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INTERNAL_ERROR.code()))
                    .body(ClientErrors.response(e, ErrorCode.INTERNAL_ERROR, "获取负载均衡器状态失败"));
        }
    }

    /**
     * 获取全局负载均衡配置
     */
    @GetMapping("/config/global")
    public ResponseEntity<RouterResponse<LoadBalanceConfigResponse>> getGlobalConfig() {
        try {
            ModelRouterProperties.LoadBalanceConfig config = properties.getLoadBalance();

            LoadBalanceConfigResponse response = new LoadBalanceConfigResponse();
            response.type = config != null ? config.getType() : "random";
            response.hashAlgorithm = config != null ? config.getHashAlgorithm() : "md5";
            response.virtualNodes = config != null && config.getVirtualNodes() != null
                    ? config.getVirtualNodes() : 150;
            response.ewmaAlpha = config != null ? config.getEwmaAlpha() : 0.2;

            return ResponseEntity.ok(RouterResponse.success(response));
        } catch (Exception e) {
            log.error("获取全局负载均衡配置失败: {}", e.getMessage());
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INTERNAL_ERROR.code()))
                    .body(ClientErrors.response(e, ErrorCode.INTERNAL_ERROR, "获取全局负载均衡配置失败"));
        }
    }

    /**
     * 获取服务级别负载均衡配置
     */
    @GetMapping("/config/{serviceType}")
    public ResponseEntity<RouterResponse<LoadBalanceConfigResponse>> getServiceConfig(
            @PathVariable final String serviceType) {
        try {
            // 使用 ServiceConfigManager 替代废弃方法
            ServiceConfiguration serviceConfig = serviceConfigManager.getServiceConfiguration(serviceType);

            LoadBalanceConfigResponse response = new LoadBalanceConfigResponse();
            response.serviceType = serviceType;

            if (serviceConfig != null && serviceConfig.loadBalance() != null) {
                response.type = serviceConfig.loadBalance().type();
                response.hashAlgorithm = serviceConfig.loadBalance().hashAlgorithm();
                // virtualNodes 从全局配置获取
                ModelRouterProperties.LoadBalanceConfig globalConfig = properties.getLoadBalance();
                response.virtualNodes = globalConfig != null && globalConfig.getVirtualNodes() != null
                        ? globalConfig.getVirtualNodes() : 150;
                response.ewmaAlpha = globalConfig != null ? globalConfig.getEwmaAlpha() : 0.2;
            } else {
                // 使用全局配置
                response = globalDefaultConfig(serviceType);
            }

            return ResponseEntity.ok(RouterResponse.success(response));
        } catch (ServiceConfigManager.NotFoundException e) {
            // issue #575：该服务类型没有服务级 LB 配置属正常情形（例如 imggen / imgedit 走全局默认），
            // 不能被下面的通用 catch 吞成 500，也不该用 404 让调用方（前端策略表）把整行丢掉：
            // 本端点的语义是「该服务类型的生效配置」，没有服务级配置时生效的就是全局默认（isGlobal=true）。
            log.debug("服务级负载均衡配置不存在，按全局默认处理: serviceType={}, message={}",
                    serviceType, e.getMessage());
            return ResponseEntity.ok(RouterResponse.success(globalDefaultConfig(serviceType)));
        } catch (Exception e) {
            log.error("获取服务负载均衡配置失败: {}", e.getMessage());
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INTERNAL_ERROR.code()))
                    .body(ClientErrors.response(e, ErrorCode.INTERNAL_ERROR, "获取服务负载均衡配置失败"));
        }
    }

    /**
     * 按全局负载均衡配置构造「服务级未配置」时的生效配置（{@code isGlobal=true}）。
     *
     * @param serviceType 服务类型
     * @return 回落到全局默认的配置响应
     */
    private LoadBalanceConfigResponse globalDefaultConfig(final String serviceType) {
        LoadBalanceConfigResponse response = new LoadBalanceConfigResponse();
        response.serviceType = serviceType;
        ModelRouterProperties.LoadBalanceConfig globalConfig = properties.getLoadBalance();
        response.type = globalConfig != null ? globalConfig.getType() : "random";
        response.hashAlgorithm = globalConfig != null ? globalConfig.getHashAlgorithm() : "md5";
        response.virtualNodes = globalConfig != null && globalConfig.getVirtualNodes() != null
                ? globalConfig.getVirtualNodes() : 150;
        response.ewmaAlpha = globalConfig != null ? globalConfig.getEwmaAlpha() : 0.2;
        response.isGlobal = true;
        return response;
    }

    /**
     * 更新服务级别负载均衡配置
     */
    @PutMapping("/config/{serviceType}")
    public ResponseEntity<RouterResponse<String>> updateServiceConfig(
            @PathVariable final String serviceType,
            @RequestBody final LoadBalanceConfigRequest request) {
        // issue #432：请求体缺失属客户端可归因的失败 ⇒ 前置校验为 400。
        // ⚠️ 必须在 try 之外：ServerWebInputException 是 RuntimeException，放进 try 会被本方法
        // 自己的兜底 `catch (Exception e)` 吞掉并重新包成 500（与 AdapterConfigController 同因）。
        if (request == null) {
            throw new ServerWebInputException("Request body is required");
        }
        try {
            ModelServiceRegistry.ServiceType type = ModelServiceRegistry.ServiceType.valueOf(serviceType.toLowerCase());

            // #1461：先拦不受支持的策略，避免「持久化成功 + 运行时静默换成 random」。
            // 直接返回 400（不走下面的 IAE 分支，避免把异常消息拼进客户端响应）。
            if (!LoadBalancerManager.isSupportedStrategy(request.type)) {
                log.warn("不支持的负载均衡策略: serviceType={}, type={}", serviceType, request.type);
                return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INVALID_REQUEST.code()))
                        .body(RouterResponse.error("不支持的负载均衡策略: " + request.type,
                                ErrorCode.INVALID_REQUEST.code()));
            }

            ModelRouterProperties.LoadBalanceConfig config = new ModelRouterProperties.LoadBalanceConfig();
            config.setType(request.type);
            config.setHashAlgorithm(request.hashAlgorithm != null ? request.hashAlgorithm : "md5");
            config.setVirtualNodes(request.virtualNodes != null ? request.virtualNodes : 150);
            if (request.ewmaAlpha != null) {
                config.setEwmaAlpha(request.ewmaAlpha);
            }

            // issue #1366: PUT 原只刷内存（reinitializeLoadBalancer），不持久化 ⇒ GET 仍返回旧值、重启丢失。
            // 现在先真写、成功后才刷本机（失败走兜底 catch，不改动本机，保持配置与内存一致）：
            // ① ServiceConfigManager.updateServiceConfig：写 model-router-config + 刷本机单服务运行时。
            //    loadBalance 块内 null 字段不覆盖（request 未给的字段保留原值）；updates 显式携带
            //    existing.sticky()，避免 merge 丢 sticky（issue #1102 教训）。
            //    注：virtualNodes 不在服务级持久化口径（GET /config/{serviceType} 明确取全局值），只作用于本机。
            ServiceConfiguration existing = serviceConfigManager.getServiceConfiguration(serviceType);
            if (existing == null) {
                throw new ServiceConfigManager.NotFoundException("服务配置不存在：" + serviceType);
            }
            ServiceConfiguration updates = new ServiceConfiguration(
                    null, null,
                    new LoadBalanceConfiguration(request.type, request.hashAlgorithm, request.ewmaAlpha),
                    null, null, null,
                    existing.sticky());
            serviceConfigManager.updateServiceConfig(serviceType, updates);

            // ② 分配版本号 + clusterEventBus 广播（其他副本按版本收敛）
            configVersionManager.saveAsNewVersion(
                    storeConfigRepository.getConfigAsMap(),
                    "更新负载均衡配置: " + serviceType,
                    SecurityUtils.getCurrentUserId());

            // ③ 成功后本机重初始化（即时生效）；#1461：失败不再静默落到 random，保留旧策略并如实报错
            if (!loadBalancerManager.reinitializeLoadBalancer(type, config)) {
                log.error("服务 {} 的负载均衡器未能应用新策略: type={}", serviceType, config.getType());
                throw new IllegalStateException("负载均衡器应用失败: " + config.getType());
            }

            log.info("服务 {} 负载均衡配置已更新: type={}, hashAlgorithm={}, virtualNodes={}",
                    serviceType, config.getType(), config.getHashAlgorithm(), config.getVirtualNodes());

            return ResponseEntity.ok(RouterResponse.success("负载均衡配置已更新"));
        } catch (IllegalArgumentException e) {
            // #1461：同一个 catch 现在也接住「不支持的负载均衡策略」，文案按原因如实给出
            log.warn("无效的服务类型或负载均衡策略: serviceType={}, reason={}", serviceType, e.getMessage());
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INVALID_REQUEST.code()))
                    .body(RouterResponse.error("无效的服务类型或负载均衡策略: " + serviceType,
                            ErrorCode.INVALID_REQUEST.code()));
        } catch (ServiceConfigManager.NotFoundException e) {
            // issue #1366: 服务配置不存在时无法持久化（GET 缺失回落全局是读语义；写必须有持久化对象）
            log.warn("服务配置不存在，无法持久化负载均衡配置: {}", serviceType);
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INVALID_REQUEST.code()))
                    .body(RouterResponse.error("服务配置不存在: " + serviceType,
                            ErrorCode.INVALID_REQUEST.code()));
        } catch (Exception e) {
            log.error("更新负载均衡配置失败: {}", e.getMessage());
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INTERNAL_ERROR.code()))
                    .body(ClientErrors.response(e, ErrorCode.INTERNAL_ERROR, "更新负载均衡配置失败"));
        }
    }

    /**
     * 获取支持的负载均衡策略列表
     */
    @GetMapping("/strategies")
    public ResponseEntity<RouterResponse<List<StrategyInfo>>> getSupportedStrategies() {
        List<StrategyInfo> strategies = Arrays.asList(
                new StrategyInfo("random", "随机策略", "按权重随机选择实例，适合无状态的请求场景"),
                new StrategyInfo("round-robin", "轮询策略", "按权重轮询选择实例，适合均匀分布的场景"),
                new StrategyInfo("least-connections", "最少连接策略", "选择当前连接数最少的实例，适合长连接场景"),
                new StrategyInfo("ip-hash", "IP Hash策略", "基于客户端IP哈希选择实例，适合会话保持场景"),
                new StrategyInfo("consistent-hash", "一致性哈希策略", "使用一致性哈希环选择实例，适合分布式缓存场景"),
                new StrategyInfo("latency", "延迟感知策略", "基于EWMA延迟估算动态选择延迟最低的实例，适合后端延迟差异显著的场景"),
                new StrategyInfo("cost-aware", "成本感知策略", "按模型价格与 token 用量选择成本最低的实例，实例需带 provider/model 标签，适合成本敏感场景")
        );

        return ResponseEntity.ok(RouterResponse.success(strategies));
    }

    /**
     * 获取负载均衡器统计信息
     */
    @GetMapping("/stats")
    public ResponseEntity<RouterResponse<LoadBalancerStatsResponse>> getStats() {
        try {
            LoadBalancerStatsResponse response = new LoadBalancerStatsResponse();
            response.totalLoadBalancers = loadBalancerManager.getLoadBalancerCount();
            response.validationStatus = loadBalancerManager.validateConfiguration();

            // 获取所有服务类型的负载均衡器，解包后统计策略分布
            response.strategyDistribution = new HashMap<>();
            for (ModelServiceRegistry.ServiceType type : ModelServiceRegistry.ServiceType.values()) {
                LoadBalancer loadBalancer = loadBalancerManager.getLoadBalancer(type);
                String realClassName = unwrapLoadBalancer(loadBalancer);
                String strategy = parseStrategyName(realClassName);
                response.strategyDistribution.merge(strategy, 1, Integer::sum);
            }

            return ResponseEntity.ok(RouterResponse.success(response));
        } catch (Exception e) {
            log.error("获取负载均衡器统计信息失败: {}", e.getMessage());
            return ResponseEntity.status(ApiException.resolveStatus(ErrorCode.INTERNAL_ERROR.code()))
                    .body(ClientErrors.response(e, ErrorCode.INTERNAL_ERROR, "获取负载均衡器统计信息失败"));
        }
    }

    /**
     * 解析策略名称
     */
    private String parseStrategyName(final String className) {
        if (className == null) {
            return "unknown";
        }
        // 移除 LoadBalancer 后缀和包装器后缀
        String name = className.replace("LoadBalancer", "").replace("TracingWrapper", "");
        // 转换为小写并处理驼峰命名
        if (name.isEmpty()) {
            return "unknown";
        }
        // 将驼峰转换为短横线格式
        StringBuilder result = new StringBuilder();
        result.append(Character.toLowerCase(name.charAt(0)));
        for (int i = 1; i < name.length(); i++) {
            if (Character.isUpperCase(name.charAt(i))) {
                result.append('-');
                result.append(Character.toLowerCase(name.charAt(i)));
            } else {
                result.append(name.charAt(i));
            }
        }
        return result.toString();
    }

    /**
     * 负载均衡器状态响应
     */
    public static class LoadBalancerStatusResponse {
        public String serviceType;
        public String strategy;
        public String loadBalancerClass;
        public String configType;
        public String hashAlgorithm;
        public Integer virtualNodes;
    }

    /**
     * 负载均衡配置响应
     */
    public static class LoadBalanceConfigResponse {
        public String serviceType;
        public String type;
        public String hashAlgorithm;
        public Integer virtualNodes;
        public Double ewmaAlpha;
        public boolean isGlobal = false;
    }

    /**
     * 负载均衡配置请求
     */
    public static class LoadBalanceConfigRequest {
        public String type;
        public String hashAlgorithm;
        public Integer virtualNodes;
        public Double ewmaAlpha;
    }

    /**
     * 负载均衡器统计响应
     */
    public static class LoadBalancerStatsResponse {
        public int totalLoadBalancers;
        public boolean validationStatus;
        public Map<String, Integer> strategyDistribution;
    }

    /**
     * 策略信息
     */
    public static class StrategyInfo {
        public String name;
        public String displayName;
        public String description;

        public StrategyInfo(final String name, final String displayName, final String description) {
            this.name = name;
            this.displayName = displayName;
            this.description = description;
        }
    }
}