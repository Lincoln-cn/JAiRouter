package org.unreal.modelrouter.router.adapter.processor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.monitor.callhistory.ApiCallHistoryRecorder;
import org.unreal.modelrouter.monitor.callhistory.ApiCallHistoryService;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryRecordDTO;
import org.unreal.modelrouter.pii.ReversiblePiiService;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.cache.CachedStreamingResponse;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
import static org.mockito.Mockito.when;

/**
 * V5a：流式视觉请求不得写入语义缓存，保存到调用历史的请求体不得携带图片原文。
 */
@DisplayName("流式视觉请求缓存与调用历史安全")
class StreamingVisionSafetyTest {

    private static final String CACHE_KEY = "vision-stream-key";
    private static final String TENANT_SCOPE = "tenant:vision-stream";
    private static final String SEMANTIC_TEXT = "what is in this picture?";
    private static final String IMAGE_SECRET = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo=";
    private static final String CLEAN_CHUNK = "{\"content\":\"a small cat\"}";

    private ResponseCacheService responseCacheService;
    private SemanticCacheService semanticCacheService;
    private ReversiblePiiService reversiblePiiService;
    private WebClient client;
    private Map<String, Object> requestAttributes;
    private ApiCallHistoryRecorder callHistoryRecorder;
    private CallHistoryProperties callHistoryProperties;
    private final List<String> upstreamBodies = new ArrayList<>();

