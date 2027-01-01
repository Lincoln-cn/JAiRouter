package org.unreal.modelrouter.router.adapter.processor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.monitor.service.TokenUsageRecorder;
import org.unreal.modelrouter.router.adapter.UpstreamStreamErrorException;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.AdditionalMatchers.gt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1844 / #1846 / #1847 在流式处理器层的端到端行为：
 * 变换后的 usage/正文提取、上游流内错误事件的失败路径、Anthropic 原生事件直通。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("StreamingRequestProcessor 上游错误与变换后 usage（#1844/#1846/#1847）")
class StreamingUpstreamErrorAndUsageProcessingTest {

    private static final String SSE_EVENT_TERMINATOR = "\n\n";

    @Mock
    private ResponseTransformer responseTransformer;

    @Mock
    private TokenUsageRecorder tokenUsageRecorder;

    private StreamingRequestProcessor processor;
    private ModelRouterProperties.ModelInstance instance;

    @BeforeEach
    void setUp() {
        when(responseTransformer.transformStreamChunk(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));

        processor = new StreamingRequestProcessor(responseTransformer);
        ReflectionTestUtils.setField(processor, "tokenUsageRecorder", tokenUsageRecorder);

        instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId("inst-11");
        instance.setName("gpt-4");
        instance.setBaseUrl("http://downstream.local");
    }

    @Test
    @DisplayName("#1846 Cohere message-end 变换后的 usage 会被记录（而非 0 或估算）")
    void cohereUsageIsExtractedAfterTransform() {
        final List<String> raw = List.of(
                "{\"type\":\"message-start\",\"id\":\"9f52\",\"delta\":{\"message\":{\"role\":\"assistant\",\"content\":[]}}}",
                "{\"type\":\"content-delta\",\"index\":0,\"delta\":{\"message\":{\"content\":{\"text\":\"Hello\"}}}}",
                "{\"type\":\"message-end\",\"delta\":{\"finish_reason\":\"COMPLETE\","
                        + "\"usage\":{\"billed_units\":{\"input_tokens\":4,\"output_tokens\":2}}}}");
        final Function<String, String> cohereTransform = chunk -> {
            if (chunk.contains("message-start")) {
                return "{\"id\":\"chatcmpl-cohere\",\"object\":\"chat.completion.chunk\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}";
            }
            if (chunk.contains("content-delta")) {
                return "{\"id\":\"chatcmpl-cohere\",\"object\":\"chat.completion.chunk\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"},\"finish_reason\":null}]}";
            }
            if (chunk.contains("message-end")) {
                return "{\"id\":\"chatcmpl-cohere\",\"object\":\"chat.completion.chunk\","
                        + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":2,\"total_tokens\":6}}";
            }
            return null;
        };

        final List<ServerSentEvent<String>> events = stream("cohere", "/v1/chat/completions",
                cohereTransform, raw.toArray(String[]::new));

