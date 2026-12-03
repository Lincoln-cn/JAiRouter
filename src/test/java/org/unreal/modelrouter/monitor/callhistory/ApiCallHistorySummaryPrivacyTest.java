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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 调用历史摘要列隐私测试（issue #1397）
 *
 * <p>守卫契约：<b>摘要列（requestBodySummary / responseBodySummary）在任何 RecordLevel 下都不落正文明文</b>。
 * FULL 模式正文走加密列、摘要列只记 {@code [encrypted] len=N} 占位；默认 METADATA_ONLY 一律不落内容 ——
 * 摘要列置 null（含外部摄取面 {@code POST /record} 投喂正文的场景，正文直接丢弃）。
 * 不做正则脱敏（PII 形态脱不干净），断言覆盖原文片段与手机号/身份证/邮箱/密钥形态两类。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ApiCallHistoryService 摘要列隐私测试 (#1397)")
class ApiCallHistorySummaryPrivacyTest {

    private static final String SENSITIVE_BODY =
            "{\"user\":\"张三\",\"phone\":\"13800138000\",\"idCard\":\"110101199001011234\","
                    + "\"email\":\"zhangsan@example.com\",\"apiKey\":\"sk-A1b2C3d4E5f6G7h8I9j0\","
                    + "\"prompt\":\"帮我给王五写一封邀请信\"}";

    private static final Pattern PHONE_PATTERN = Pattern.compile("1[3-9]\\d{9}");
    private static final Pattern ID_CARD_PATTERN = Pattern.compile("\\d{17}[\\dXx]");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.]+");
    private static final Pattern SECRET_KEY_PATTERN = Pattern.compile("sk-[A-Za-z0-9_-]{16,}");

    @Mock
    private ApiCallHistoryRepository repository;

    @InjectMocks
    private ApiCallHistoryService service;

    private CallHistoryProperties properties;

    @BeforeEach
    void setUp() throws Exception {
        properties = new CallHistoryProperties();
        properties.setEnabled(true);

        // 真实 AES 密钥的 RecordContentCipher（同 ApiCallHistoryServiceRecordLevelTest 的注入手法）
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
                .traceId("trace-privacy-001")
                .requestId("req-privacy-001")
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
    @DisplayName("FULL - 摘要列不含原文与手机号/身份证/邮箱形态，正文只在加密列可回看")
    void testFullModeSummaryHidesPlaintext() {
        properties.setRecordLevel(RecordLevel.FULL);

        CallHistoryRecordDTO dto = createTestRecord();
        dto.setRequestBody(SENSITIVE_BODY);
        dto.setResponseBody(SENSITIVE_BODY);

        ApiCallHistoryEntity result = service.record(dto);

        // 加密列有内容
        assertNotNull(result.getRequestBodyEncrypted(), "FULL 应有加密请求体");
        assertNotNull(result.getResponseBodyEncrypted(), "FULL 应有加密响应体");

        String requestSummary = result.getRequestBodySummary();
        // 第一条断言（A/B 反证靶点）：摘要不得含原文片段
        assertSummaryHides(requestSummary, "张三");
        assertSummaryHides(requestSummary, "13800138000");
        assertSummaryHides(requestSummary, "110101199001011234");
        assertSummaryHides(requestSummary, "zhangsan@example.com");
        assertSummaryHides(requestSummary, "sk-A1b2C3d4E5f6G7h8I9j0");
        assertSummaryHides(requestSummary, "帮我给王五写一封邀请信");
        // 形态断言：摘要中不得出现任何手机号/身份证/邮箱形态
        assertNoPiiShape(requestSummary);
        assertNoPiiShape(result.getResponseBodySummary());

        // 内容不丢：加密列可完整回看（隐私修复不牺牲 FULL 模式的排查能力）
        ApiCallHistoryEntity decrypted = service.decryptBodies(result);
        assertEquals(SENSITIVE_BODY, decrypted.getRequestBodyDecrypted(),
                "FULL 加密列应能完整解密回原文");
        assertEquals(SENSITIVE_BODY, decrypted.getResponseBodyDecrypted(),
                "FULL 加密列应能完整解密回原文");
    }

    @Test
    @DisplayName("FULL - 无正文时摘要为空")
    void testFullModeSummaryNullWhenNoBody() {
        properties.setRecordLevel(RecordLevel.FULL);

        ApiCallHistoryEntity result = service.record(createTestRecord());

        assertNull(result.getRequestBodySummary());
        assertNull(result.getResponseBodySummary());
        assertNull(result.getRequestBodyEncrypted());
        assertNull(result.getResponseBodyEncrypted());
    }

    @Test
    @DisplayName("默认 METADATA_ONLY - 内部路径不带正文，摘要为空（回归）")
    void testDefaultLevelSummaryStaysEmpty() {
        // 不设置 recordLevel：钉住默认级别本身
        assertEquals(RecordLevel.METADATA_ONLY, properties.getRecordLevel(),
                "默认记录级别应为 METADATA_ONLY");

        // 内部路径（AdapterMetricsRecorder / StreamingRequestProcessor）在 METADATA_ONLY 下不投喂正文
        ApiCallHistoryEntity result = service.record(createTestRecord());

        assertNull(result.getRequestBodySummary(), "默认模式无正文时请求体摘要应为空");
        assertNull(result.getResponseBodySummary(), "默认模式无正文时响应体摘要应为空");
        assertNull(result.getRequestBodyEncrypted());
        assertNull(result.getResponseBodyEncrypted());
        assertEquals("METADATA_ONLY", result.getRecordLevel());
    }

    @Test
    @DisplayName("默认 METADATA_ONLY - 摄取面投喂正文时摘要也必须为空（元数据模式不落任何内容）")
    void testMetadataOnlyIngestionPathDropsBody() {
        // 模拟 POST /record 摄取面：body 完全由调用方控制，可带任意敏感内容
        CallHistoryRecordDTO dto = createTestRecord();
        dto.setRequestBody(SENSITIVE_BODY);
        dto.setResponseBody(SENSITIVE_BODY);

        ApiCallHistoryEntity result = service.record(dto);

        // 回归断言：即便正文非 null（外部投喂），元数据模式的摘要列也必须留空
        assertNull(result.getRequestBodySummary(),
                "METADATA_ONLY 摘要列必须为空，实际: " + result.getRequestBodySummary());
        assertNull(result.getResponseBodySummary(),
                "METADATA_ONLY 摘要列必须为空，实际: " + result.getResponseBodySummary());
        // 默认模式不捕获内容：无加密列
        assertNull(result.getRequestBodyEncrypted(), "METADATA_ONLY 不应有加密请求体");
        assertNull(result.getResponseBodyEncrypted(), "METADATA_ONLY 不应有加密响应体");
    }

    private static void assertSummaryHides(final String summary, final String secretFragment) {
        assertNotNull(summary, "带正文的记录应生成占位摘要");
        assertFalse(summary.contains(secretFragment),
                "摘要列不得包含明文片段「" + secretFragment + "」，实际摘要: " + summary);
    }

    private static void assertNoPiiShape(final String summary) {
        assertNotNull(summary, "带正文的记录应生成占位摘要");
        for (Pattern piiShape : List.of(PHONE_PATTERN, ID_CARD_PATTERN, EMAIL_PATTERN, SECRET_KEY_PATTERN)) {
            assertFalse(piiShape.matcher(summary).find(),
                    "摘要列不得含手机号/身份证/邮箱形态（" + piiShape.pattern() + "），实际摘要: " + summary);
        }
    }
}
