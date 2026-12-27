package org.unreal.modelrouter.router.adapter.request;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.pii.PiiDetector;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V5a：非流式请求同样跳过语义缓存、保留精确缓存，且完整调用历史的请求副本脱敏。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("非流式视觉请求缓存与调用历史安全")
class NonStreamingVisionSafetyTest {

    private static final String IMAGE_SECRET = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo=";
    private static final String RAW_IMAGE_DATA = "data:image/png;base64," + IMAGE_SECRET;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private SemanticCacheService semanticCacheService;

    @Mock
    private ResponseCacheService responseCacheService;

    @Mock
    private AdapterMetricsRecorder metricsRecorder;

    @Mock
    private PiiDetector piiDetector;

    @Mock
    private TokenUsageExtractor tokenUsageExtractor;

    private NonStreamingRequestProcessor processor;
    private ModelRouterProperties.ModelInstance instance;
    private final List<String> upstreamBodies = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        when(semanticCacheService.isEnabled()).thenReturn(true);
        when(responseCacheService.isEnabled()).thenReturn(true);
        when(piiDetector.containsSensitive(anyString())).thenReturn(false);
        when(semanticCacheService.find(anyString(), anyString())).thenReturn(Optional.empty());

        processor = new NonStreamingRequestProcessor(
                objectMapper, null, metricsRecorder, tokenUsageExtractor);
        setField("semanticCacheService", semanticCacheService);
        setField("responseCacheService", responseCacheService);
        setField("piiDetector", piiDetector);

        final CallHistoryProperties properties = new CallHistoryProperties();
        properties.setRecordLevel(RecordLevel.FULL);
        setField("callHistoryProperties", properties);

        instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId("inst-vision");
        instance.setName("gpt-4");
        instance.setBaseUrl("http://downstream.local");
    }

    @Test
    @DisplayName("含图非流式：不写语义缓存，仍写精确缓存，历史请求体脱敏")
    void visionRequestProtectsCacheAndHistory() {
        final ChatDTO.Request request = visionRequest();
        final Map<String, Object> transformedRequest = transformedImageRequest();
        final ServerHttpRequest httpRequest = requestWithAttributes();

        final ResponseEntity<?> response = invoke(httpRequest, request, transformedRequest);

        assertNotNull(response);
        verify(semanticCacheService, after(300).never()).put(anyString(), anyString(), any());
        verify(semanticCacheService, never()).find(anyString(), anyString());
        verify(responseCacheService).store(eq("exact-vision-key"), any());

        // A/B：脱敏只作用于记录副本，发往下游的真实图片与 URL query 必须逐字保留。
        assertTrue(upstreamBodies.stream().anyMatch(body -> body.contains(RAW_IMAGE_DATA)));
        assertTrue(upstreamBodies.stream().anyMatch(body -> body.contains("token=SECRET")));

        final ArgumentCaptor<String> requestBody = ArgumentCaptor.forClass(String.class);
        verify(metricsRecorder).recordCompleteCall(
                eq("openai-compat"), anyString(), org.mockito.ArgumentMatchers.anyLong(),
                eq(true), isNull(), isNull(), eq(ServiceType.chat), eq(instance),
                requestBody.capture(), anyString());
        final String recorded = requestBody.getValue();
        assertTrue(recorded.contains("[image data:image/png;base64 36 chars]"));
        assertFalse(recorded.contains(IMAGE_SECRET));
        assertFalse(recorded.contains("SECRET"));

        final ArgumentCaptor<String> estimateInput = ArgumentCaptor.forClass(String.class);
        verify(tokenUsageExtractor).extractAndRecordTokenUsage(
                anyString(), estimateInput.capture(), eq("chat"), eq("openai-compat"),
                eq("gpt-4"), isNull(), isNull());
        assertTrue(estimateInput.getValue().contains(RAW_IMAGE_DATA));
        assertTrue(estimateInput.getValue().contains("token=SECRET"));
        assertFalse(estimateInput.getValue().contains("[image "));
    }

    private ResponseEntity<?> invoke(final ServerHttpRequest httpRequest,
                                     final ChatDTO.Request request,
                                     final Object transformedRequest) {
        upstreamBodies.clear();
        final WebClient client = WebClient.builder()
                .exchangeFunction(outbound -> {
                    upstreamBodies.add(readBody(outbound.body()));
                    return Mono.just(jsonResponse());
                })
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

    private ServerHttpRequest requestWithAttributes() {
        final ServerHttpRequest request = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/chat/completions").build()).getRequest();
        request.getAttributes().put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, "exact-vision-key");
        request.getAttributes().put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE, "tenant:key-1");
        request.getAttributes().put(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE,
                "{\"messages\":[{\"content\":[{\"type\":\"image_url\",\"image_url\":"
                        + "{\"url\":\"" + RAW_IMAGE_DATA + "\"}}]}]}");
        return request;
    }

    /** 把 WebClient 的惰性 BodyInserter 真正写出来，验证上游收到的字节。 */
    private static String readBody(final BodyInserter<?, ? super ClientHttpRequest> inserter) {
        try {
            final MockClientHttpRequest output = new MockClientHttpRequest(
                    HttpMethod.POST, URI.create("http://downstream.local/v1/chat/completions"));
            inserter.insert(output, new BodyInserter.Context() {
                @Override
                public List<org.springframework.http.codec.HttpMessageWriter<?>> messageWriters() {
                    return ServerCodecConfigurer.create().getWriters();
                }

                @Override
                public Optional<org.springframework.http.server.reactive.ServerHttpRequest> serverRequest() {
                    return Optional.empty();
                }

                @Override
                public Map<String, Object> hints() {
                    return Collections.emptyMap();
                }
            }).block();
            return output.getBodyAsString().block();
        } catch (Exception e) {
            throw new IllegalStateException("读取上游请求体失败", e);
        }
    }

    private ChatDTO.Request visionRequest() {
        final List<Map<String, Object>> wireMessages = List.of(Map.of(
                "role", "user",
                "content", List.of(
                        Map.of("type", "text", "text", "describe this image"),
                        Map.of("type", "image_url", "image_url", Map.of("url", RAW_IMAGE_DATA)))));
        final ChatDTO.Options options = ChatDTO.Options.builder().wireMessages(wireMessages).build();
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "describe this image", null)),
                false, 128, 0.7, null, null, null, null, null, null, options, null, null, null);
    }

    private Map<String, Object> transformedImageRequest() {
        final Map<String, Object> transformed = new LinkedHashMap<>();
        transformed.put("model", "gpt-4");
        transformed.put("messages", List.of(Map.of(
                "role", "user",
                "content", List.of(
                        Map.of("type", "text", "text", "describe this image"),
                        Map.of("type", "image_url", "image_url", Map.of("url", RAW_IMAGE_DATA)),
                        Map.of("type", "image_url", "image_url",
                                Map.of("url", "https://raw.githubusercontent.com/example/pic.png?token=SECRET"))))));
        return transformed;
    }

    private ClientResponse jsonResponse() {
        return ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "application/json")
                .body("{\"id\":\"chatcmpl-1\",\"model\":\"gpt-4\",\"choices\":[{\"index\":0,"
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"a small cat\"},"
                        + "\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":4,\"total_tokens\":7}}")
                .build();
    }

    private void setField(final String name, final Object value) throws Exception {
        final Field field = NonStreamingRequestProcessor.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(processor, value);
    }
}
