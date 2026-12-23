package org.unreal.modelrouter.router.adapter.request;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.pii.PiiDetector;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Mono;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2028：非流式语义缓存写入文本必须使用读侧同源的原始请求文本，
 * 不能复用调用历史捕获（受 recordLevel 与 maxContentLength 截断影响）。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("NonStreamingRequestProcessor 语义缓存写入文本独立性测试")
class NonStreamingSemanticWriteTextTest {

    private static final String TENANT_SCOPE = "tenant:key-1";
    private static final String RAW_TEXT =
            "{\"model\":\"gpt-4\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],"
                    + "\"temperature\":0.2,\"top_k\":40}";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private SemanticCacheService semanticCacheService;

    @Mock
    private PiiDetector piiDetector;

    private NonStreamingRequestProcessor processor;
    private ModelRouterProperties.ModelInstance instance;

    @BeforeEach
    void setUp() throws Exception {
        when(semanticCacheService.isEnabled()).thenReturn(true);
        when(piiDetector.containsSensitive(anyString())).thenReturn(false);

        processor = new NonStreamingRequestProcessor(
                objectMapper, null, null, mock(TokenUsageExtractor.class));
        setField("semanticCacheService", semanticCacheService);
        setField("piiDetector", piiDetector);

        instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId("inst-semantic");
        instance.setName("gpt-4");
        instance.setBaseUrl("http://downstream.local");
    }

    @Test
    @DisplayName("默认 METADATA_ONLY：语义缓存仍以读侧原始文本写入")
    void defaultRecordLevelStillWritesSemanticCache() {
        final ChatDTO.Request request = chatRequest();

        final ResponseEntity<?> response = invoke(requestWithSemanticAttributes(RAW_TEXT), request, request);

        assertNotNull(response);
        verify(semanticCacheService, timeout(5000)).put(eq(TENANT_SCOPE), eq(RAW_TEXT), any());
    }

    @Test
    @DisplayName("FULL + 极小截断上限：语义缓存不使用被截断且已改写的捕获文本")
    void fullRecordLevelWithTruncationStillUsesRawSemanticText() throws Exception {
        final CallHistoryProperties properties = new CallHistoryProperties();
        properties.setRecordLevel(RecordLevel.FULL);
        properties.setMaxContentLength(16);
        setField("callHistoryProperties", properties);

        final ChatDTO.Request request = chatRequest();
        // 模拟适配器改写：原请求顶层 top_k 在转换后进入 extra_body，签名与原文不同。
        final Map<String, Object> transformedRequest = Map.of(
                "model", "gpt-4",
                "extra_body", Map.of("top_k", 40),
                "messages", List.of(Map.of("role", "user", "content", "hello")));

        final ResponseEntity<?> response =
                invoke(requestWithSemanticAttributes(RAW_TEXT), request, transformedRequest);

        assertNotNull(response);
        verify(semanticCacheService, timeout(5000)).put(eq(TENANT_SCOPE), eq(RAW_TEXT), any());
    }

    @Test
    @DisplayName("属性缺失时回落为序列化原始请求对象，同样不依赖调用历史截断")
    void fallsBackToOriginalRequestSerializationWhenAttributeMissing() throws Exception {
        final CallHistoryProperties properties = new CallHistoryProperties();
        properties.setRecordLevel(RecordLevel.FULL);
        properties.setMaxContentLength(16);
        setField("callHistoryProperties", properties);

        final ChatDTO.Request request = chatRequest();
        final String expected = objectMapper.writeValueAsString(request);

        final ResponseEntity<?> response = invoke(
                requestWithSemanticAttributes(null), request, Map.of("model", "gpt-4", "transformed", true));

        assertNotNull(response);
        verify(semanticCacheService, timeout(5000)).put(eq(TENANT_SCOPE), eq(expected), any());
    }

    private ResponseEntity<?> invoke(final ServerHttpRequest httpRequest,
                                     final ChatDTO.Request request,
                                     final Object transformedRequest) {
        final WebClient client = WebClient.builder()
                .exchangeFunction(ignored -> Mono.just(jsonResponse()))
                .build();
        return processor.processRequest(
                request,
                "Bearer downstream",
                client,
                "/v1/chat/completions",
                instance,
                ServiceType.chat,
                String.class,
                "openai-compat",
                ignored -> transformedRequest,
                response -> response,
                null,
                httpRequest,
                Map.of()
        ).block(Duration.ofSeconds(10));
    }

    private ServerHttpRequest requestWithSemanticAttributes(final String semanticText) {
        final ServerHttpRequest request = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/chat/completions").build()).getRequest();
        request.getAttributes().put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE, TENANT_SCOPE);
        if (semanticText != null) {
            request.getAttributes().put(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE, semanticText);
        }
        return request;
    }

    private ClientResponse jsonResponse() {
        return ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "application/json")
                .body("{\"id\":\"chatcmpl-1\",\"model\":\"gpt-4\",\"choices\":[{\"index\":0,"
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":4,\"total_tokens\":7}}")
                .build();
    }

    private ChatDTO.Request chatRequest() {
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 256, 0.2, null, 40, null, null, null, null, null);
    }

    private void setField(final String name, final Object value) throws Exception {
        final Field field = NonStreamingRequestProcessor.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(processor, value);
    }
}
