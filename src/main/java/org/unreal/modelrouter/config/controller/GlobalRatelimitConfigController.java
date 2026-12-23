package org.unreal.modelrouter.config.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.util.SecurityUtils;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 全局限流配置管理控制器（按 scope 分桶的兜底限流层）.
 *
 * <p>与 {@link RatelimitConfigController} 管的两层不同：那个管的是 API Key 级（L1）与终端用户级（L2），
 * 参数由各自的 Properties 在判定前读取；本控制器管的是 {@code RateLimitManager} 的
 * <b>全局兜底限流层</b>（{@code globalLimiter}），参数来自合并配置顶层的 {@code rateLimit} 段。
 * 本地模式下该层按配置的 {@code scope} 分桶：默认 {@code service} 表示每个服务类型各自
 * 享有一份容量与补充速率，而不是所有服务共享一个总量；分布式模式下各副本共用同一个 Redis 键。</p>
 *
 * <p><b>为什么现在能热改</b>：修复前 {@code ModelServiceRegistry} 只把合并配置的
 * {@code services} 子树回写到 {@code ModelRouterProperties}，也不重建全局限流器，
 * 于是 Web 上改全局段只会回显成功、运行时限流器仍用启动时的 yml 值（issue #1368）。
 * 现在刷新链路会回写 {@code rateLimit} 并调用 {@code RateLimitManager.updateGlobalRateLimiter}
 * 重建限流器，本接口只需把值写进主配置并触发一次刷新。</p>
 *
 * <p><b>需重启的字段</b>：{@code keyDimension} 不参与限流器重建（{@code updateRateLimitConfig}
 * 不处理它），携带有实际意义的取值时会被拒绝。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.3
 */
@Slf4j
@RestController
@RequestMapping("/api/config/ratelimit-global")
@Tag(name = "全局限流配置管理", description = "全局限流层（本地模式按 scope 分桶）的查询与热更新接口")
public class GlobalRatelimitConfigController {

    /** 允许热改的字段。 */
    private static final List<String> HOT_EDITABLE = List.of(
            "enabled", "algorithm", "capacity", "rate", "scope", "key", "clientIpEnable");

    /** 需要重启才能生效的字段。 */
    private static final List<String> RESTART_REQUIRED = List.of("keyDimension");

    /** 支持的限流算法。 */
    private static final Set<String> SUPPORTED_ALGORITHMS =
            Set.of("token-bucket", "leaky-bucket", "sliding-window");

    /** 支持的限流作用域（与 ConfigurationValidator 的校验口径一致；不接受 "global"）。 */
    private static final Set<String> SUPPORTED_SCOPES =
            Set.of("service", "model", "client-ip", "instance");

    private final ModelRouterProperties properties;
    private final StoreConfigRepository storeConfigRepository;
    private final ConfigVersionManager configVersionManager;
    private final ModelServiceRegistry modelServiceRegistry;

    public GlobalRatelimitConfigController(
            final ModelRouterProperties properties,
            final StoreConfigRepository storeConfigRepository,
            final ConfigVersionManager configVersionManager,
            final ModelServiceRegistry modelServiceRegistry) {
        this.properties = properties;
        this.storeConfigRepository = storeConfigRepository;
        this.configVersionManager = configVersionManager;
        this.modelServiceRegistry = modelServiceRegistry;
    }

    /**
     * 查询全局限流当前生效配置.
     *
     * @return 当前值 + 可热改字段 + 需重启字段
     */
    @GetMapping
    @Operation(summary = "查询全局限流配置", description = "返回当前生效的全局限流参数与可热改字段清单")
    public ResponseEntity<RouterResponse<Map<String, Object>>> getConfig() {
        return ResponseEntity.ok(RouterResponse.success(buildSnapshot()));
    }

