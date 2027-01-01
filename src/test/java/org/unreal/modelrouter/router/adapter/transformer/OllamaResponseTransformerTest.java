package org.unreal.modelrouter.router.adapter.transformer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.monitor.service.TokenUsageRecorder;
import org.unreal.modelrouter.monitor.service.TokenUsageService;
import org.unreal.modelrouter.router.adapter.processor.StreamingRequestProcessor;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@link OllamaResponseTransformer} 流式转换测试（issue #1351）。
 *
 * <p>缺陷：Ollama {@code /api/chat} 返回 {@code application/x-ndjson}（每行不带 {@code data: }
 * 前缀），旧实现只在 {@code chunk.startsWith("data: ")} 时才转换 ⇒ 原生 NDJSON 行恒被原样透传，
 * 客户端收到 {@code data: {"model":...,"message":{...},"done":false}} 而不是 OpenAI
 * {@code chat.completion.chunk}；且转换分支自己又拼一次 {@code data: } 前缀，外层
 * {@code ServerSentEvent.builder().data(...)} 再加一次 ⇒ {@code data: data: {...}}。</p>
 *
 * <p>本类钉住的新契约：<b>{@code transformStreamChunk} 返回 SSE 的 data 载荷本身，不带
 * {@code data: } 前缀</b>；坏帧绝不回显；同一条流内 {@code id} 稳定。</p>
 *
 * @author JAiRouter Team
 * @since 3.8.7
 */
@DisplayName("OllamaResponseTransformer 流式转换测试 (#1351)")
class OllamaResponseTransformerTest {

    private static final Duration BLOCK_TIMEOUT = Duration.ofSeconds(10);
    /** SSE 事件结束符：空行分隔事件，缺省时相邻块会被合并为同一事件 */
    private static final String SSE_EVENT_TERMINATOR = "\n\n";

