package org.unreal.modelrouter.router.adapter.request;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.pii.PiiDetector;
import org.unreal.modelrouter.pii.ReversiblePiiService;
import org.unreal.modelrouter.router.adapter.builder.RequestBuilder;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;

import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 非流式响应缓存写入的 PII 防护（issue #1287(b)）.
 *
 * <p>两层防护：① <b>调用点判定</b> —— detokenize 前的下游响应含可逆脱敏占位符
 * （或还原后仍有残留）时跳过 {@code cacheSuccessfulResponse}（连语义缓存一起跳）；
 * ② <b>L1 启发式判定</b> —— {@code cacheSuccessfulResponse} 写精确缓存前用
 * {@link PiiDetector} 探测 transformedData（与语义缓存既有判定同口径），拦住模型
 * 生成/复述的 PII。</p>
 */
@DisplayName("非流式缓存写入的 PII 防护（#1287(b)）")
class NonStreamingPiiCacheWriteTest {

    private static final String CACHE_KEY = "npi-key-1";

    private static final String RESPONSE_WITH_PLACEHOLDER =
            "{\"choices\":[{\"message\":{\"content\":\"联系方式 [PII_1]\"}}]}";

    private static final String CLEAN_RESPONSE =
            "{\"choices\":[{\"message\":{\"content\":\"你好\"}}]}";

    private ResponseCacheService responseCacheService;

    private SemanticCacheService semanticCacheService;

    private ReversiblePiiService reversiblePiiService;

    private PiiDetector piiDetector;

    private WebClient client;

    private String upstreamBody;

    @BeforeEach
    void setUp() {
        responseCacheService = mock(ResponseCacheService.class);
        semanticCacheService = mock(SemanticCacheService.class);
        piiDetector = mock(PiiDetector.class);
        reversiblePiiService = mock(ReversiblePiiService.class);

        lenient().when(reversiblePiiService.enabled()).thenReturn(true);
        lenient().when(reversiblePiiService.countPlaceholders(anyString())).thenAnswer(inv -> {
            final String text = inv.getArgument(0);
            int count = 0;
            for (int i = 0; (i = text.indexOf("[PII_", i)) >= 0; i++) {
                count++;
            }
            return count;
        });
        lenient().when(reversiblePiiService.detokenizeNow(any(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        lenient().when(piiDetector.containsSensitive(anyString())).thenReturn(false);

        client = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header("Content-Type", "application/json")
                        .body(upstreamBody)
                        .build()))
                .build();
    }

    @Test
    @DisplayName("NPII-001 响应含可逆脱敏占位符（还原不掉）：不写精确缓存、不写语义缓存")
    void skipsCacheWriteWhenResponseCarriesPiiPlaceholder() {
        upstreamBody = RESPONSE_WITH_PLACEHOLDER;

        runRequest();

        verify(responseCacheService, never()).store(any(), any());
        verify(semanticCacheService, never()).put(any(), any(), any());
    }

    @Test
    @DisplayName("NPII-002 干净响应照常写缓存（回归：修复不破坏缓存命中率）")
    void writesCacheForCleanResponse() {
        upstreamBody = CLEAN_RESPONSE;

        runRequest();

        verify(responseCacheService).store(eq(CACHE_KEY), any());
    }

    @Test
    @DisplayName("NPII-003 L1 启发式：模型生成/复述的 PII（探测命中）不写缓存并计数")
    void skipsCacheWriteWhenPiiDetectorFlagsPayload() {
        org.mockito.Mockito.lenient().when(semanticCacheService.isEnabled()).thenReturn(true);
        lenient().when(piiDetector.containsSensitive(anyString())).thenReturn(true);
        final NonStreamingRequestProcessor processor = processor();

        processor.cacheSuccessfulResponse(CACHE_KEY, Map.of("content", "手机号 13800138000"),
                "tenant:1", "用户询问手机号");

        verify(responseCacheService, never()).store(any(), any());
        verify(semanticCacheService, never()).put(any(), any(), any());
        verify(semanticCacheService).countRejectedForPii();
    }

    private void runRequest() {
        final NonStreamingRequestProcessor processor = processor();
        final Mono<? extends ResponseEntity<?>> result = processor.processRequest(
                Map.of("model", "qwen3:4b", "messages", List.of("你好")),
                "Bearer x", client, "/v1/chat/completions", instance(),
                null, String.class, "openai",
                Function.identity(), Function.identity(), null, httpRequest(), Map.of());
        result.onErrorResume(e -> Mono.empty()).block();
    }

    private NonStreamingRequestProcessor processor() {
        final NonStreamingRequestProcessor processor = new NonStreamingRequestProcessor(
                new ObjectMapper(), mock(RequestBuilder.class),
                mock(AdapterMetricsRecorder.class), mock(TokenUsageExtractor.class));
        ReflectionTestUtils.setField(processor, "responseCacheService", responseCacheService);
        ReflectionTestUtils.setField(processor, "reversiblePiiService", reversiblePiiService);
        ReflectionTestUtils.setField(processor, "piiDetector", piiDetector);
        ReflectionTestUtils.setField(processor, "semanticCacheService", semanticCacheService);
        return processor;
    }

    private ServerHttpRequest httpRequest() {
        final ServerHttpRequest httpRequest = mock(ServerHttpRequest.class);
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, CACHE_KEY);
        lenient().when(httpRequest.getAttributes()).thenReturn(attributes);
        return httpRequest;
    }

    private static ModelInstance instance() {
        final ModelInstance instance = mock(ModelInstance.class);
        lenient().when(instance.getName()).thenReturn("inst-1");
        lenient().when(instance.getBaseUrl()).thenReturn("http://127.0.0.1:8080");
        lenient().when(instance.getHeaders()).thenReturn(Map.of());
        return instance;
    }
}
