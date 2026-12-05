package org.unreal.modelrouter.router.adapter.processor;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.pii.ReversiblePiiService;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.cache.CachedStreamingResponse;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * 流式响应缓存写入的 PII 防护（issue #1287(b)）.
 *
 * <p>缺陷：写缓存用的是 {@code detokenizeChunk} 还原后的明文 —— 可逆脱敏占位符被
 * 还原成明文再落 Redis，缓存层成为 PII 明文存储库，任何能读 Redis 的人都能拿到。</p>
 *
 * <p>修复方案（fail-safe）：detokenize 前的文本若含可逆脱敏占位符（或 detokenize 后
 * 仍有残留 = 还原不完整），整条响应<b>不写</b>精确缓存与语义缓存并记 warn。不采用
 * 「存占位符形态、回放时还原」：PII 密文生命周期是请求级（vault 按 scope 隔离 +
 * 短 TTL），缓存 TTL 更长，存占位符跨请求回放必然漏出占位符，或被迫拉长 PII 密文
 * 暴露面。</p>
 */
@DisplayName("流式缓存写入的 PII 防护（#1287(b)）")
class StreamingPiiCacheWriteTest {

    private static final String CACHE_KEY = "spi-key-1";

    /** 响应里带可逆脱敏占位符（模型复述了被替换的占位符 / 或上游残留占位符）。 */
    private static final String PLACEHOLDER_CHUNK = "{\"content\":\"联系方式 [PII_1]\"}";

    /** 干净响应（回归：修复不得破坏缓存命中率）。 */
    private static final String CLEAN_CHUNK = "{\"content\":\"你好，答案是 42\"}";

    private ResponseCacheService responseCacheService;

    private SemanticCacheService semanticCacheService;

    private ReversiblePiiService reversiblePiiService;

    private WebClient client;

    private String upstreamChunk;

    @BeforeEach
    void setUp() {
        responseCacheService = mock(ResponseCacheService.class);
        semanticCacheService = mock(SemanticCacheService.class);
        reversiblePiiService = mock(ReversiblePiiService.class);

        // 占位符语义与真实 ReversiblePiiService 一致：数 "[" + placeholderPrefix（默认 PII）+ "_"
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
        // tokenizeNow 同样原样返回（mock 默认返回 null 会让 outboundPiiBody 为 null）
        lenient().when(reversiblePiiService.tokenizeNow(any(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));

        final DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        client = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header("Content-Type", "text/event-stream")
                        .body(Flux.just("data: " + upstreamChunk + "\n\n", "data: [DONE]\n\n")
                                .map(chunk -> buffers.wrap(chunk.getBytes(StandardCharsets.UTF_8))))
                        .build()))
                .build();
    }

    @Test
    @DisplayName("SPII-001 响应含可逆脱敏占位符：不写精确缓存、不写语义缓存（fail-safe）")
    void skipsCacheWriteWhenChunkCarriesPiiPlaceholder() {
        upstreamChunk = PLACEHOLDER_CHUNK;

        runStream();

        // #1450 起写缓存切到 boundedElastic 异步执行，断言必须允许一个短暂窗口
        verify(responseCacheService, after(300).never()).store(any(), any());
        verify(semanticCacheService, after(300).never()).put(any(), any(), any());
    }

    @Test
    @DisplayName("SPII-002 干净响应照常写缓存（回归：修复不破坏缓存命中率）")
    void writesCacheForCleanResponse() {
        upstreamChunk = CLEAN_CHUNK;

        runStream();

        final ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        // #1450 起写缓存切到 boundedElastic 异步执行
        verify(responseCacheService, timeout(2000)).store(eq(CACHE_KEY), captor.capture());
        assertThat(captor.getValue()).isInstanceOf(CachedStreamingResponse.class);
        final CachedStreamingResponse cached = (CachedStreamingResponse) captor.getValue();
        assertThat(String.join("", cached.chunks())).contains(CLEAN_CHUNK);
        assertThat(String.join("", cached.chunks())).doesNotContain("PII");
    }

    /** 构造最小合法 Chat 请求（照 StreamingCacheCompletenessTest 的夹具形状）。 */
    private static ChatDTO.Request chatRequest() {
        return new ChatDTO.Request("qwen3:4b",
                List.of(new ChatDTO.Message("user", "hello", null)),
                true, 256, 0.0, null, null, null, null, null, null, null);
    }

    /** 全链路：模拟上游 SSE 流（一帧负载 + [DONE]），订阅后 doOnComplete 才触发写缓存判定。 */
    @SuppressWarnings("unchecked")
    private void runStream() {
        final ResponseTransformer transformer = mock(ResponseTransformer.class);
        lenient().when(transformer.transformStreamChunk(anyString()))
                .thenAnswer(inv -> inv.getArgument(0));

        final StreamingRequestProcessor processor = new StreamingRequestProcessor(transformer);
        ReflectionTestUtils.setField(processor, "responseCacheService", responseCacheService);
        ReflectionTestUtils.setField(processor, "reversiblePiiService", reversiblePiiService);
        ReflectionTestUtils.setField(processor, "semanticCacheService", semanticCacheService);

        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, CACHE_KEY);
        final ServerHttpRequest httpRequest = mock(ServerHttpRequest.class);
        lenient().when(httpRequest.getAttributes()).thenReturn(attributes);
        final ModelInstance instance = mock(ModelInstance.class);
        lenient().when(instance.getName()).thenReturn("inst-1");
        lenient().when(instance.getBaseUrl()).thenReturn("http://127.0.0.1:8080");
        lenient().when(instance.getHeaders()).thenReturn(Map.of());

        final Mono<? extends ResponseEntity<?>> result = processor.processStreamingRequest(
                chatRequest(), "Bearer x", client, "/v1/chat/completions", instance,
                null, "openai", httpRequest);

        final ResponseEntity<?> entity = result.block();
        // 流式响应体是惰性 Flux：必须订阅，doOnComplete 的写缓存判定才执行
        ((Flux<?>) entity.getBody()).collectList().block();
    }
}