    private ObjectMapper objectMapper;
    private OllamaResponseTransformer transformer;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        transformer = new OllamaResponseTransformer(objectMapper);
    }

    /**
     * 解析返回值为 JSON（返回值必须是合法 JSON 才能被 OpenAI SDK 解析）。
     *
     * @param result 转换结果
     * @return 解析后的树
     */
    private JsonNode asJson(final String result) {
        assertNotNull(result, "转换结果不应为 null");
        return objectMapper.readTree(result);
    }

    // ==================== 原生 NDJSON 行 ====================

    @Nested
    @DisplayName("原生 NDJSON 行（Ollama /api/chat 真实形态）")
    class NativeNdjsonLineTests {

        @Test
        @DisplayName("原生行：转成 chat.completion.chunk，且不带 data: 前缀")
        void nativeLine_shouldConvertToOpenAiChunkWithoutDataPrefix() {
            final String line = "{\"model\":\"qwen\",\"message\":{\"role\":\"assistant\",\"content\":\"你好\"},\"done\":false}";

            final String result = assertDoesNotThrow(() -> transformer.transformStreamChunk(line));

            assertFalse(result.startsWith("data: "),
                "返回值是 SSE data 载荷本身，不得自带 data: 前缀（外层会再加一次，issue #1351）");
            final JsonNode json = asJson(result);
            assertEquals("chat.completion.chunk", json.path("object").asText());
            assertEquals("qwen", json.path("model").asText());
            assertEquals("你好", json.path("choices").path(0).path("delta").path("content").asText());
            assertEquals(0, json.path("choices").path(0).path("index").asInt());
            assertTrue(json.path("choices").path(0).path("finish_reason").isNull(),
                "中间帧 finish_reason 必须是 null");
            assertTrue(json.path("created").asLong() > 0, "created 必须是 epoch 秒");
        }

        @Test
        @DisplayName("原生行：role 进 delta，id 形状稳定可解析")
        void nativeLine_shouldCarryRoleAndStableId() {
            final String line = "{\"model\":\"qwen\",\"message\":{\"role\":\"assistant\",\"content\":\"x\"},\"done\":false}";

            final JsonNode json = asJson(transformer.transformStreamChunk(line));

            assertEquals("assistant", json.path("choices").path(0).path("delta").path("role").asText());
            assertTrue(json.path("id").asText().startsWith("chatcmpl-ollama-"),
                "id 形状应稳定可识别，实际: " + json.path("id").asText());
        }

        @Test
        @DisplayName("done 行：finish_reason=stop，content 仍随帧给出")
        void doneLine_shouldSetFinishReasonStop() {
            final String line = "{\"model\":\"qwen\",\"message\":{\"content\":\"\"},\"done\":true}";

            final String result = assertDoesNotThrow(() -> transformer.transformStreamChunk(line));

            assertFalse(result.startsWith("data: "));
            final JsonNode json = asJson(result);
            assertEquals("stop", json.path("choices").path(0).path("finish_reason").asText(),
                "done 帧必须给 finish_reason=stop（或整帧返回 [DONE]，本实现选前者）");
        }

        @Test
        @DisplayName("done 行带正文：content 与 stop 同帧给出（OpenAI 合法形状）")
        void doneLineWithContent_shouldCarryContentAndStop() {
            final String line = "{\"model\":\"qwen\",\"message\":{\"content\":\"尾字\"},\"done\":true}";

            final JsonNode json = asJson(transformer.transformStreamChunk(line));

            assertEquals("尾字", json.path("choices").path(0).path("delta").path("content").asText());
            assertEquals("stop", json.path("choices").path(0).path("finish_reason").asText());
        }
    }

    // ==================== data: 前缀兼容（双前缀回归） ====================

    @Nested
    @DisplayName("data: 前缀输入（OpenAI 兼容代理形态）")
    class DataPrefixTests {

        @Test
        @DisplayName("双前缀回归：剥前缀后转换，返回值不得再以 data: 开头")
        void dataPrefixedInput_shouldNotEmitDataPrefix() {
            final String chunk = "data: {\"model\":\"qwen\",\"message\":{\"content\":\"x\"},\"done\":false}";

            final String result = assertDoesNotThrow(() -> transformer.transformStreamChunk(chunk));

            assertFalse(result.startsWith("data: "),
                "剥掉 data: 前缀后不得再拼回去：外层 ServerSentEvent 会再加一次（issue #1351）");
            assertFalse(result.contains("data: data:"), "客户端不得见到双前缀");
            final JsonNode json = asJson(result);
            assertEquals("x", json.path("choices").path(0).path("delta").path("content").asText());
        }

        @Test
        @DisplayName("data: [DONE] 与裸 [DONE]：都透传 [DONE]")
        void doneMarkers_shouldPassThrough() {
            assertEquals("[DONE]", transformer.transformStreamChunk("data: [DONE]"));
            assertEquals("[DONE]", transformer.transformStreamChunk("[DONE]"));
        }

        @Test
        @DisplayName("choices 形状（OpenAI 兼容代理）：choices 原样保留，只补标准外层字段")
        void choicesShapedInput_shouldKeepChoices() {
            final String chunk = "data: {\"model\":\"llama2\",\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}";

            final String result = transformer.transformStreamChunk(chunk);

            assertFalse(result.startsWith("data: "), "同样不得回带 data: 前缀");
            final JsonNode json = asJson(result);
            assertEquals("chat.completion.chunk", json.path("object").asText());
            assertEquals("Hello", json.path("choices").path(0).path("delta").path("content").asText());
        }
    }

    // ==================== 空 / 坏帧 ====================

    @Nested
    @DisplayName("空与坏帧（不得回显原始坏串）")
    class BadFrameTests {

        @Test
        @DisplayName("空/空白：原样返回（外层丢弃或包装），不抛异常")
        void blankChunk_shouldReturnAsIs() {
            assertEquals("", assertDoesNotThrow(() -> transformer.transformStreamChunk("")));
            assertEquals("   ", assertDoesNotThrow(() -> transformer.transformStreamChunk("   ")));
            assertNull(assertDoesNotThrow(() -> transformer.transformStreamChunk(null)),
                "null 原样返回，外层按丢弃处理");
        }

        @Test
        @DisplayName("畸形输入：不抛异常，且绝不回显原始坏串")
        void malformedChunk_shouldNotEchoRaw() {
            final String bad = "not json";

            final String result = assertDoesNotThrow(() -> transformer.transformStreamChunk(bad));

            assertFalse(result == null || result.contains("not json"),
                "坏帧不得回显给客户端（会变成 OpenAI SDK 解析失败的废帧）: " + result);
        }
    }

    // ==================== id 稳定性 ====================

    @Nested
    @DisplayName("id 稳定性（同一条流可聚合）")
    class StableIdTests {

        @Test
        @DisplayName("同 model 的多帧 id 必须一致（逐帧 new 时间戳会让客户端无法聚合）")
        void id_shouldBeStableAcrossFrames() {
            final String first = transformer.transformStreamChunk(
                "{\"model\":\"qwen\",\"message\":{\"content\":\"a\"},\"done\":false}");
            final String second = transformer.transformStreamChunk(
                "{\"model\":\"qwen\",\"message\":{\"content\":\"b\"},\"done\":true}");

            assertEquals(asJson(first).path("id").asText(), asJson(second).path("id").asText(),
                "同一条流内 id 必须稳定（issue #1351）");
        }
    }

    // ==================== tool_calls ====================

    @Nested
    @DisplayName("tool_calls 映射")
    class ToolCallTests {

        @Test
        @DisplayName("message.tool_calls 映射为 OpenAI delta.tool_calls（arguments 序列化为字符串）")
        void toolCalls_shouldMapToOpenAiShape() {
            final String line = "{\"model\":\"qwen\",\"message\":{\"content\":\"\",\"tool_calls\":"
                + "[{\"function\":{\"name\":\"get_weather\",\"arguments\":{\"city\":\"SH\"}}}]},\"done\":false}";

            final JsonNode json = asJson(transformer.transformStreamChunk(line));

            final JsonNode toolCall = json.path("choices").path(0).path("delta").path("tool_calls").path(0);
            assertEquals("function", toolCall.path("type").asText());
            assertEquals(0, toolCall.path("index").asInt());
            assertEquals("get_weather", toolCall.path("function").path("name").asText());
            final String args = toolCall.path("function").path("arguments").asText();
            assertTrue(args.contains("city"), "arguments 应是 JSON 字符串: " + args);
        }
    }

    // ==================== SSE 单前缀（ServerSentEvent 包装断言） ====================

    @Nested
    @DisplayName("外层 ServerSentEvent 包装后仍只有一个 data: 前缀")
    class ServerSentEventWrapTests {

        @Test
        @DisplayName("ServerSentEvent.data() 就是转换结果本身，不得带 data: 前缀")
        void wrappedEvent_shouldNotDoublePrefix() {
            final String chunk = "{\"model\":\"qwen\",\"message\":{\"content\":\"x\"},\"done\":false}";
            final String transformed = transformer.transformStreamChunk(chunk);

            final ServerSentEvent<String> event = ServerSentEvent.<String>builder().data(transformed).build();

            assertEquals(transformed, event.data(), "包装不得改写载荷");
            assertFalse(event.data().startsWith("data: "),
                "wire 上由编码器补 data: 前缀，载荷自带前缀即成 data: data: （issue #1351）");
        }
    }

    // ==================== 端到端：StreamingRequestProcessor 真实链路 ====================

    @Nested
    @DisplayName("StreamingRequestProcessor 端到端：最终 SSE 事件只有一个 data: 前缀")
    class StreamingEndToEndTests {

        @Test
        @DisplayName("Ollama NDJSON 上游 → SSE 流内每帧都是标准 chunk，且无双前缀")
        void ollamaNdjsonUpstream_shouldEmitSinglePrefixedSseFrames() {
            // ResponseTransformer 是 OllamaResponseTransformer 的外层桥接类型（见 BaseAdapter:602-603），
            // 这里只作占位；真实转换走 transformChunkFn（下方 transformer::transformStreamChunk）
            final StreamingRequestProcessor processor =
                new StreamingRequestProcessor(mock(ResponseTransformer.class));
            final TokenUsageService tokenUsageService = mock(TokenUsageService.class);
            ReflectionTestUtils.setField(processor, "tokenUsageRecorder",
                new TokenUsageRecorder(tokenUsageService));

            // 真实 Ollama /api/chat 形态：application/x-ndjson，每行一个 JSON 对象，不带 data: 前缀
            final WebClient client = clientOf(ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "application/x-ndjson")
                .body(Flux.just(
                    buffer("{\"model\":\"qwen\",\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"},\"done\":false}"
                        + SSE_EVENT_TERMINATOR),
                    buffer("{\"model\":\"qwen\",\"message\":{\"content\":\"!\"},\"done\":false}"
                        + SSE_EVENT_TERMINATOR),
                    buffer("{\"model\":\"qwen\",\"message\":{\"content\":\"\"},\"done\":true}"
                        + SSE_EVENT_TERMINATOR)))
                .build());

            final ResponseEntity<?> response = processor.processStreamingRequest(
                chatRequest(), "Bearer downstream", client, "/api/chat",
                instance(), ServiceType.chat, "ollama", transformer::transformStreamChunk,
                mutableAttributeRequest()).block(BLOCK_TIMEOUT);

            assertNotNull(response);
            final List<ServerSentEvent<String>> events = sseBody(response).collectList().block(BLOCK_TIMEOUT);
            assertNotNull(events);
            assertFalse(events.isEmpty(), "应有流出的 SSE 事件");

            final List<String> payloads = new ArrayList<>();
            for (ServerSentEvent<String> event : events) {
                final String data = event.data();
                assertNotNull(data, "SSE data 不得为 null");
                assertFalse(data.startsWith("data: "),
                    "SSE data 载荷自带 data: 前缀 ⇒ 客户端见到 data: data: （issue #1351）: " + data);
                assertFalse(data.contains("data: data:"), "客户端不得见到双前缀: " + data);
                payloads.add(data);
            }

            final boolean anyStandardChunk = payloads.stream()
                .anyMatch(data -> data.contains("\"chat.completion.chunk\""));
            assertTrue(anyStandardChunk, "至少一帧应是标准 chat.completion.chunk，实际: " + payloads);
            final boolean anyStop = payloads.stream()
                .anyMatch(data -> data.contains("\"finish_reason\":\"stop\""));
            assertTrue(anyStop, "done 帧应给出 finish_reason=stop，实际: " + payloads);
        }

        // ==================== 端到端辅助 ====================

        private WebClient clientOf(final ClientResponse response) {
            return WebClient.builder().exchangeFunction(ignored -> Mono.just(response)).build();
        }

        private DataBuffer buffer(final String text) {
            return new DefaultDataBufferFactory().wrap(text.getBytes(StandardCharsets.UTF_8));
        }

        @SuppressWarnings("unchecked")
        private Flux<ServerSentEvent<String>> sseBody(final ResponseEntity<?> response) {
            return (Flux<ServerSentEvent<String>>) response.getBody();
        }

        private ServerHttpRequest mutableAttributeRequest() {
            return MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/chat/completions").build()).getRequest();
        }

        private ChatDTO.Request chatRequest() {
            return new ChatDTO.Request("qwen",
                List.of(new ChatDTO.Message("user", "hello", null)),
                true, 256, 0.0, null, null, null, null, null, null, null);
        }

        private ModelRouterProperties.ModelInstance instance() {
            final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
            instance.setInstanceId("inst-ollama");
            instance.setName("qwen");
            instance.setBaseUrl("http://downstream.local");
            return instance;
        }
    }

    // ==================== 非流式原生 chat 响应（issue #2141） ====================

    @Nested
    @DisplayName("非流式原生 /api/chat 响应（issue #2141）")
    class NativeChatResponseTests {

        @Test
        @DisplayName("原生 message 形状：转换为 chat.completion，带 choices 与 usage")
        void nativeMessageResponse_shouldConvertToOpenAiCompletion() {
            final String body = "{\"model\":\"qwen\",\"created_at\":\"2026-01-02T03:04:05.000Z\","
                + "\"message\":{\"role\":\"assistant\",\"content\":\"你好\"},\"done\":true,"
                + "\"done_reason\":\"stop\",\"prompt_eval_count\":16,\"eval_count\":8}";

            final JsonNode json = asJson(transformer.transformResponseJson(objectMapper.readTree(body)));

            assertEquals("chat.completion", json.path("object").asText());
            assertEquals("qwen", json.path("model").asText());
            assertTrue(json.path("id").asText().startsWith("chatcmpl-ollama-"),
                "id 形状应与流式一致，实际: " + json.path("id").asText());
            assertEquals(1767323045L, json.path("created").asLong(), "created 应解析 created_at 为 epoch 秒");
            assertEquals("assistant", json.path("choices").path(0).path("message").path("role").asText());
            assertEquals("你好", json.path("choices").path(0).path("message").path("content").asText());
            assertEquals("stop", json.path("choices").path(0).path("finish_reason").asText());
            assertEquals(16, json.path("usage").path("prompt_tokens").asInt());
            assertEquals(8, json.path("usage").path("completion_tokens").asInt());
            assertEquals(24, json.path("usage").path("total_tokens").asInt());
        }

        @Test
        @DisplayName("done_reason=length：finish_reason 映射为 length")
        void doneReasonLength_shouldMapToLength() {
            final String body = "{\"model\":\"qwen\",\"message\":{\"role\":\"assistant\",\"content\":\"x\"},"
                + "\"done\":true,\"done_reason\":\"length\"}";

            final JsonNode json = asJson(transformer.transformResponseJson(objectMapper.readTree(body)));

            assertEquals("length", json.path("choices").path(0).path("finish_reason").asText());
        }

        @Test
        @DisplayName("原生 tool_calls：arguments 转为 JSON 字符串并带 type/index")
        void nativeToolCalls_shouldMapToOpenAiShape() {
            final String body = "{\"model\":\"qwen\",\"message\":{\"role\":\"assistant\",\"content\":\"\","
                + "\"tool_calls\":[{\"function\":{\"name\":\"get_weather\",\"arguments\":{\"city\":\"SH\"}}}]},"
                + "\"done\":true,\"done_reason\":\"stop\"}";

            final JsonNode json = asJson(transformer.transformResponseJson(objectMapper.readTree(body)));

            final JsonNode toolCall = json.path("choices").path(0).path("message").path("tool_calls").path(0);
            assertEquals("function", toolCall.path("type").asText());
            assertEquals(0, toolCall.path("index").asInt());
            assertEquals("get_weather", toolCall.path("function").path("name").asText());
            assertTrue(toolCall.path("function").path("arguments").asText().contains("city"),
                "arguments 应是 JSON 字符串");
        }

        @Test
        @DisplayName("计数缺失：usage 仍给出完整三字段且为 0")
        void missingCounts_shouldProvideZeroUsage() {
            final String body = "{\"model\":\"qwen\",\"message\":{\"role\":\"assistant\",\"content\":\"x\"},"
                + "\"done\":true,\"done_reason\":\"stop\"}";

            final JsonNode json = asJson(transformer.transformResponseJson(objectMapper.readTree(body)));

            assertEquals(0, json.path("usage").path("prompt_tokens").asInt());
            assertEquals(0, json.path("usage").path("completion_tokens").asInt());
            assertEquals(0, json.path("usage").path("total_tokens").asInt());
        }
    }
}
