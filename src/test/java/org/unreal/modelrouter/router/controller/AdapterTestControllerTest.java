package org.unreal.modelrouter.router.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.adapter.test.AdapterTestResult;
import org.unreal.modelrouter.router.adapter.test.AdapterTestService;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * AdapterTestController 测试 API 端点测试
 *
 * TDD 测试先行：7 个测试用例覆盖测试 API 端点
 */
@DisplayName("AdapterTestController 测试 API 端点测试")
@ExtendWith(MockitoExtension.class)
class AdapterTestControllerTest {

    @Mock
    private AdapterTestService testService;

    @Mock
    private AdapterRegistry adapterRegistry;

    @InjectMocks
    private AdapterTestController controller;

    // ==================== 测试已注册适配器 ====================

    @Nested
    @DisplayName("测试已注册适配器")
    class TestAdapterTests {

        @Test
        @DisplayName("TEST-API-001: 测试已注册适配器 PING 成功")
        void testTestAdapter_pingSuccess() {
            // Given
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);
            AdapterTestResult testResult = AdapterTestResult.connected(100, "成功");
            when(testService.testRegisteredAdapter("normal", "PING", null, null, "https://api.example.com", false))
                    .thenReturn(Mono.just(testResult));

            Map<String, Object> request = new HashMap<>();
            request.put("testType", "PING");
            request.put("baseUrl", "https://api.example.com");

            // When
            Mono<ResponseEntity<RouterResponse<AdapterTestResult>>> resultMono =
                    controller.testAdapter("normal", request, false);

            // Then
            assertNotNull(resultMono);
            ResponseEntity<RouterResponse<AdapterTestResult>> response = resultMono.block();
            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertTrue(response.getBody().isSuccess());
            assertTrue(response.getBody().getData().isSuccess());
        }

        @Test
        @DisplayName("TEST-API-003: 测试不存在的适配器返回 404")
        void testTestAdapter_adapterNotFound() {
            // Given
            when(adapterRegistry.isAdapterSupported("nonexistent")).thenReturn(false);

            Map<String, Object> request = new HashMap<>();
            request.put("testType", "PING");

            // When
            Mono<ResponseEntity<RouterResponse<AdapterTestResult>>> resultMono =
                    controller.testAdapter("nonexistent", request, false);

            // Then
            // issue #94：失败不再以 200 + success=false 返回，而是 ApiException，
            // 由 GlobalControllerExceptionHandler 映射为对应状态码。
            StepVerifier.create(resultMono)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("ADAPTER_NOT_FOUND", apiEx.getErrorCode());
                        assertEquals(HttpStatus.NOT_FOUND, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("适配器不存在"));
                    })
                    .verify();
        }

        @Test
        @DisplayName("TEST-API-004: 测试服务异常返回 500")
        void testTestAdapter_serviceException() {
            // Given
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);
            when(testService.testRegisteredAdapter(eq("normal"), eq("PING"), any(), any(), any(), anyBoolean()))
                    .thenReturn(Mono.error(new RuntimeException("服务异常")));

            Map<String, Object> request = new HashMap<>();
            request.put("testType", "PING");
            request.put("baseUrl", "https://api.example.com");

            // When
            Mono<ResponseEntity<RouterResponse<AdapterTestResult>>> resultMono =
                    controller.testAdapter("normal", request, false);

            // Then
            // issue #94：异常不再以 200 + success=false 返回，而是 ApiException（500）。
            StepVerifier.create(resultMono)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INTERNAL_ERROR", apiEx.getErrorCode());
                        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("测试失败"));
                    })
                    .verify();
        }
    }

    // ==================== 预览测试 ====================

    @Nested
    @DisplayName("预览测试")
    class TestPreviewTests {

        @Test
        @DisplayName("TEST-API-002b: 缺 baseUrl 返回 400（#1308 不再回落 localhost:8080）")
        void testTestAdapter_missingBaseUrl() {
            // Given
            when(adapterRegistry.isAdapterSupported("normal")).thenReturn(true);

            Map<String, Object> request = new HashMap<>();
            request.put("testType", "PING");
            // baseUrl 缺失

            // When
            Mono<ResponseEntity<RouterResponse<AdapterTestResult>>> resultMono =
                    controller.testAdapter("normal", request, false);

            // Then
            StepVerifier.create(resultMono)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INVALID_REQUEST", apiEx.getErrorCode());
                        assertEquals(HttpStatus.BAD_REQUEST, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("Base URL"),
                                "错误消息应指向 Base URL：" + apiEx.getMessage());
                    })
                    .verify();
            verify(testService, never()).testRegisteredAdapter(any(), any(), any(), any(), any(), anyBoolean());
        }

        @Test
        @DisplayName("TEST-API-005: 预览 PING 测试成功")
        void testTestPreview_pingSuccess() {
            // Given
            AdapterTestResult testResult = AdapterTestResult.connected(100, "成功");
            when(testService.testPreview(anyString(), anyString(), anyString(), anyString(), anyString(), any(),
                    anyBoolean()))
                    .thenReturn(Mono.just(testResult));

            Map<String, Object> request = new HashMap<>();
            request.put("type", "openai-compatible");
            request.put("baseUrl", "https://api.deepseek.com");
            request.put("authHeaderName", "Authorization");
            request.put("authHeaderPrefix", "Bearer ");
            request.put("testType", "PING");

            // When
            Mono<ResponseEntity<RouterResponse<AdapterTestResult>>> resultMono =
                    controller.testPreview(request, false);

            // Then
            assertNotNull(resultMono);
            ResponseEntity<RouterResponse<AdapterTestResult>> response = resultMono.block();
            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertTrue(response.getBody().isSuccess());
        }

        @Test
        @DisplayName("TEST-API-006: 预览测试缺少 baseUrl 返回 400")
        void testTestPreview_missingBaseUrl() {
            // Given
            Map<String, Object> request = new HashMap<>();
            request.put("type", "openai-compatible");
            request.put("testType", "PING");
            // baseUrl 缺失

            // When
            Mono<ResponseEntity<RouterResponse<AdapterTestResult>>> resultMono =
                    controller.testPreview(request, false);

            // Then
            // issue #94：参数校验失败不再以 200 + success=false 返回，而是 ApiException（400）。
            StepVerifier.create(resultMono)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INVALID_REQUEST", apiEx.getErrorCode());
                        assertEquals(HttpStatus.BAD_REQUEST, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("Base URL"));
                    })
                    .verify();
        }

        @Test
        @DisplayName("TEST-API-007: 预览测试缺少 type 返回 400")
        void testTestPreview_missingType() {
            // Given
            Map<String, Object> request = new HashMap<>();
            request.put("baseUrl", "https://api.deepseek.com");
            request.put("testType", "PING");
            // type 缺失

            // When
            Mono<ResponseEntity<RouterResponse<AdapterTestResult>>> resultMono =
                    controller.testPreview(request, false);

            // Then
            // issue #94：参数校验失败不再以 200 + success=false 返回，而是 ApiException（400）。
            StepVerifier.create(resultMono)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INVALID_REQUEST", apiEx.getErrorCode());
                        assertEquals(HttpStatus.BAD_REQUEST, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("适配器类型"));
                    })
                    .verify();
        }
    }
}
