package org.unreal.modelrouter.monitor.callhistory.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 调用历史配置管理控制器
 * 提供记录治理（Record Governance）配置的查询和修改接口
 *
 * @author JAiRouter Team
 * @since 2.9.2
 */
@Slf4j
@RestController
@RequestMapping("/api/config/call-history")
@RequiredArgsConstructor
@Tag(name = "调用历史配置", description = "调用历史记录治理配置管理接口")
// v2.9.4-fix: RBAC 由 SecurityConfiguration URL 规则保护（/api/config/call-history/** -> ADMIN）
public class CallHistoryConfigController {

    private final CallHistoryProperties callHistoryProperties;
    private final SecurityAuditService securityAuditService;
    private final RecordContentCipher recordContentCipher;

    /**
     * 获取调用历史配置
     */
    @GetMapping
    @Operation(summary = "获取调用历史配置", description = "获取当前调用历史记录治理配置")
    public ResponseEntity<RouterResponse<Map<String, Object>>> getConfig() {
        Map<String, Object> config = buildConfigMap();
        return ResponseEntity.ok(RouterResponse.success(config));
    }

    /**
     * 更新调用历史配置
     * 当前支持修改 recordLevel 字段
     */
    @PutMapping
    @Operation(summary = "更新调用历史配置", description = "更新调用历史记录治理配置（如记录级别）")
    public ResponseEntity<RouterResponse<Map<String, Object>>> updateConfig(
            @RequestBody final Map<String, String> body) {

        String newLevelStr = body.get("recordLevel");
        if (newLevelStr == null || newLevelStr.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("缺少必填字段: recordLevel", ErrorCode.INVALID_REQUEST.code()));
        }

        // 校验枚举值
        RecordLevel newLevel;
        try {
            newLevel = RecordLevel.valueOf(newLevelStr.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error(
                            "无效的 recordLevel 值: " + newLevelStr
                                    + "，有效值: METADATA_ONLY, SUMMARY, FULL",
                            ErrorCode.INVALID_RECORD_LEVEL.code()));
        }