        // #2143：message-end 变换后带 finish_reason，OpenAI /v1 面再补一个 [DONE] 收尾
        assertEquals(4, events.size(), "message-start/content-delta/message-end 三帧 + [DONE]");
        assertEquals("[DONE]", events.get(events.size() - 1).data(), "末帧应为 [DONE]");
        verify(tokenUsageRecorder).recordTokenUsageNoAuth(
                eq("chat"), eq("unknown"), eq("cohere"), eq("gpt-4"), isNull(), isNull(),
                eq(4L), eq(2L), eq(6L), any(), isNull(), eq(true), isNull(), isNull(), isNull(),
                eq(false));
    }

    @Test
    @DisplayName("#1846 无 usage 时变换后的正文参与估算（不再按 0 token 入账）")
    void cohereContentContributesToEstimationWhenUsageAbsent() {
        final List<String> raw = List.of(
                "{\"type\":\"message-start\",\"id\":\"9f52\",\"delta\":{\"message\":{\"role\":\"assistant\",\"content\":[]}}}",
                "{\"type\":\"content-delta\",\"index\":0,\"delta\":{\"message\":{\"content\":{\"text\":\"Hello world\"}}}}");
        final Function<String, String> cohereTransform = chunk -> chunk.contains("content-delta")
                ? "{\"id\":\"chatcmpl-cohere\",\"object\":\"chat.completion.chunk\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello world\"},\"finish_reason\":null}]}"
                : "{\"id\":\"chatcmpl-cohere\",\"object\":\"chat.completion.chunk\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}";

        stream("cohere", "/v1/chat/completions", cohereTransform, raw.toArray(String[]::new));

        verify(tokenUsageRecorder).recordTokenUsageNoAuth(
                eq("chat"), eq("unknown"), eq("cohere"), eq("gpt-4"), isNull(), isNull(),
                eq(0L), gt(0L), gt(0L), any(), isNull(), eq(true), isNull(), isNull(), isNull(),
                eq(true));
    }

    @Test
    @DisplayName("#1844 Cohere stream-error 走失败路径：补协议 error 帧、不补 [DONE]")
    void cohereStreamErrorTerminatesWithErrorFrame() {
        final List<String> raw = List.of(
                "{\"type\":\"message-start\",\"id\":\"9f52\",\"delta\":{\"message\":{\"role\":\"assistant\",\"content\":[]}}}",
                "{\"type\":\"stream-error\",\"message\":\"upstream failed\"}");

        final List<ServerSentEvent<String>> events = new ArrayList<>();
        final ResponseEntity<?> response = streamMono("cohere", "/v1/chat/completions", Function.identity(),
                raw.toArray(String[]::new)).block(Duration.ofSeconds(10));
        assertNotNull(response);
        StepVerifier.create(sseBody(response).doOnNext(events::add))
                .expectNextMatches(e -> e.data() != null && e.data().contains("message-start"))
                .expectNextMatches(e -> e.data() != null && e.data().contains("\"error\""))
                .expectError(UpstreamStreamErrorException.class)
                .verify(Duration.ofSeconds(10));

        assertTrue(events.stream().anyMatch(e -> e.data() != null && e.data().contains("\"error\"")),
                "OpenAI 面必须以 error 帧收尾，实际事件：" + events);
        assertTrue(events.stream().noneMatch(e -> "[DONE]".equals(e.data())),
                "失败流不得补 [DONE]");
    }

    @Test
    @DisplayName("#1844 Anthropic 流内 error 事件走失败路径，不补 message_stop")
    void anthropicErrorEventTerminatesWithoutDone() {
        final List<String> raw = List.of(
                "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                        + "\"role\":\"assistant\",\"content\":[],\"model\":\"claude-3-5-sonnet\","
                        + "\"usage\":{\"input_tokens\":37,\"output_tokens\":0}}}",
                "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}");

        StepVerifier.create(streamMono("claude", "/v1/messages", Function.identity(),
                        raw.toArray(String[]::new))
                        .flatMapMany(response -> {
                            @SuppressWarnings("unchecked")
                            final Flux<ServerSentEvent<String>> body =
                                    (Flux<ServerSentEvent<String>>) response.getBody();
                            return body;
                        }))
                .expectNextMatches(event -> event.data() != null
                        && event.data().contains("\"type\":\"message_start\""))
                .expectError(UpstreamStreamErrorException.class)
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("#1847 Anthropic 原生事件直通：不重包并提取真实 usage")
    void anthropicNativeEventsPassThroughWithRealUsage() {
        final List<String> raw = List.of(
                "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                        + "\"role\":\"assistant\",\"content\":[],\"model\":\"claude-3-5-sonnet\","
                        + "\"usage\":{\"input_tokens\":37,\"output_tokens\":0}}}",
                "{\"type\":\"ping\"}",
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hi\"}}",
                "{\"type\":\"content_block_stop\",\"index\":0}",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                        + "\"usage\":{\"output_tokens\":11}}",
                "{\"type\":\"message_stop\"}");

        final List<ServerSentEvent<String>> events =
                stream("claude", "/v1/messages", Function.identity(), raw.toArray(String[]::new));

        assertEquals(raw.size(), events.size(), "原生事件必须逐条透传，不做 OpenAI 重包");
        for (int i = 0; i < raw.size(); i++) {
            assertEquals(raw.get(i), events.get(i).data(), "第 " + i + " 条事件被改写");
        }
        verify(tokenUsageRecorder).recordTokenUsageNoAuth(
                eq("chat"), eq("unknown"), eq("claude"), eq("gpt-4"), isNull(), isNull(),
                eq(37L), eq(11L), eq(48L), any(), isNull(), eq(true), isNull(), isNull(), isNull(),
                eq(false));
    }

    // ==================== 辅助 ====================

    private List<ServerSentEvent<String>> stream(final String adapterType, final String path,
                                                 final Function<String, String> transformChunkFn,
                                                 final String... chunks) {
        final ResponseEntity<?> response = streamMono(adapterType, path, transformChunkFn, chunks)
                .block(Duration.ofSeconds(10));
        assertNotNull(response, "流式响应不应为空");
        final List<ServerSentEvent<String>> events = new ArrayList<>();
        StepVerifier.create(sseBody(response))
                .recordWith(ArrayList::new)
                .thenConsumeWhile(ignored -> true)
                .consumeRecordedWith(recorded -> recorded.forEach(events::add))
                .verifyComplete();
        return events;
    }

    private Mono<? extends ResponseEntity<?>> streamMono(final String adapterType, final String path,
                                                         final Function<String, String> transformChunkFn,
                                                         final String... chunks) {
        final ServerHttpRequest request = MockServerHttpRequest
                .post(path).build();
        final WebClient client = WebClient.builder()
                .exchangeFunction(ignored -> Mono.just(sseResponse(chunks)))
                .build();
        return processor.processStreamingRequest(
                chatRequest(), "Bearer downstream", client, path,
                instance, ServiceType.chat, adapterType, transformChunkFn, request);
    }

    private ClientResponse sseResponse(final String... chunks) {
        final Flux<DataBuffer> body = Flux.fromArray(chunks)
                .map(payload -> buffer("data: " + payload + SSE_EVENT_TERMINATOR));
        return ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "text/event-stream")
                .body(body)
                .build();
    }

    private DataBuffer buffer(final String text) {
        return new DefaultDataBufferFactory().wrap(text.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private Flux<ServerSentEvent<String>> sseBody(final ResponseEntity<?> response) {
        return (Flux<ServerSentEvent<String>>) response.getBody();
    }

    private ChatDTO.Request chatRequest() {
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "hello", null)),
                true, 256, 0.0, null, null, null, null, null, null, null);
    }
}