    @BeforeEach
    void setUp() {
        responseCacheService = mock(ResponseCacheService.class);
        semanticCacheService = mock(SemanticCacheService.class);
        reversiblePiiService = mock(ReversiblePiiService.class);
        callHistoryRecorder = mock(ApiCallHistoryRecorder.class);
        callHistoryProperties = new CallHistoryProperties();
        callHistoryProperties.setRecordLevel(RecordLevel.FULL);
        upstreamBodies.clear();

        lenient().when(semanticCacheService.isEnabled()).thenReturn(true);
        lenient().when(reversiblePiiService.enabled()).thenReturn(false);
        lenient().when(reversiblePiiService.countPlaceholders(anyString())).thenReturn(0);
        lenient().when(reversiblePiiService.detokenizeNow(any(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        lenient().when(reversiblePiiService.tokenizeNow(any(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));

        final DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        client = WebClient.builder()
                .exchangeFunction(request -> {
                    upstreamBodies.add(readBody(request.body()));
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header("Content-Type", "text/event-stream")
                            .body(Flux.just("data: " + CLEAN_CHUNK + "\n\n", "data: [DONE]\n\n")
                                    .map(chunk -> buffers.wrap(chunk.getBytes(StandardCharsets.UTF_8))))
                            .build());
                })
                .build();
    }

    @Test
    @DisplayName("含图流即使带语义缓存属性也跳过语义写入，但仍写精确缓存")
    void imageStreamSkipsSemanticCacheButKeepsExactCache() {
        requestAttributes = semanticAttributes();

        runStream(imageRequest());

        verify(semanticCacheService, after(300).never()).put(anyString(), anyString(), any());
        verify(responseCacheService, timeout(2000)).store(eq(CACHE_KEY), any(CachedStreamingResponse.class));
        // A/B：只脱敏历史副本；上游仍须收到真实图片。
        assertThat(upstreamBodies).isNotEmpty().anyMatch(body -> body.contains(IMAGE_SECRET));
    }

    @Test
    @DisplayName("对照：纯文本流带语义属性时仍正常写语义缓存")
    void plainTextStreamStillWritesSemanticCache() {
        requestAttributes = semanticAttributes();

        runStream(plainRequest());

        verify(semanticCacheService, timeout(2000))
                .put(eq(TENANT_SCOPE), eq(SEMANTIC_TEXT), any(CachedStreamingResponse.class));
    }

    @Test
    @DisplayName("FULL 调用历史中的请求体是脱敏副本，不包含图片 base64")
    void fullCallHistoryStoresRedactedImageRequest() {
        requestAttributes = semanticAttributes();

        runStream(imageRequest());

        final ArgumentCaptor<CallHistoryRecordDTO> captor = ArgumentCaptor.forClass(CallHistoryRecordDTO.class);
        verify(callHistoryRecorder, timeout(5000)).record(captor.capture());
        final String recordedRequest = captor.getValue().getRequestBody();
        assertThat(recordedRequest).contains("what is in this picture?");
        assertThat(recordedRequest).contains("[image data:image/png;base64");
        assertThat(recordedRequest).doesNotContain(IMAGE_SECRET);
        assertThat(upstreamBodies).isNotEmpty().anyMatch(body -> body.contains(IMAGE_SECRET));
    }

    @Test
    @DisplayName("真实异步记录器写入持久化边界时，历史请求体仍为脱敏副本")
    @SuppressWarnings("unchecked")
    void asyncCallHistoryRecorderPersistsOnlyRedactedRequest() {
        final ApiCallHistoryService historyService = mock(ApiCallHistoryService.class);
        final CallHistoryProperties asyncProperties = new CallHistoryProperties();
        asyncProperties.setEnabled(true);
        asyncProperties.setBufferSize(16);
        asyncProperties.setBatchSize(1);
        asyncProperties.setBatchWaitMs(20);
        asyncProperties.setRecordLevel(RecordLevel.FULL);
        final ApiCallHistoryRecorder realRecorder =
                new ApiCallHistoryRecorder(historyService, asyncProperties);
        realRecorder.init();
        try {
            callHistoryRecorder = realRecorder;
            callHistoryProperties = asyncProperties;
            requestAttributes = semanticAttributes();

            runStream(imageRequest());

            final ArgumentCaptor<List<CallHistoryRecordDTO>> captor =
                    ArgumentCaptor.forClass(List.class);
            verify(historyService, timeout(5000)).batchRecord(captor.capture());
            final String persistedRequest = captor.getValue().get(0).getRequestBody();
            assertThat(persistedRequest).contains("what is in this picture?");
            assertThat(persistedRequest).contains("[image data:image/png;base64");
            assertThat(persistedRequest).doesNotContain(IMAGE_SECRET);
            assertThat(upstreamBodies).isNotEmpty().anyMatch(body -> body.contains(IMAGE_SECRET));
        } finally {
            realRecorder.shutdown();
        }
    }

    private Map<String, Object> semanticAttributes() {
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, CACHE_KEY);
        attributes.put(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE, SEMANTIC_TEXT);
        attributes.put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE, TENANT_SCOPE);
        return attributes;
    }

    /** 把 WebClient 的惰性 BodyInserter 真正写出来，验证上游收到的字节。 */
    private static String readBody(final BodyInserter<?, ? super ClientHttpRequest> inserter) {
        try {
            final MockClientHttpRequest output = new MockClientHttpRequest(
                    HttpMethod.POST, URI.create("http://127.0.0.1:8080/v1/chat/completions"));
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

    private static ChatDTO.Request imageRequest() {
        final ChatDTO.Options options = ChatDTO.Options.builder()
                .wireMessages(List.of(Map.of("role", "user", "content", List.of(
                        Map.of("type", "text", "text", SEMANTIC_TEXT),
                        Map.of("type", "image_url", "image_url",
                                Map.of("url", "data:image/png;base64," + IMAGE_SECRET))))))
                .build();
        return new ChatDTO.Request("qwen3:4b",
                List.of(new ChatDTO.Message("user", SEMANTIC_TEXT, null)),
                true, 256, 0.0, null, null, null, null, null, null, options, null, null, null);
    }

    private static ChatDTO.Request plainRequest() {
        return new ChatDTO.Request("qwen3:4b",
                List.of(new ChatDTO.Message("user", SEMANTIC_TEXT, null)),
                true, 256, 0.0, null, null, null, null, null, null, null);
    }

    /**
     * 运行一次完整 SSE 流，触发 doOnComplete 的缓存与调用历史写入。
     */
    @SuppressWarnings("unchecked")
    private void runStream(final ChatDTO.Request request) {
        final ResponseTransformer transformer = mock(ResponseTransformer.class);
        lenient().when(transformer.transformStreamChunk(anyString()))
                .thenAnswer(inv -> inv.getArgument(0));

        final StreamingRequestProcessor processor = new StreamingRequestProcessor(transformer);
        ReflectionTestUtils.setField(processor, "responseCacheService", responseCacheService);
        ReflectionTestUtils.setField(processor, "reversiblePiiService", reversiblePiiService);
        ReflectionTestUtils.setField(processor, "semanticCacheService", semanticCacheService);
        ReflectionTestUtils.setField(processor, "callHistoryRecorder", callHistoryRecorder);
        ReflectionTestUtils.setField(processor, "callHistoryProperties", callHistoryProperties);

        final ServerHttpRequest httpRequest = mock(ServerHttpRequest.class);
        lenient().when(httpRequest.getAttributes()).thenReturn(requestAttributes);
        final ModelInstance instance = mock(ModelInstance.class);
        lenient().when(instance.getName()).thenReturn("inst-vision");
        lenient().when(instance.getBaseUrl()).thenReturn("http://127.0.0.1:8080");
        lenient().when(instance.getHeaders()).thenReturn(Map.of());

        final Mono<? extends ResponseEntity<?>> result = processor.processStreamingRequest(
                request, "Bearer x", client, "/v1/chat/completions", instance,
                null, "openai", httpRequest);
        final ResponseEntity<?> entity = result.block();
        ((Flux<?>) entity.getBody()).collectList().block();
    }
}
