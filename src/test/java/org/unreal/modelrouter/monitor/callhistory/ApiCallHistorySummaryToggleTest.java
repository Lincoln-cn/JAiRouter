package org.unreal.modelrouter.monitor.callhistory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryRecordDTO;
import org.unreal.modelrouter.persistence.jpa.entity.ApiCallHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ApiCallHistoryRepository;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * SUMMARY 摘要开关接线测试（issue #1415）。
 *
 * <p>守卫契约：{@code requestBodySummaryEnabled} / {@code responseBodySummaryEnabled}
 * 两个配置键（此前只有 CallHistoryConfigController 回显、无任何消费方）现在由
 * {@link ApiCallHistoryService} 在 SUMMARY 模式生成摘要前消费 —— 关闭时对应摘要列
 * 保持为空；开启时按 #1414 的脱敏逻辑写入。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ApiCallHistoryService SUMMARY 摘要开关接线测试 (#1415)")
class ApiCallHistorySummaryToggleTest {

    private static final String SENSITIVE_BODY =
            "{\"user\":\"张三\",\"phone\":\"13800138000\",\"prompt\":\"帮我写一封邀请信\"}";

    @Mock
    private ApiCallHistoryRepository repository;

    @InjectMocks
    private ApiCallHistoryService service;

    private CallHistoryProperties properties;

    @BeforeEach
    void setUp() throws Exception {
        properties = new CallHistoryProperties();
        properties.setEnabled(true);
        properties.setRecordLevel(RecordLevel.SUMMARY);

        javax.crypto.KeyGenerator keyGen = javax.crypto.KeyGenerator.getInstance("AES");
        keyGen.init(256);
        RecordContentCipher realCipher = new RecordContentCipher(keyGen.generateKey());

        var propField = ApiCallHistoryService.class.getDeclaredField("properties");
        propField.setAccessible(true);
        propField.set(service, properties);

        var cipherField = ApiCallHistoryService.class.getDeclaredField("recordContentCipher");
        cipherField.setAccessible(true);
        cipherField.set(service, realCipher);

        when(repository.save(any(ApiCallHistoryEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    private CallHistoryRecordDTO createTestRecord() {
        return CallHistoryRecordDTO.builder()
                .traceId("trace-toggle-001")
                .requestId("req-toggle-001")
                .requestMethod("POST")
                .requestPath("/v1/chat/completions")
                .contentType("application/json")
                .serviceType("chat")
                .modelName("gpt-4")
                .provider("openai")
                .httpStatusCode(200)
                .responseTimeMs(500L)
                .isSuccess(true)
                .build();
    }

    @Test
    @DisplayName("SUMMARY - requestBodySummaryEnabled=false 时请求体摘要为空")
    void requestBodySummaryDisabledWritesNothing() {
        properties.setRequestBodySummaryEnabled(false);

        CallHistoryRecordDTO dto = createTestRecord();
        dto.setRequestBody(SENSITIVE_BODY);

        ApiCallHistoryEntity result = service.record(dto);

        assertNull(result.getRequestBodySummary(),
                "requestBodySummaryEnabled=false 时请求体摘要必须为空，实际: " + result.getRequestBodySummary());
    }

    @Test
    @DisplayName("SUMMARY - responseBodySummaryEnabled=false 时响应体摘要为空")
    void responseBodySummaryDisabledWritesNothing() {
        properties.setResponseBodySummaryEnabled(false);

        CallHistoryRecordDTO dto = createTestRecord();
        dto.setResponseBody(SENSITIVE_BODY);

        ApiCallHistoryEntity result = service.record(dto);

        assertNull(result.getResponseBodySummary(),
                "responseBodySummaryEnabled=false 时响应体摘要必须为空，实际: " + result.getResponseBodySummary());
    }

    @Test
    @DisplayName("SUMMARY - 两键均 true 时按 #1414 脱敏逻辑写入摘要")
    void bothEnabledWritesRedactedSummary() {
        properties.setRequestBodySummaryEnabled(true);
        properties.setResponseBodySummaryEnabled(true);

        CallHistoryRecordDTO dto = createTestRecord();
        dto.setRequestBody(SENSITIVE_BODY);
        dto.setResponseBody(SENSITIVE_BODY);

        ApiCallHistoryEntity result = service.record(dto);

        assertNotNull(result.getRequestBodySummary(), "开关开启时应生成请求体摘要");
        assertNotNull(result.getResponseBodySummary(), "开关开启时应生成响应体摘要");
        // #1414 的脱敏逻辑必须仍然生效（两键为 true 不是绕过遮蔽的通道）
        assertTrue(!result.getRequestBodySummary().contains("13800138000"),
                "开启时摘要仍须脱敏，实际: " + result.getRequestBodySummary());
        assertTrue(!result.getResponseBodySummary().contains("13800138000"),
                "开启时摘要仍须脱敏，实际: " + result.getResponseBodySummary());
    }
}
