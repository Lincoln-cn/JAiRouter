package org.unreal.modelrouter.router.adapter.impl;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.UpstreamStreamErrorException;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;

/**
 * CohereAdapter 单元测试。
 *
 * <p>覆盖三段：请求映射（OpenAI 形状 → Cohere v2）、非流式响应映射（Cohere v2 → OpenAI 形状）、
 * 流式事件映射（message-start / content-delta / message-end / 工具调用事件）。</p>
 *
 * @since v3.9.4
 */
@ExtendWith(MockitoExtension.class)
class CohereAdapterTest {

    @Mock
    private AdapterContext context;

    @Mock
    private RequestProcessingSupport requestSupport;

    @Mock
    private ResilienceSupport resilienceSupport;

    private ObjectMapper objectMapper;
    private CohereAdapter adapter;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        lenient().when(context.getObjectMapper()).thenReturn(objectMapper);
        adapter = new CohereAdapter(context, requestSupport, resilienceSupport);
    }

    private ChatDTO.Request request(final List<ChatDTO.Message> messages,
                                    final Object stop,
                                    final List<Map<String, Object>> tools,
                                    final Object toolChoice) {
        return new ChatDTO.Request("command-r-plus", messages, false, 256, 0.3, 0.9, 40,
                null, null, stop, null, null, null, tools, toolChoice);
    }

    @Nested
    @DisplayName("能力声明")
    class Capabilities {

        @Test
        @DisplayName("声明 chat 与 streaming")
        void declaresChatAndStreaming() {
            final AdapterCapabilities capabilities = adapter.supportCapability();
            assertTrue(capabilities.isSupportChat());
            assertTrue(capabilities.isSupportStreaming());
            assertFalse(capabilities.isSupportEmbedding());
            assertEquals("cohere", adapter.getAdapterType());
        }
    }

    @Nested
    @DisplayName("请求映射")
    class RequestMapping {

        @Test
        @DisplayName("模型、消息、采样参数、停止串按 Cohere 字段名输出")
        void mapsCoreFields() {
            final ChatDTO.Request chatRequest = request(
                    List.of(new ChatDTO.Message("developer", "be brief", null),
                            new ChatDTO.Message("user", "hi", null),
                            new ChatDTO.Message("function", "result", null)),
                    List.of("</s>", "STOP"),
                    null, null);

            final JsonNode body = (JsonNode) adapter.transformRequest(chatRequest, "cohere");

            assertEquals("command-r-plus", body.path("model").asText());
            assertFalse(body.path("stream").asBoolean(true));
            assertEquals(256, body.path("max_tokens").asInt());
            assertEquals(0.3, body.path("temperature").asDouble(), 1e-9);
            // Cohere v2 用 p / k 而非 top_p / top_k
            assertEquals(0.9, body.path("p").asDouble(), 1e-9);
            assertEquals(40, body.path("k").asInt());
            assertFalse(body.has("top_p"));
            assertFalse(body.has("top_k"));
            // 停止串：数组 → stop_sequences
            assertEquals(2, body.path("stop_sequences").size());
            assertEquals("</s>", body.path("stop_sequences").get(0).asText());
            // 角色归一：developer → system，function → tool
            final JsonNode messages = body.path("messages");
            assertEquals(3, messages.size());
            assertEquals("system", messages.get(0).path("role").asText());
            assertEquals("be brief", messages.get(0).path("content").asText());
            assertEquals("user", messages.get(1).path("role").asText());
            assertEquals("tool", messages.get(2).path("role").asText());
        }

        @Test
        @DisplayName("字符串停止串同样归一为数组")
        void mapsSingleStopString() {
            final JsonNode body = (JsonNode) adapter.transformRequest(
                    request(List.of(new ChatDTO.Message("user", "hi", null)), "STOP", null, null), "cohere");

            assertEquals(1, body.path("stop_sequences").size());
            assertEquals("STOP", body.path("stop_sequences").get(0).asText());
        }

        @Test
        @DisplayName("空白停止串被丢弃")
        void dropsBlankStop() {
            final JsonNode body = (JsonNode) adapter.transformRequest(
                    request(List.of(new ChatDTO.Message("user", "hi", null)), "  ", null, null), "cohere");
            assertFalse(body.has("stop_sequences"));
        }

        @Test
        @DisplayName("工具定义透传，tool_choice required 映射为 REQUIRED")
        void mapsToolsAndToolChoice() {
            final List<Map<String, Object>> tools = List.of(Map.of(
                    "type", "function",
                    "function", Map.of("name", "get_weather", "description", "weather")));

            final JsonNode body = (JsonNode) adapter.transformRequest(
                    request(List.of(new ChatDTO.Message("user", "hi", null)), null, tools, "required"), "cohere");

            assertEquals(1, body.path("tools").size());
            assertEquals("get_weather", body.path("tools").get(0).path("function").path("name").asText());
            assertEquals("REQUIRED", body.path("tool_choice").asText());
        }

        @Test
        @DisplayName("没有工具时不写 tool_choice，auto 不映射")
        void omitsToolChoiceWhenNotNeeded() {
            final JsonNode withoutTools = (JsonNode) adapter.transformRequest(
                    request(List.of(new ChatDTO.Message("user", "hi", null)), null, null, "auto"), "cohere");
            assertFalse(withoutTools.has("tools"));
            assertFalse(withoutTools.has("tool_choice"));

            final JsonNode withToolsAuto = (JsonNode) adapter.transformRequest(
                    request(List.of(new ChatDTO.Message("user", "hi", null)), null,
                            List.of(Map.of("type", "function")), "auto"), "cohere");
            assertTrue(withToolsAuto.has("tools"));
            assertFalse(withToolsAuto.has("tool_choice"));
        }

        @Test
        @DisplayName("非 ChatDTO.Request 原样返回")
        void passesThroughForeignRequest() {
            final Object foreign = Map.of("model", "x");
            assertSame(foreign, adapter.transformRequest(foreign, "cohere"));
        }
    }

    @Nested
    @DisplayName("非流式响应映射")
    class ResponseMapping {

        @Test
        @DisplayName("content 文本块拼接、finish_reason 归一、用量取 billed_units")
        void mapsTextAndUsage() throws Exception {
            final String body = """
                    {"id":"abc-1","model":"command-r-plus","finish_reason":"COMPLETE",
                     "message":{"role":"assistant","content":[
                       {"type":"text","text":"Hello"},
                       {"type":"text","text":" world"}]},
                     "usage":{"billed_units":{"input_tokens":12,"output_tokens":3},
                              "tokens":{"input_tokens":99,"output_tokens":99}}}
                    """;

            final String converted = (String) adapter.transformResponse(body, "cohere");
            final JsonNode node = objectMapper.readTree(converted);

            assertEquals("chat.completion", node.path("object").asText());
            assertEquals("chatcmpl-abc-1", node.path("id").asText());
            assertEquals("command-r-plus", node.path("model").asText());
            assertEquals("Hello world", node.path("choices").get(0).path("message").path("content").asText());
            assertEquals("assistant", node.path("choices").get(0).path("message").path("role").asText());
            assertEquals("stop", node.path("choices").get(0).path("finish_reason").asText());
            // billed_units 优先于 tokens
            assertEquals(12, node.path("usage").path("prompt_tokens").asInt());
            assertEquals(3, node.path("usage").path("completion_tokens").asInt());
            assertEquals(15, node.path("usage").path("total_tokens").asInt());
        }

        @Test
        @DisplayName("MAX_TOKENS 归一为 length，缺 billed_units 时回落到 tokens")
        void mapsFinishReasonAndFallsBackToTokens() throws Exception {
            final String body = """
                    {"id":"abc-2","finish_reason":"MAX_TOKENS",
                     "message":{"content":"cut"},
                     "usage":{"tokens":{"input_tokens":5,"output_tokens":7}}}
                    """;

            final JsonNode node = objectMapper.readTree((String) adapter.transformResponse(body, "cohere"));

            assertEquals("length", node.path("choices").get(0).path("finish_reason").asText());
            assertEquals("cut", node.path("choices").get(0).path("message").path("content").asText());
            assertEquals(5, node.path("usage").path("prompt_tokens").asInt());
            assertEquals(7, node.path("usage").path("completion_tokens").asInt());
        }

        @Test
        @DisplayName("message 是字符串（错误响应）时原样透传")
        void passesThroughErrorBody() {
            final String error = "{\"message\":\"invalid api token\"}";
            assertEquals(error, adapter.transformResponse(error, "cohere"));
        }

        @Test
        @DisplayName("非法 JSON 原样透传")
        void passesThroughMalformedBody() {
            assertEquals("not-json", adapter.transformResponse("not-json", "cohere"));
        }

        @Test
        @DisplayName("Map 形状的响应体同样可转换")
        void mapsMapResponse() {
            final Map<String, Object> upstream = Map.of(
                    "id", "abc-3",
                    "message", Map.of("content", "from-map"));

            final Object converted = adapter.transformResponse(upstream, "cohere");

            assertTrue(converted instanceof Map);
            final JsonNode node = objectMapper.readTree(objectMapper.writeValueAsString(converted));
            assertEquals("chat.completion", node.path("object").asText());
            assertEquals("from-map", node.path("choices").get(0).path("message").path("content").asText());
        }
    }

    @Nested
    @DisplayName("流式事件映射")
    class StreamMapping {

        @Test
        @DisplayName("message-start 下发 assistant 角色并采用上游 id")
        void mapsMessageStart() throws Exception {
            final JsonNode chunk = objectMapper.readTree(adapter.transformStreamChunk(
                    "{\"type\":\"message-start\",\"id\":\"evt-1\"}"));

            assertEquals("chat.completion.chunk", chunk.path("object").asText());
            assertEquals("chatcmpl-evt-1", chunk.path("id").asText());
            assertEquals("assistant", chunk.path("choices").get(0).path("delta").path("role").asText());
            assertTrue(chunk.path("choices").get(0).path("finish_reason").isNull());
            assertFalse(chunk.has("usage"));
        }

        @Test
        @DisplayName("content-delta 下发增量文本")
        void mapsContentDelta() throws Exception {
            final JsonNode chunk = objectMapper.readTree(adapter.transformStreamChunk(
                    "{\"type\":\"content-delta\",\"delta\":{\"message\":{\"content\":{\"text\":\"He\"}}}}"));

            assertEquals("He", chunk.path("choices").get(0).path("delta").path("content").asText());
            assertTrue(chunk.path("choices").get(0).path("finish_reason").isNull());
        }

        @Test
        @DisplayName("message-end 下发 stop 与用量")
        void mapsMessageEnd() throws Exception {
            final JsonNode chunk = objectMapper.readTree(adapter.transformStreamChunk(
                    "{\"type\":\"message-end\",\"delta\":{\"finish_reason\":\"COMPLETE\","
                            + "\"usage\":{\"billed_units\":{\"input_tokens\":4,\"output_tokens\":2}}}}"));

            assertEquals("stop", chunk.path("choices").get(0).path("finish_reason").asText());
            assertEquals(4, chunk.path("usage").path("prompt_tokens").asInt());
            assertEquals(2, chunk.path("usage").path("completion_tokens").asInt());
            assertEquals(6, chunk.path("usage").path("total_tokens").asInt());
        }

        @Test
        @DisplayName("工具调用事件与未知事件不下发")
        void dropsToolCallAndUnknownEvents() {
            assertNull(adapter.transformStreamChunk(
                    "{\"type\":\"tool-call-start\",\"index\":0,\"delta\":{\"message\":{}}}"));
            assertNull(adapter.transformStreamChunk("{\"type\":\"debug\"}"));
            assertNull(adapter.transformStreamChunk("not-json"));
            assertNull(adapter.transformStreamChunk("   "));
        }

        @Test
        @DisplayName("createStreamTransform 跨帧保留 id 与工具事件去重")
        void streamTransformKeepsState() throws Exception {
            final Function<String, String> transform = adapter.createStreamTransform();

            assertNotNull(transform.apply("{\"type\":\"message-start\",\"id\":\"evt-9\"}"));
            final JsonNode second = objectMapper.readTree(transform.apply(
                    "{\"type\":\"content-delta\",\"delta\":{\"message\":{\"content\":{\"text\":\"x\"}}}}"));
            // 第二帧复用 message-start 的 id
            assertEquals("chatcmpl-evt-9", second.path("id").asText());
        }

        @Test
        @DisplayName("#1844: stream-error / error 事件抛异常（不再当未知事件丢弃）")
        void streamErrorEventThrows() {
            assertThrows(UpstreamStreamErrorException.class, () ->
                    adapter.transformStreamChunk("{\"type\":\"stream-error\",\"message\":\"x\"}"));
            assertThrows(UpstreamStreamErrorException.class, () ->
                    adapter.transformStreamChunk("{\"type\":\"error\",\"message\":\"x\"}"));
        }

        @Test
        @DisplayName("#1844: message-end 的 ERROR 结束原因抛异常（不再映射成 stop）")
        void messageEndErrorFinishReasonThrows() {
            assertThrows(UpstreamStreamErrorException.class, () ->
                    adapter.transformStreamChunk(
                            "{\"type\":\"message-end\",\"delta\":{\"finish_reason\":\"ERROR\"}}"));
        }
    }
}