        // issue #1415：摘要开关 requestBodySummaryEnabled / responseBodySummaryEnabled 可经此链路
        // 更新（可选字段，未提供则保持现值）。这两个键的消费方是 ApiCallHistoryService 的 SUMMARY
        // 摘要生成（关闭时对应摘要列不写入），properties 是运行时单例，更新后即时生效。
        // 错误消息自造、不透传异常原文（ErrorMessageExposureCeilingTest 守卫 #1197）。
        final String rawRequestBodyToggle = body.get("requestBodySummaryEnabled");
        final String rawResponseBodyToggle = body.get("responseBodySummaryEnabled");
        if (!isValidOptionalBoolean(rawRequestBodyToggle) || !isValidOptionalBoolean(rawResponseBodyToggle)) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error(
                            "无效的 requestBodySummaryEnabled / responseBodySummaryEnabled 值，有效值: true, false",
                            ErrorCode.INVALID_REQUEST.code()));
        }

        // 记录旧值并更新
        RecordLevel oldLevel = callHistoryProperties.getRecordLevel();
        callHistoryProperties.setRecordLevel(newLevel);
        Boolean newRequestBodySummaryEnabled = parseOptionalBoolean(rawRequestBodyToggle);
        if (newRequestBodySummaryEnabled != null) {
            callHistoryProperties.setRequestBodySummaryEnabled(newRequestBodySummaryEnabled);
        }
        Boolean newResponseBodySummaryEnabled = parseOptionalBoolean(rawResponseBodyToggle);
        if (newResponseBodySummaryEnabled != null) {
            callHistoryProperties.setResponseBodySummaryEnabled(newResponseBodySummaryEnabled);
        }

        log.info("调用历史记录级别已更新: {} -> {}", oldLevel, newLevel);

        // 发送审计事件
        emitRecordLevelChangeAudit(oldLevel, newLevel);

        Map<String, Object> config = buildConfigMap();
        return ResponseEntity.ok(RouterResponse.success(config, "配置已更新"));
    }

    /**
     * 可选布尔字段的取值是否合法（issue #1415）：未提供/空白合法（保持现值），否则须为 true/false。
     */
    private static boolean isValidOptionalBoolean(final String raw) {
        if (raw == null || raw.isBlank()) {
            return true;
        }
        String normalized = raw.trim().toLowerCase();
        return "true".equals(normalized) || "false".equals(normalized);
    }

    /**
     * 解析可选布尔字段（issue #1415）。未提供或空白返回 {@code null}（保持现值）。
     *
     * <p>调用前须先用 {@link #isValidOptionalBoolean} 校验，本方法不再报错。</p>
     */
    private static Boolean parseOptionalBoolean(final String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return Boolean.valueOf(raw.trim().toLowerCase());
    }

    /**
     * 构建配置响应 Map
     *
     * <p>除可写的 {@code recordLevel} 外，其余字段都是只读观测值。其中加密相关字段来自
     * {@link RecordContentCipher} 的实际装配结果，而不是配置里的期望值 ——
     * 这样「配置请求 env、实际回退 auto」这类漂移会在控制台直接可见。
     */
    private Map<String, Object> buildConfigMap() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("recordLevel", callHistoryProperties.getRecordLevel().name());
        config.put("maxContentLength", callHistoryProperties.getMaxContentLength());
        config.put("retentionDays", callHistoryProperties.getRetentionDays());
        config.put("maxRecords", callHistoryProperties.getMaxRecords());
        config.put("enabled", callHistoryProperties.isEnabled());
        config.put("requestBodySummaryEnabled", callHistoryProperties.isRequestBodySummaryEnabled());
        config.put("responseBodySummaryEnabled", callHistoryProperties.isResponseBodySummaryEnabled());
        config.put("slowCallThresholdMs", callHistoryProperties.getSlowCallThresholdMs());
        config.put("encryptionKeySource", callHistoryProperties.getEncryptionKeySource());
        config.put("contentStoredEncrypted", callHistoryProperties.getRecordLevel() == RecordLevel.FULL);
        if (recordContentCipher != null) {
            config.put("encryptionKeySourceRequested", recordContentCipher.keySourceRequested());
            config.put("encryptionKeySourceEffective", recordContentCipher.keySourceEffective());
            config.put("encryptionKeySourceHonored", Objects.equals(
                    recordContentCipher.keySourceRequested(), recordContentCipher.keySourceEffective()));
            config.put("environmentKeyPresent", recordContentCipher.environmentKeyPresent());
            config.put("encryptionAlgorithm", recordContentCipher.algorithm());
            config.put("encryptionKeyFingerprint", recordContentCipher.keyFingerprint());
        }
        return config;
    }

    /**
     * 发送 RECORD_LEVEL_CHANGE 审计事件
     *
     * @param oldLevel 旧记录级别
     * @param newLevel 新记录级别
     */
    private void emitRecordLevelChangeAudit(final RecordLevel oldLevel, final RecordLevel newLevel) {
        try {
            Map<String, Object> additionalData = new LinkedHashMap<>();
            additionalData.put("oldLevel", oldLevel.name());
            additionalData.put("newLevel", newLevel.name());

            SecurityAuditEvent event = SecurityAuditEvent.builder()
                    .eventId(UUID.randomUUID().toString())
                    .eventType(AuditEventType.RECORD_LEVEL_CHANGE.name())
                    .resource("call-history/config")
                    .action("UPDATE")
                    .success(true)
                    .additionalData(additionalData)
                    .build();

            securityAuditService.recordEvent(event).subscribe(
                    v -> log.debug("RECORD_LEVEL_CHANGE 审计事件已记录: {} -> {}", oldLevel, newLevel),
                    e -> log.warn("记录 RECORD_LEVEL_CHANGE 审计事件失败: {}", e.getMessage())
            );
        } catch (Exception e) {
            log.warn("发送 RECORD_LEVEL_CHANGE 审计事件异常: {}", e.getMessage());
        }
    }
}