    /**
     * 热更新全局限流配置（部分更新）.
     *
     * <p>请求体中给出的字段生效，未给出的保持原值。写入主配置顶层 {@code rateLimit} 段，
     * 分配配置版本并广播，随后重建本机全局限流器。</p>
     *
     * @param request 只含需要修改的字段
     * @return 更新后的快照
     */
    @PutMapping
    @Operation(summary = "热更新全局限流配置",
            description = "部分更新 enabled / algorithm / capacity / rate / scope / key / clientIpEnable")
    public ResponseEntity<RouterResponse<Map<String, Object>>> updateConfig(
            @RequestBody final Map<String, Object> request) {
        if (request == null || request.isEmpty()) {
            return badRequest("至少需要指定一个可热改的配置参数");
        }

        final Map<String, Object> updates = new LinkedHashMap<>(request);
        updates.remove("keyDimension");

        if (updates.isEmpty()) {
            return badRequest("keyDimension 需重启生效，不支持热改；请移除该字段后重试");
        }

        final String unknown = updates.keySet().stream()
                .filter(key -> !HOT_EDITABLE.contains(key))
                .findFirst()
                .orElse(null);
        if (unknown != null) {
            return badRequest("不支持的配置字段: " + unknown + "，仅支持 " + HOT_EDITABLE);
        }
        if (updates.containsKey("enabled") && !(updates.get("enabled") instanceof Boolean)) {
            return badRequest("enabled 必须为布尔值");
        }
        if (updates.containsKey("capacity") && !isPositiveInteger(updates.get("capacity"))) {
            return badRequest("capacity 必须为正整数");
        }
        if (updates.containsKey("rate") && !isPositiveInteger(updates.get("rate"))) {
            return badRequest("rate 必须为正整数");
        }
        if (updates.containsKey("algorithm")) {
            final Object algorithm = updates.get("algorithm");
            if (!(algorithm instanceof String text) || !SUPPORTED_ALGORITHMS.contains(text)) {
                return badRequest("algorithm 仅支持 " + SUPPORTED_ALGORITHMS);
            }
        }
        if (updates.containsKey("scope")) {
            final Object scope = updates.get("scope");
            if (!(scope instanceof String text)
                    || !SUPPORTED_SCOPES.contains(text.toLowerCase(Locale.ROOT))) {
                return badRequest("scope 仅支持 " + SUPPORTED_SCOPES);
            }
            updates.put("scope", text.toLowerCase(Locale.ROOT));
        }
        if (updates.containsKey("key")) {
            final Object key = updates.get("key");
            if (key != null && !(key instanceof String)) {
                return badRequest("key 必须为字符串");
            }
        }
        if (updates.containsKey("clientIpEnable")
                && !(updates.get("clientIpEnable") instanceof Boolean)) {
            return badRequest("clientIpEnable 必须为布尔值");
        }

        // ① 写入主配置顶层 rateLimit 段（未给出的键沿用原值）
        final Map<String, Object> config = new LinkedHashMap<>(storeConfigRepository.getConfigAsMap());
        // 基底取「当前生效值」—— 主配置里通常只有 services 段，若只以主配置为基底，
        // 部分更新（例如只改 rate）会把 enabled/capacity 一起丢掉，刷新后限流器被关掉。
        final Map<String, Object> merged = new LinkedHashMap<>();
        final ModelRouterProperties.RateLimitConfig effective = properties.getRateLimit();
        if (effective != null) {
            merged.put("enabled", effective.getEnabled());
            merged.put("algorithm", effective.getAlgorithm());
            merged.put("capacity", effective.getCapacity());
            merged.put("rate", effective.getRate());
            merged.put("scope", effective.getScope());
            merged.put("key", effective.getKey());
            merged.put("clientIpEnable", effective.getClientIpEnable());
            merged.put("keyDimension", effective.getKeyDimension());
        }
        final Object current = config.get("rateLimit");
        if (current instanceof Map<?, ?> currentMap) {
            currentMap.forEach((key, value) -> merged.put(String.valueOf(key), value));
        }
        merged.remove("keyDimension");
        merged.putAll(updates);
        config.put("rateLimit", merged);
        storeConfigRepository.saveConfigMap(config);

        // ② 分配版本 + 广播（其他副本按版本收敛）
        configVersionManager.saveAsNewVersion(
                config, "更新全局限流配置", SecurityUtils.getCurrentUserId());

        // ③ 本机刷新：回写 properties 并重建全局限流器
        try {
            modelServiceRegistry.refreshFromMergedConfig();
        } catch (RuntimeException ex) {
            log.error("全局限流配置已落库，但运行时刷新失败: {}", ex.getMessage(), ex);
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "配置已保存，但运行时刷新失败，请稍后重试或重启", ex);
        }

        log.info("全局限流配置已更新: {}", updates.keySet());
        return ResponseEntity.ok(RouterResponse.success(buildSnapshot()));
    }

    private Map<String, Object> buildSnapshot() {
        final ModelRouterProperties.RateLimitConfig config = properties.getRateLimit();
        final Map<String, Object> values = new LinkedHashMap<>();
        values.put("enabled", config != null && Boolean.TRUE.equals(config.getEnabled()));
        values.put("algorithm", config != null ? config.getAlgorithm() : "token-bucket");
        values.put("capacity", config != null ? config.getCapacity() : 0L);
        values.put("rate", config != null ? config.getRate() : 0L);
        values.put("scope", config != null ? config.getScope() : "service");
        values.put("key", config != null ? config.getKey() : null);
        values.put("clientIpEnable", config != null && Boolean.TRUE.equals(config.getClientIpEnable()));
        values.put("keyDimension", config != null ? config.getKeyDimension() : null);

        final Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("global", values);
        snapshot.put("hotEditable", HOT_EDITABLE);
        snapshot.put("restartRequired", RESTART_REQUIRED);
        return snapshot;
    }

    private static boolean isPositiveInteger(final Object value) {
        if (!(value instanceof Number number)) {
            return false;
        }
        final long longValue = number.longValue();
        return longValue > 0 && number.doubleValue() == (double) longValue;
    }

    private static ResponseEntity<RouterResponse<Map<String, Object>>> badRequest(final String message) {
        return ResponseEntity.badRequest()
                .body(RouterResponse.error(message, ErrorCode.INVALID_REQUEST.code()));
    }
}
