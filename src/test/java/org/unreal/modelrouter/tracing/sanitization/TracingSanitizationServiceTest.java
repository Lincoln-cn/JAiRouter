package org.unreal.modelrouter.monitor.tracing.sanitization;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.support.TestTracerProviders;
import org.unreal.modelrouter.auth.sanitization.SanitizationService;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.DefaultTracingContext;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.config.TracingSecurityConfig;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * TracingSanitizationService 测试类
 * 
 * @author JAiRouter Team
 * @since 1.0.0
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TracingSanitizationServiceTest {

    @Mock
    private SanitizationService sanitizationService;

    @Mock
    private StructuredLogger structuredLogger;

    @Mock
    private TracingConfiguration tracingConfiguration;

    @Mock
    private TracingSecurityConfig securityConfig;

    @Mock
    private TracingSecurityConfig.SanitizationConfig sanitizationConfig;

    @Mock
    private TracingConfiguration.LoggingConfig loggingConfig;

    private TracingSanitizationService tracingSanitizationService;
    private Tracer tracer;

    @BeforeEach
    void setUp() {
        // 设置配置mock
        when(tracingConfiguration.getSecurity()).thenReturn(securityConfig);
        when(securityConfig.getSanitization()).thenReturn(sanitizationConfig);
        when(sanitizationConfig.isEnabled()).thenReturn(true);
        when(sanitizationConfig.isInheritGlobalRules()).thenReturn(true);
        when(sanitizationConfig.getAdditionalPatterns()).thenReturn(List.of());
        when(sanitizationConfig.getSensitiveAttributes()).thenReturn(List.of());
        
        when(tracingConfiguration.getLogging()).thenReturn(loggingConfig);
        when(loggingConfig.getSensitiveFields()).thenReturn(Set.of("password", "token"));

        // 创建测试用的Tracer
        SdkTracerProvider tracerProvider = TestTracerProviders.sdk();
        tracer = tracerProvider.get("test");

        // 创建服务实例
        tracingSanitizationService = new TracingSanitizationService(
                sanitizationService, tracingConfiguration, structuredLogger);
        tracingSanitizationService.initialize();
    }

    @Test
    void testSanitizeSpanAttributes() {
        // 准备测试数据
        TracingContext context = new DefaultTracingContext(tracer);

        Attributes attributes = Attributes.builder()
                .put(AttributeKey.stringKey("username"), "testuser")
                .put(AttributeKey.stringKey("password"), "secret123")
                .put(AttributeKey.stringKey("email"), "test@example.com")
                .put(AttributeKey.longKey("userId"), 12345L)
                .build();

        // 模拟脱敏服务行为
        when(sanitizationService.sanitizeForStorage("secret123", "text/plain"))
                .thenReturn(Mono.just("***"));
        when(sanitizationService.sanitizeForStorage("test@example.com", "text/plain"))
                .thenReturn(Mono.just("***@***.com"));

        // 执行测试
        Mono<Attributes> result = tracingSanitizationService.sanitizeSpanAttributes(attributes, context);

        // 验证结果
        StepVerifier.create(result)
                .assertNext(sanitizedAttributes -> {
                    assertNotNull(sanitizedAttributes);
                    assertEquals("testuser", sanitizedAttributes.get(AttributeKey.stringKey("username")));
                    assertEquals("***", sanitizedAttributes.get(AttributeKey.stringKey("password")));
                    assertEquals("***@***.com", sanitizedAttributes.get(AttributeKey.stringKey("email")));
                })
                .verifyComplete();

        verify(sanitizationService).sanitizeForStorage("secret123", "text/plain");
        verify(sanitizationService).sanitizeForStorage("test@example.com", "text/plain");
    }

    @Test
    void testSanitizeEventAttributes() {
        // 准备测试数据
        TracingContext context = new DefaultTracingContext(tracer);

        Map<String, Object> eventAttributes = new HashMap<>();
        eventAttributes.put("action", "login");
        eventAttributes.put("password", "secret123");
        eventAttributes.put("token", "jwt-token");
        eventAttributes.put("count", 10);

        // 模拟脱敏服务行为
        when(sanitizationService.sanitizeForStorage("secret123", "text/plain"))
                .thenReturn(Mono.just("***"));
        when(sanitizationService.sanitizeForStorage("jwt-token", "text/plain"))
                .thenReturn(Mono.just("***"));

        // 执行测试
        Mono<Map<String, Object>> result = tracingSanitizationService.sanitizeEventAttributes("test-event", eventAttributes, context);

        // 验证结果
        StepVerifier.create(result)
                .assertNext(sanitizedAttributes -> {
                    assertNotNull(sanitizedAttributes);
                    assertEquals("login", sanitizedAttributes.get("action"));
                    assertEquals(10, sanitizedAttributes.get("count"));
                    assertEquals("***", sanitizedAttributes.get("password"));
                    assertEquals("***", sanitizedAttributes.get("token"));
                })
                .verifyComplete();
    }

    @Test
    void testSanitizeLogData() {
        // 准备测试数据
        TracingContext context = new DefaultTracingContext(tracer);

        Map<String, Object> logData = new HashMap<>();
        logData.put("message", "User login");
        logData.put("email", "test@example.com");
        logData.put("phone", "13800138000");
        logData.put("level", "INFO");

        // 模拟脱敏服务行为
        when(sanitizationService.sanitizeForStorage("test@example.com", "text/plain"))
                .thenReturn(Mono.just("***@***.com"));
        when(sanitizationService.sanitizeForStorage("13800138000", "text/plain"))
                .thenReturn(Mono.just("138****8000"));

        // 执行测试
        Mono<Map<String, Object>> result = tracingSanitizationService.sanitizeLogData(logData, context);

        // 验证结果
        StepVerifier.create(result)
                .assertNext(sanitizedData -> {
                    assertNotNull(sanitizedData);
                    assertEquals("User login", sanitizedData.get("message"));
                    assertEquals("INFO", sanitizedData.get("level"));
                    assertEquals("***@***.com", sanitizedData.get("email"));
                    assertEquals("138****8000", sanitizedData.get("phone"));
                })
                .verifyComplete();
    }

    @Test
    void testAddTracingSensitiveField() {
        // 执行测试
        tracingSanitizationService.addTracingSensitiveField("api_key");
        
        // 验证结果
        Set<String> sensitiveFields = tracingSanitizationService.getTracingSensitiveFields();
        assertTrue(sensitiveFields.contains("api_key"));
    }

    @Test
    void testRemoveTracingSensitiveField() {
        // 先添加字段
        tracingSanitizationService.addTracingSensitiveField("test_field");
        assertTrue(tracingSanitizationService.getTracingSensitiveFields().contains("test_field"));
        
        // 执行移除测试
        tracingSanitizationService.removeTracingSensitiveField("test_field");
        
        // 验证结果
        Set<String> sensitiveFields = tracingSanitizationService.getTracingSensitiveFields();
        assertFalse(sensitiveFields.contains("test_field"));
    }

    @Test
    void testGetTracingSensitiveFields() {
        // 执行测试
        Set<String> sensitiveFields = tracingSanitizationService.getTracingSensitiveFields();
        
        // 验证结果
        assertNotNull(sensitiveFields);
        // 注意：具体的敏感字段取决于实际实现和配置
        // 应该包含配置中指定的敏感字段
    }

    @Test
    void testSanitizationDisabled() {
        // 设置脱敏禁用
        when(sanitizationConfig.isEnabled()).thenReturn(false);
        
        // 创建新的服务实例
        TracingSanitizationService disabledService = new TracingSanitizationService(
                sanitizationService, tracingConfiguration, structuredLogger);

        // 准备测试数据
        TracingContext context = new DefaultTracingContext(tracer);

        Attributes attributes = Attributes.builder()
                .put(AttributeKey.stringKey("password"), "secret123")
                .build();

        // 执行测试
        Mono<Attributes> result = disabledService.sanitizeSpanAttributes(attributes, context);

        // 验证结果 - 应该返回原始属性
        StepVerifier.create(result)
                .assertNext(sanitizedAttributes -> {
                    assertEquals("secret123", sanitizedAttributes.get(AttributeKey.stringKey("password")));
                })
                .verifyComplete();

        // 验证脱敏服务未被调用
        verify(sanitizationService, never()).sanitizeForStorage(any(), any());
    }

    @Test
    void testSanitizationWithEmptyAttributes() {
        // 准备测试数据
        TracingContext context = new DefaultTracingContext(tracer);

        Attributes emptyAttributes = Attributes.empty();

        // 执行测试
        Mono<Attributes> result = tracingSanitizationService.sanitizeSpanAttributes(emptyAttributes, context);

        // 验证结果
        StepVerifier.create(result)
                .assertNext(sanitizedAttributes -> {
                    assertEquals(0, sanitizedAttributes.size());
                })
                .verifyComplete();

        // 验证脱敏服务未被调用
        verify(sanitizationService, never()).sanitizeForStorage(any(), any());
    }

    @Test
    void testSanitizationError() {
        // 准备测试数据
        TracingContext context = new DefaultTracingContext(tracer);

        Attributes attributes = Attributes.builder()
                .put(AttributeKey.stringKey("password"), "secret123")
                .build();

        // 模拟脱敏服务异常
        when(sanitizationService.sanitizeForStorage("secret123", "text/plain"))
                .thenReturn(Mono.error(new RuntimeException("Sanitization failed")));

        // 执行测试
        Mono<Attributes> result = tracingSanitizationService.sanitizeSpanAttributes(attributes, context);

        // 验证结果 - 应该处理异常并返回原始值或默认值
        StepVerifier.create(result)
                .assertNext(sanitizedAttributes -> {
                    assertNotNull(sanitizedAttributes);
                    // 全局脱敏失败时降级为固定掩码，绝不返回原值
                    assertEquals("***", sanitizedAttributes.get(AttributeKey.stringKey("password")));
                })
                .verifyComplete();
    }

    @Test
    void testInheritGlobalRulesDisabledUsesLocalMask() {
        when(sanitizationConfig.isInheritGlobalRules()).thenReturn(false);
        TracingContext context = new DefaultTracingContext(tracer);
        Attributes attributes = Attributes.builder()
                .put(AttributeKey.stringKey("password"), "secret123")
                .put(AttributeKey.stringKey("username"), "testuser")
                .build();

        TracingSanitizationService service = new TracingSanitizationService(
                sanitizationService, tracingConfiguration, structuredLogger);
        service.initialize();

        StepVerifier.create(service.sanitizeSpanAttributes(attributes, context))
                .assertNext(sanitized -> {
                    assertEquals("***", sanitized.get(AttributeKey.stringKey("password")));
                    assertEquals("testuser", sanitized.get(AttributeKey.stringKey("username")));
                })
                .verifyComplete();
        verify(sanitizationService, never()).sanitizeForStorage(any(), any());
    }

    @Test
    void testInitializeLoadsAdditionalPatternsAndSensitiveAttributes() {
        when(sanitizationConfig.getAdditionalPatterns()).thenReturn(List.of("\\d{11}"));
        when(sanitizationConfig.getSensitiveAttributes()).thenReturn(List.of("custom_secret"));
        when(loggingConfig.getSensitiveFields()).thenReturn(Set.of("api_key"));
        when(sanitizationService.sanitizeForStorage(anyString(), anyString()))
                .thenReturn(Mono.just("***"));

        TracingSanitizationService service = new TracingSanitizationService(
                sanitizationService, tracingConfiguration, structuredLogger);
        service.initialize();

        assertTrue(service.getTracingSensitiveFields().contains("api_key"));
        TracingContext context = new DefaultTracingContext(tracer);

        Attributes attributes = Attributes.builder()
                .put(AttributeKey.stringKey("custom_secret"), "raw-secret")
                .put(AttributeKey.stringKey("note"), "call 13800138000 now")
                .put(AttributeKey.stringKey("normal"), "hello")
                .build();

        StepVerifier.create(service.sanitizeSpanAttributes(attributes, context))
                .assertNext(sanitized -> {
                    assertEquals("***", sanitized.get(AttributeKey.stringKey("custom_secret")));
                    assertEquals("***", sanitized.get(AttributeKey.stringKey("note")));
                    assertEquals("hello", sanitized.get(AttributeKey.stringKey("normal")));
                })
                .verifyComplete();
    }
}
