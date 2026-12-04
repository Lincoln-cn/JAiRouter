package org.unreal.modelrouter.monitor.callhistory;

import java.util.List;
import java.util.regex.Pattern;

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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * SUMMARY 模式摘要列脱敏测试（issue #1414）。
 *
 * <p>守卫契约：<b>SUMMARY 模式写入摘要列的请求体/响应体预览必须先经遮蔽</b> ——
 * 手机号、身份证、邮箱、sk- 密钥、Bearer Token 不得以明文进摘要列。此前只有响应体
 * 在适配器层走了 {@code SanitizationService}，请求体（含流式成功/中断两条路径）与
 * 外部摄取面 {@code POST /record} 投喂的正文从未脱敏。METADATA_ONLY 下摘要仍必须为空。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ApiCallHistoryService SUMMARY 摘要脱敏测试 (#1414)")
class ApiCallHistorySummaryRedactionTest {

    private static final String SENSITIVE_BODY =
            "{\"user\":\"张三\",\"phone\":\"13800138000\",\"idCard\":\"110101199001011234\","
                    + "\"email\":\"zhangsan@example.com\",\"apiKey\":\"sk-A1b2C3d4E5f6G7h8I9j0\","
                    + "\"authorization\":\"Bearer abc.def-123\","
                    + "\"prompt\":\"帮我给王五写一封邀请信\"}";

    private static final Pattern PHONE_PATTERN = Pattern.compile("1[3-9]\\d{9}");
    private static final Pattern ID_CARD_PATTERN = Pattern.compile("\\d{17}[\\dXx]");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.]+");
    private static final Pattern SECRET_KEY_PATTERN = Pattern.compile("sk-[A-Za-z0-9_-]{8,}");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._@\\-]+");

    @Mock
    private ApiCallHistoryRepository repository;

    @InjectMocks
    private ApiCallHistoryService service;

    private CallHistoryProperties properties;

    @BeforeEach
    void setUp() throws Exception {
        properties = new CallHistoryProperties();
        properties.setEnabled(true);

        // 真实 AES 密钥的 RecordContentCipher（同 ApiCallHistorySummaryPrivacyTest 的注入手法）
        javax.crypto.KeyGenerator keyGen = javax.crypto.KeyGenerator.getInstance("AES");
        keyGen.init(256);
        javax.crypto.SecretKey testKey = keyGen.generateKey();
        RecordContentCipher realCipher = new RecordContentCipher(testKey);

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
                .traceId("trace-redaction-001")
                .requestId("req-redaction-001")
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
    @DisplayName("SUMMARY - 含手机号等 PII 的请求/响应摘要必须被遮蔽（issue #1414 验收）")
    void summaryModeRedactsPii() {
        properties.setRecordLevel(RecordLevel.SUMMARY);

        CallHistoryRecordDTO dto = createTestRecord();
        dto.setRequestBody(SENSITIVE_BODY);
        dto.setResponseBody(SENSITIVE_BODY);

        ApiCallHistoryEntity result = service.record(dto);

        String requestSummary = result.getRequestBodySummary();
        String responseSummary = result.getResponseBodySummary();
        assertNotNull(requestSummary, "SUMMARY 应生成请求体摘要");
        assertNotNull(responseSummary, "SUMMARY 应生成响应体摘要");

        // 验收断言：含手机号的请求在 SUMMARY 下摘要不含号码
        assertFalse(requestSummary.contains("13800138000"),
                "请求体摘要不得含手机号，实际: " + requestSummary);
        assertFalse(responseSummary.contains("13800138000"),
                "响应体摘要不得含手机号，实际: " + responseSummary);

        // 形态断言：手机号/身份证/邮箱/密钥/Bearer 一律不得以形态残留
        assertNoPiiShape(requestSummary);
        assertNoPiiShape(responseSummary);

        // 可读性保留：非敏感上下文仍可用于排查
        assertFalse(requestSummary.contains("张三") && requestSummary.contains("13800138000"),
                "遮蔽不得整段丢弃上下文");
    }

    @Test
    @DisplayName("METADATA_ONLY - 摘要仍为空（issue #1414 验收回归）")
    void metadataOnlyStaysEmpty() {
        properties.setRecordLevel(RecordLevel.METADATA_ONLY);

        CallHistoryRecordDTO dto = createTestRecord();
        dto.setRequestBody(SENSITIVE_BODY);
        dto.setResponseBody(SENSITIVE_BODY);

        ApiCallHistoryEntity result = service.record(dto);

        assertNull(result.getRequestBodySummary(),
                "METADATA_ONLY 请求体摘要必须为空，实际: " + result.getRequestBodySummary());
        assertNull(result.getResponseBodySummary(),
                "METADATA_ONLY 响应体摘要必须为空，实际: " + result.getResponseBodySummary());
    }

    private static void assertNoPiiShape(final String summary) {
        for (Pattern piiShape : List.of(PHONE_PATTERN, ID_CARD_PATTERN, EMAIL_PATTERN,
                SECRET_KEY_PATTERN, BEARER_PATTERN)) {
            assertFalse(piiShape.matcher(summary).find(),
                    "摘要列不得含 PII/密钥形态（" + piiShape.pattern() + "），实际摘要: " + summary);
        }
    }
}
