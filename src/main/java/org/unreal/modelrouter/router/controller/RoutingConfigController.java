package org.unreal.modelrouter.router.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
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
 */
@RestController
@RequestMapping("/api/config/routing")
@Tag(name = "路由行为配置", description = "调用方标签头准入控制")
public class RoutingConfigController {

    private final TagsHeaderProperties tagsHeaderProperties;

    public RoutingConfigController(final TagsHeaderProperties tagsHeaderProperties) {
        this.tagsHeaderProperties = tagsHeaderProperties;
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
     */
    @PutMapping("/tags-header")
    @Operation(summary = "更新调用方标签头配置",
            description = "部分更新 enabled / allowedPrefix，null 字段不修改；"
                    + "allowedPrefix 传空串表示不做命名空间隔离")
    public ResponseEntity<RouterResponse<Map<String, Object>>> updateTagsHeaderConfig(
            @RequestBody final TagsHeaderUpdateRequest request) {
        if (request == null) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("请求体不能为空", ErrorCode.INVALID_REQUEST.code()));
        }
        if (request.enabled == null && request.allowedPrefix == null) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("至少需要指定一个配置项", ErrorCode.INVALID_REQUEST.code()));
        }
        if (request.allowedPrefix != null) {
            tagsHeaderProperties.setAllowedPrefix(request.allowedPrefix.trim());
        }
        if (request.enabled != null) {
            tagsHeaderProperties.setEnabled(request.enabled);
        }
        return ResponseEntity.ok(RouterResponse.success(snapshot(), "标签头配置已更新"));
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("enabled", tagsHeaderProperties.isEnabled());
        snap.put("allowedPrefix", tagsHeaderProperties.getAllowedPrefix());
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
