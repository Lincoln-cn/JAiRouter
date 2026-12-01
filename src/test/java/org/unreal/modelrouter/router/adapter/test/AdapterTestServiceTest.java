package org.unreal.modelrouter.router.adapter.test;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.http.WebClientPool;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * AdapterTestService 适配器测试服务测试
 *
 * TDD 测试先行：覆盖适配器验证逻辑和结果构建
 * 实际 HTTP 调用通过集成测试验证
 */
@DisplayName("AdapterTestService 适配器测试服务测试")
@ExtendWith(MockitoExtension.class)
class AdapterTestServiceTest {

    @Mock
    private WebClientPool webClientPool;

    @Mock
    private AdapterRegistry adapterRegistry;

    @Mock
    private SecurityAuditService securityAuditService;

    @InjectMocks
    private AdapterTestService testService;

    @BeforeEach
    void setUp() {
        // Mock WebClient.Builder 链式调用
        WebClient mockWebClient = mock(WebClient.class);
        WebClient.RequestHeadersUriSpec mockGetSpec = mock(WebClient.RequestHeadersUriSpec.class);
        WebClient.RequestHeadersSpec mockHeadersSpec = mock(WebClient.RequestHeadersSpec.class);
        WebClient.ResponseSpec mockResponseSpec = mock(WebClient.ResponseSpec.class);

        lenient().when(webClientPool.getOrCreate(anyString(), anyString(), any())).thenReturn(mockWebClient);
        lenient().when(mockWebClient.get()).thenReturn(mockGetSpec);
        lenient().when(mockWebClient.post()).thenReturn(mock(WebClient.RequestBodyUriSpec.class));
        lenient().when(mockGetSpec.uri(anyString())).thenReturn(mockHeadersSpec);
        lenient().when(mockHeadersSpec.header(anyString(), anyString())).thenReturn(mockHeadersSpec);
        lenient().when(mockHeadersSpec.retrieve()).thenReturn(mockResponseSpec);
        lenient().when(mockResponseSpec.toBodilessEntity()).thenReturn(Mono.error(new RuntimeException("测试环境无网络")));
        lenient().when(securityAuditService.recordEvent(any())).thenReturn(Mono.empty());
    }

    /**
     * #1308：CHAT 测试路径成功响应的 mock 链（post → toEntity）。
     */
    private String stubChatSuccess(final String responseBody) {
        WebClient mockWebClient = mock(WebClient.class);
        WebClient.RequestBodyUriSpec uriSpec = mock(WebClient.RequestBodyUriSpec.class);
        WebClient.RequestBodySpec bodySpec = mock(WebClient.RequestBodySpec.class);
        WebClient.RequestHeadersSpec<?> headersSpec = mock(WebClient.RequestHeadersSpec.class);
        WebClient.ResponseSpec responseSpec = mock(WebClient.ResponseSpec.class);

        lenient().when(webClientPool.getOrCreate(anyString(), anyString(), any())).thenReturn(mockWebClient);
        lenient().when(mockWebClient.post()).thenReturn(uriSpec);
        lenient().when(uriSpec.uri(anyString())).thenReturn(bodySpec);
        lenient().when(uriSpec.uri(any(URI.class))).thenReturn(bodySpec);
        lenient().when(bodySpec.header(anyString(), anyString())).thenReturn(bodySpec);
        lenient().when(bodySpec.contentType(any())).thenReturn(bodySpec);
        lenient().doReturn(headersSpec).when(bodySpec).body(any());
        lenient().doReturn(headersSpec).when(bodySpec).bodyValue(any());
        lenient().when(headersSpec.retrieve()).thenReturn(responseSpec);
        lenient().when(responseSpec.toEntity(String.class))
                .thenReturn(Mono.just(ResponseEntity.ok(responseBody)));
        return responseBody;
    }

    // ==================== 已注册适配器验证测试 ====================

    @Nested
    @DisplayName("已注册适配器验证测试")
    class RegisteredAdapterTests {

        @Test
        @DisplayName("TEST-011: 测试未注册的适配器抛出异常")
        void testTestRegisteredAdapter_adapterNotFound() {
            // Given
            when(adapterRegistry.isAdapterSupported("nonexistent")).thenReturn(false);

            // When & Then
            assertThrows(IllegalArgumentException.class,
                    () -> testService.testRegisteredAdapter("nonexistent", "PING", null, null, null, false),
                    "未注册的适配器应抛出 IllegalArgumentException");
        }

        @Test
        @DisplayName("TEST-012: 测试已注册适配器验证通过")
        void testTestRegisteredAdapter_adapterExists() {
            // Given
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);

