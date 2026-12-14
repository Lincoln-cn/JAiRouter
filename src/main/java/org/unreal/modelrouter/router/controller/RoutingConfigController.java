package org.unreal.modelrouter.router.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.router.config.TagsHeaderConfigStore;
import org.unreal.modelrouter.router.config.TagsHeaderConfigSyncService;
import org.unreal.modelrouter.router.model.TagsHeaderProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 路由行为运行时配置：调用方标签头（{@code X-JAiRouter-Tags}）的准入控制。
 *
 * <p>对应 issue #1734 引入的 {@link TagsHeaderProperties}。改动前这两个开关只能写 yml，
 * 控制台没有任何入口，运维无法在界面上收紧调用方可圈选的标签范围。</p>
 *
 * <p>写权限由 URL 规则 {@code /api/config/routing/**} 绑定到
 * {@code config:routing:write}，与同类 config controller 一致，
 * 不在方法上加 {@code @PreAuthorize}（URL 规则先于方法级注解生效，两处同时写会互相遮蔽）。</p>
 *
 * <p><b>持久化与多副本（issue #1776）</b>：原先 PUT 只写本副本内存，重启回退
 * {@code config/router/tags-header.yml}、多副本各记各的。现在写入顺序是
 * 「落库 → 改本副本内存 → 广播集群事件」：落库失败返回 500 且内存保持旧值；
 * 其它副本收到事件立即重读，事件通道未启用或事件丢失时由
 * {@code sync-interval-ms} 轮询兜底。</p>
 */
@RestController
@RequestMapping("/api/config/routing")
@Tag(name = "路由行为配置", description = "调用方标签头准入控制")
public class RoutingConfigController {

    private static final Logger log = LoggerFactory.getLogger(RoutingConfigController.class);

    private final TagsHeaderProperties tagsHeaderProperties;
    private final TagsHeaderConfigStore configStore;
    private final TagsHeaderConfigSyncService syncService;

    public RoutingConfigController(final TagsHeaderProperties tagsHeaderProperties,
                                   final TagsHeaderConfigStore configStore,
                                   final TagsHeaderConfigSyncService syncService) {
        this.tagsHeaderProperties = tagsHeaderProperties;
        this.configStore = configStore;
        this.syncService = syncService;
    }

    /**
     * 读取当前标签头准入配置。
     */
    @GetMapping("/tags-header")
    @Operation(summary = "读取调用方标签头配置")
    public ResponseEntity<RouterResponse<Map<String, Object>>> getTagsHeaderConfig() {
        return ResponseEntity.ok(RouterResponse.success(snapshot()));
    }

    /**
     * 部分更新标签头准入配置。
     *
     * <p>{@code allowedPrefix} 传空串是合法输入，语义为「不做命名空间隔离、接受任意键」，
     * 因此这里只做 trim，不把空串当缺省值处理。</p>
     *
     * <p>{@code synchronized}（#1824）：同一副本内两个并发 PUT 的「读当前值 → 落库 → 改内存」
     * 必须串行，否则后写入的库快照可能先改内存、被另一个请求的旧值覆盖。跨副本仍以库中
     * 最后落库的记录为准（事件/轮询收敛）。</p>
     */
    @PutMapping("/tags-header")
    @Operation(summary = "更新调用方标签头配置",
            description = "部分更新 enabled / allowedPrefix，null 字段不修改；"
                    + "allowedPrefix 传空串表示不做命名空间隔离")
    public synchronized ResponseEntity<RouterResponse<Map<String, Object>>> updateTagsHeaderConfig(
            @RequestBody final TagsHeaderUpdateRequest request) {
        if (request == null) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("请求体不能为空", ErrorCode.INVALID_REQUEST.code()));
        }
        if (request.enabled == null && request.allowedPrefix == null) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("至少需要指定一个配置项", ErrorCode.INVALID_REQUEST.code()));
        }
        final boolean targetEnabled = request.enabled != null ? request.enabled : tagsHeaderProperties.isEnabled();
        final String targetPrefix = request.allowedPrefix != null
                ? request.allowedPrefix.trim()
                : tagsHeaderProperties.getAllowedPrefix();
        try {
            configStore.save(targetEnabled, targetPrefix, currentOperator());
        } catch (RuntimeException e) {
            log.error("标签头配置落库失败，本次修改未生效：{}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(RouterResponse.error("标签头配置保存失败，本次修改未生效",
                            ErrorCode.INTERNAL_ERROR.code()));
        }
        tagsHeaderProperties.setEnabled(targetEnabled);
        tagsHeaderProperties.setAllowedPrefix(targetPrefix);
        syncService.publishChanged();
        return ResponseEntity.ok(RouterResponse.success(snapshot(), "标签头配置已更新"));
    }

    private String currentOperator() {
        final Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication == null ? "unknown" : authentication.getName();
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("enabled", tagsHeaderProperties.isEnabled());
        snap.put("allowedPrefix", tagsHeaderProperties.getAllowedPrefix());
        final TagsHeaderConfigStore.LoadOutcome outcome = configStore.loadOutcome();
        snap.put("source", switch (outcome.source()) {
            case PERSISTED -> "persisted";
            case DEFAULT -> "default";
            case UNREADABLE -> "unreadable";
        });
        return snap;
    }

    /**
     * 更新请求体（包装类型以支持部分更新，null = 不修改）.
     */
    public static class TagsHeaderUpdateRequest {
        /** 是否接受调用方标签参与选路 */
        public Boolean enabled;
        /** 调用方可用的键前缀；空串表示不隔离 */
        public String allowedPrefix;
    }
}
