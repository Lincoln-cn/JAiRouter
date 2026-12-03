package org.unreal.modelrouter.monitor.callhistory.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 摘要开关的配置更新链路测试（issue #1415）。
 *
 * <p>守卫契约：{@code requestBodySummaryEnabled} / {@code responseBodySummaryEnabled}
 * 可经 {@code PUT /api/config/call-history} 更新（可选字段，未提供保持现值），非法值 400；
 * 更新写入 {@link CallHistoryProperties} 后立即生效（消费方 = ApiCallHistoryService 的
 * SUMMARY 摘要生成）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CallHistoryConfigController 摘要开关更新测试 (#1415)")
class CallHistoryConfigSummaryToggleTest {

    @Mock
    private CallHistoryProperties callHistoryProperties;

    @Mock
    private SecurityAuditService securityAuditService;

    @Mock
    private RecordContentCipher recordContentCipher;

    @InjectMocks
    private CallHistoryConfigController controller;

    private void stubConfigGetters() {
        when(callHistoryProperties.getMaxContentLength()).thenReturn(65536);
        when(callHistoryProperties.getRetentionDays()).thenReturn(30);
        when(callHistoryProperties.getMaxRecords()).thenReturn(10000L);
        when(callHistoryProperties.isEnabled()).thenReturn(true);
        when(callHistoryProperties.isRequestBodySummaryEnabled()).thenReturn(true);
        when(callHistoryProperties.isResponseBodySummaryEnabled()).thenReturn(true);
        when(callHistoryProperties.getSlowCallThresholdMs()).thenReturn(1000L);
        when(callHistoryProperties.getEncryptionKeySource()).thenReturn("auto");
        when(securityAuditService.recordEvent(any())).thenReturn(reactor.core.publisher.Mono.empty());
    }

    @Test
    @DisplayName("PUT 带两个开关字段 - 写入 properties 并回显")
    void updateBothSummaryToggles() {
        when(callHistoryProperties.getRecordLevel()).thenReturn(RecordLevel.SUMMARY);
        stubConfigGetters();

        ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(
                Map.of("recordLevel", "SUMMARY",
                        "requestBodySummaryEnabled", "false",
                        "responseBodySummaryEnabled", "true"));

        assertNotNull(response.getBody());
        assertTrue(response.getBody().isSuccess());
        verify(callHistoryProperties).setRequestBodySummaryEnabled(false);
        verify(callHistoryProperties).setResponseBodySummaryEnabled(true);
    }

    @Test
    @DisplayName("PUT 未带开关字段 - 保持现值（不调用 setter）")
    void absentTogglesKeepCurrentValues() {
        when(callHistoryProperties.getRecordLevel()).thenReturn(RecordLevel.METADATA_ONLY);
        stubConfigGetters();

        ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(
                Map.of("recordLevel", "SUMMARY"));

        assertNotNull(response.getBody());
        assertTrue(response.getBody().isSuccess());
        verify(callHistoryProperties, never()).setRequestBodySummaryEnabled(anyBoolean());
        verify(callHistoryProperties, never()).setResponseBodySummaryEnabled(anyBoolean());
    }

    @Test
    @DisplayName("PUT 开关非法值 - 400 且不更新任何配置")
    void invalidToggleValueRejected() {
        // 开关校验先于读取旧值，400 早退路径不消费 getRecordLevel，不设桩（Mockito 严格桩）
        ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(
                Map.of("recordLevel", "SUMMARY", "requestBodySummaryEnabled", "yes"));

        assertNotNull(response.getBody());
        assertFalse(response.getBody().isSuccess());
        assertEquals(400, response.getStatusCode().value());
        verify(callHistoryProperties, never()).setRecordLevel(any());
        verify(callHistoryProperties, never()).setRequestBodySummaryEnabled(anyBoolean());
    }

    @Test
    @DisplayName("PUT 缺 recordLevel - 仍为 400（原契约回归）")
    void recordLevelStillRequired() {
        ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(
                Map.of("requestBodySummaryEnabled", "false"));

        assertNotNull(response.getBody());
        assertFalse(response.getBody().isSuccess());
        assertEquals(400, response.getStatusCode().value());
    }
}