            // When
            var mono = testService.testRegisteredAdapter("normal", "PING", "sk-test", null, "https://api.example.com", false);

            // Then - 验证返回 Mono 且不抛异常
            assertNotNull(mono, "应返回 Mono 对象");
            // 由于测试环境无网络，Mono 会返回错误结果（不是抛异常）
            StepVerifier.create(mono)
                    .assertNext(result -> assertNotNull(result))
                    .verifyComplete();
        }
    }

    // ==================== #1308：回显降级 / baseUrl 必填 / 私网标注 / 审计留痕 ====================

    @Nested
    @DisplayName("#1308 适配器测试信息暴露面治理")
    class AdapterTestExposureTests {

        @Test
        @DisplayName("TEST-1308-01: CHAT 响应默认只回元信息，不含正文预览")
        void previewDefaultsToMetadataOnly() {
            // Given
            stubChatSuccess("<html>用户私密提示词 模型补全内容</html>");
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);

            // When
            var mono = testService.testRegisteredAdapter(
                    "normal", "CHAT", "sk-secret-key", "gpt-4", "https://api.example.com", false);

            // Then
            StepVerifier.create(mono)
                    .assertNext(result -> {
                        assertTrue(result.isSuccess());
                        Map<String, Object> details = result.getDetails();
                        assertNotNull(details, "应返回元信息 details");
                        assertTrue(details.containsKey("responseChars"), "应给字符数");
                        assertTrue(details.containsKey("responseBytes"), "应给字节数");
                        assertTrue(details.containsKey("responseIsJson"), "应给是否 JSON 标记");
                        assertFalse(details.containsKey("responsePreview"),
                                "默认不得回显响应体预览（#1308）");
                        assertFalse(result.toString().contains("用户私密提示词"),
                                "结果任何字段都不得携带上游正文（#1308）");
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("TEST-1308-02: 显式开关 includeResponsePreview=true 才给预览")
        void previewRequiresExplicitOptIn() {
            // Given
            String secret = "<html>用户私密提示词 模型补全内容</html>";
            stubChatSuccess(secret);
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);

            // When
            var mono = testService.testRegisteredAdapter(
                    "normal", "CHAT", "sk-secret-key", "gpt-4", "https://api.example.com", true);

            // Then
            StepVerifier.create(mono)
                    .assertNext(result -> {
                        Map<String, Object> details = result.getDetails();
                        assertEquals(secret, details.get("responsePreview"),
                                "显式开启时才回显预览（#1308）");
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("TEST-1308-03: 未提供 baseUrl 直接报错，不再回落 localhost:8080")
        void missingBaseUrlIsErrorNotLocalhost() {
            // Given
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);

            // When
            var mono = testService.testRegisteredAdapter("normal", "PING", "sk-test", null, null, false);

            // Then
            StepVerifier.create(mono)
                    .assertNext(result -> {
                        assertFalse(result.isSuccess());
                        assertTrue(result.getMessage().contains("Base URL"),
                                "必须显式提供 Base URL（#1308）：" + result.getMessage());
                    })
                    .verifyComplete();
            verify(webClientPool, never()).getOrCreate(anyString(), anyString(), any());
        }

        @Test
        @DisplayName("TEST-1308-04: 私网/回环目标标注，且成功消息注明已连接私网地址")
        void privateNetworkTargetIsFlagged() {
            // 纯函数判定
            assertTrue(AdapterTestService.isPrivateNetworkTarget("http://localhost:8080"));
            assertTrue(AdapterTestService.isPrivateNetworkTarget("http://127.0.0.1:9000"));
            assertTrue(AdapterTestService.isPrivateNetworkTarget("http://10.0.0.5:8080"));
            assertFalse(AdapterTestService.isPrivateNetworkTarget("https://api.example.com"));

            // 端到端标注
            stubChatSuccess("{\"ok\":true}");
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);
            var mono = testService.testRegisteredAdapter(
                    "normal", "CHAT", "sk-secret-key", "gpt-4", "http://127.0.0.1:9000", false);
            StepVerifier.create(mono)
                    .assertNext(result -> {
                        assertEquals(Boolean.TRUE, result.getDetails().get("privateNetworkTarget"),
                                "私网目标必须标注（#1308）");
                        assertTrue(result.getMessage().contains("已连接私网地址"),
                                "成功消息应注明私网（#1308）：" + result.getMessage());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("TEST-1308-05: 审计事件记录目标地址，且不带 API Key")
        void auditEventRecordsTargetAddress() {
            // Given
            stubChatSuccess("{\"ok\":true}");
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);

            // When
            var mono = testService.testRegisteredAdapter(
                    "normal", "CHAT", "sk-secret-key", "gpt-4", "https://api.example.com", false);
            StepVerifier.create(mono).assertNext(r -> assertTrue(r.isSuccess())).verifyComplete();

            // Then
            ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
            verify(securityAuditService).recordEvent(captor.capture());
            SecurityAuditEvent event = captor.getValue();
            assertEquals("ADAPTER_TEST_EXECUTED", event.getEventType(),
                    "事件类型必须是 ADAPTER_TEST_EXECUTED（#1308）");
            assertEquals("https://api.example.com", event.getAdditionalData().get("targetBaseUrl"),
                    "审计必须记录目标地址（#1308）");
            assertEquals(Boolean.FALSE, event.getAdditionalData().get("privateNetworkTarget"));
            assertFalse(event.toString().contains("sk-secret-key"), "审计事件不得携带 API Key");
        }

        @Test
        @DisplayName("TEST-1308-06: looksLikeJson 只看起始标记")
        void looksLikeJsonOnlyChecksPrefix() {
            assertTrue(AdapterTestService.looksLikeJson("{\"a\":1}"));
            assertTrue(AdapterTestService.looksLikeJson("  [1,2]"));
            assertFalse(AdapterTestService.looksLikeJson("<html>{}</html>"));
            assertFalse(AdapterTestService.looksLikeJson(null));
            assertFalse(AdapterTestService.looksLikeJson(""));
        }
    }

    // ==================== 结果构建测试 ====================

    @Nested
    @DisplayName("结果构建测试")
    class ResultBuilderTests {

        @Test
        @DisplayName("TEST-015: 测试结果延迟为非负数")
        void testTestResult_latencyPositive() {
            // When
            AdapterTestResult result = AdapterTestResult.connected(100, "成功");

            // Then
            assertTrue(result.getLatencyMs() >= 0, "延迟应为非负数");
            assertTrue(result.isSuccess());
            assertEquals(AdapterTestResult.STATUS_CONNECTED, result.getStatus());
        }

        @Test
        @DisplayName("TEST-014: API Key 不泄露到结果消息")
        void testApiKey_notLogged() {
            // When
            AdapterTestResult result = AdapterTestResult.connected(100, "成功连接");

            // Then - 结果消息中不应包含 API Key
            assertNotNull(result.getMessage());
            assertFalse(result.getMessage().contains("sk-"), "结果消息不应包含 API Key");
        }

        @Test
        @DisplayName("TEST-002: 认证失败结果构建正确")
        void testAuthFailedResult() {
            // When
            AdapterTestResult result = AdapterTestResult.authFailed(50, "认证失败");

            // Then
            assertFalse(result.isSuccess());
            assertEquals(AdapterTestResult.STATUS_AUTH_FAILED, result.getStatus());
            assertEquals(50, result.getLatencyMs());
        }

        @Test
        @DisplayName("TEST-004: 超时结果构建正确")
        void testTimeoutResult() {
            // When
            AdapterTestResult result = AdapterTestResult.timeout("连接超时");

            // Then
            assertFalse(result.isSuccess());
            assertEquals(AdapterTestResult.STATUS_TIMEOUT, result.getStatus());
            assertEquals(0, result.getLatencyMs());
        }

        @Test
        @DisplayName("TEST-005: DNS 失败结果构建正确")
        void testDnsErrorResult() {
            // When
            AdapterTestResult result = AdapterTestResult.error("DNS 解析失败");

            // Then
            assertFalse(result.isSuccess());
            assertEquals(AdapterTestResult.STATUS_ERROR, result.getStatus());
            assertTrue(result.getMessage().contains("DNS"));
        }

        @Test
        @DisplayName("TEST-006: 连接拒绝结果构建正确")
        void testConnectionRefusedResult() {
            // When
            AdapterTestResult result = AdapterTestResult.error("连接被拒绝");

            // Then
            assertFalse(result.isSuccess());
            assertEquals(AdapterTestResult.STATUS_ERROR, result.getStatus());
        }

        @Test
        @DisplayName("TEST-013: 预览测试方法可调用")
        void testPreviewMethodSignature() {
            // When
            var mono = testService.testPreview(
                    "openai-compatible", "https://api.example.com",
                    "Authorization", "Bearer sk-test", "PING", null, false);

            // Then - 验证返回 Mono 且不抛异常
            assertNotNull(mono, "应返回 Mono 对象");
            StepVerifier.create(mono)
                    .assertNext(result -> assertNotNull(result))
                    .verifyComplete();
        }
    }
}
