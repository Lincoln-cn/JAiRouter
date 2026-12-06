package org.unreal.modelrouter.router.adapter.impl;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.tracing.AdapterTracingManager;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformerImpl;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformerImpl;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;

import java.util.List;
import java.util.function.Function;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/**
 * ClaudeAdapter 工具调用（#1447）单元测试.
 *
 * <p>覆盖 OpenAI → Claude 方向的工具定义映射、Claude tool_use 响应 → OpenAI tool_calls 转换，
 * 以及流式 content_block_start / input_json_delta / message_delta(stop_reason=tool_use) 三段。</p>
 *
 * @since 3.9.4
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Claude 适配器工具调用（#1447）")
class ClaudeAdapterToolCallTest {

    @Mock
    private AdapterContext context;

    @Mock
    private RequestProcessingSupport requestSupport;

    @Mock
    private ResilienceSupport resilienceSupport;

    @Mock
    private ResponseTransformer responseTransformer;

    @Mock
    private AdapterTracingManager tracingManager;

    private ObjectMapper objectMapper;
    private ClaudeAdapter adapter;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        final OpenAiRequestTransformerImpl requestTransformer = new OpenAiRequestTransformerImpl(objectMapper);
        final OpenAiResponseTransformerImpl responseTransformerImpl = new OpenAiResponseTransformerImpl(objectMapper);

        lenient().when(context.getObjectMapper()).thenReturn(objectMapper);
        lenient().when(requestSupport.getResponseTransformer()).thenReturn(responseTransformer);
        lenient().when(resilienceSupport.getTracingManager()).thenReturn(tracingManager);
        lenient().when(responseTransformer.adaptModelName(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));

        adapter = new ClaudeAdapter(context, requestSupport, resilienceSupport,
                requestTransformer, responseTransformerImpl);
    }

    private JsonNode toJsonNode(final Object result) throws Exception {
        if (result instanceof JsonNode node) {
            return node;
        }
        if (result instanceof String text) {
            return objectMapper.readTree(text);
        }
        return objectMapper.readTree(objectMapper.writeValueAsString(result));
    }

    private static List<Map<String, Object>> weatherTools() {
        return List.of(Map.of(
                "type", "function",
                "function", Map.of(
                        "name", "get_weather",
                        "description", "查询城市天气",
                        "parameters", Map.of("type", "object",
                                "properties", Map.of("city", Map.of("type", "string"))))));
    }

    private ChatDTO.Request requestWithTools(final Object toolChoice) {
        return new ChatDTO.Request("claude-3-opus-20240229",
                List.of(new ChatDTO.Message("user", "上海天气怎么样", null)),
                false, 1000, 0.7, null, null, null, null, null, null, null, null,
                weatherTools(), toolChoice);
    }

    @Test
    @DisplayName("请求体顶层的 tools / tool_choice 不会被静默丢弃")
    void topLevelToolsSurviveDeserialization() throws Exception {
        final String body = """
                {"model":"qwen3:4b","messages":[{"role":"user","content":"上海天气怎么样"}],
                 "tools":[{"type":"function","function":{"name":"get_weather",
                   "parameters":{"type":"object","properties":{"city":{"type":"string"}}}}}],
                 "tool_choice":"auto"}
                """;

        final ChatDTO.Request request = objectMapper.readValue(body, ChatDTO.Request.class);

        assertThat(request.tools()).hasSize(1);
        assertThat(request.tools().get(0).get("type")).isEqualTo("function");
        assertThat(request.toolChoice()).isEqualTo("auto");
    }

    @Test
    @DisplayName("请求侧 tools 转为 Claude 的 name / input_schema 形状")
    void requestToolsMappedToClaudeShape() throws Exception {
        final JsonNode json = toJsonNode(adapter.transformRequest(requestWithTools("auto"), "claude"));

        assertThat(json.path("tools").size()).isEqualTo(1);
        assertThat(json.path("tools").get(0).path("name").asText()).isEqualTo("get_weather");
        assertThat(json.path("tools").get(0).path("description").asText()).isEqualTo("查询城市天气");
        assertThat(json.path("tools").get(0).path("input_schema").path("type").asText()).isEqualTo("object");
        assertThat(json.path("tool_choice").path("type").asText()).isEqualTo("auto");
    }

    @Test
    @DisplayName("tool_choice=required 转为 Claude 的 any，指定函数转为 tool")
    void toolChoiceVariantsMapped() throws Exception {
        final JsonNode required = toJsonNode(adapter.transformRequest(requestWithTools("required"), "claude"));
        assertThat(required.path("tool_choice").path("type").asText()).isEqualTo("any");

        final JsonNode named = toJsonNode(adapter.transformRequest(
                requestWithTools(Map.of("type", "function", "function", Map.of("name", "get_weather"))),
                "claude"));
        assertThat(named.path("tool_choice").path("type").asText()).isEqualTo("tool");
        assertThat(named.path("tool_choice").path("name").asText()).isEqualTo("get_weather");
    }

    @Test
    @DisplayName("非流式 tool_use 块转为 tool_calls，stop_reason 转为 tool_calls")
    void nonStreamingToolUseBecomesToolCalls() throws Exception {
        final String claudeResponse = """
                {"id":"msg_1","type":"message","role":"assistant","model":"claude-3-opus-20240229",
                 "content":[{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{"city":"Shanghai"}}],
                 "stop_reason":"tool_use","usage":{"input_tokens":12,"output_tokens":8}}
                """;

        final JsonNode json = toJsonNode(adapter.transformResponse(claudeResponse, "claude"));
        final JsonNode choice = json.path("choices").get(0);

        assertThat(choice.path("finish_reason").asText()).isEqualTo("tool_calls");
        final JsonNode toolCall = choice.path("message").path("tool_calls").get(0);
        assertThat(toolCall.path("id").asText()).isEqualTo("toolu_1");
        assertThat(toolCall.path("type").asText()).isEqualTo("function");
        assertThat(toolCall.path("function").path("name").asText()).isEqualTo("get_weather");
        assertThat(toolCall.path("function").path("arguments").asText()).contains("Shanghai");
    }

    @Test
    @DisplayName("流式 content_block_start(tool_use) 下发 tool_calls 首帧")
    void streamToolUseStartFrameCarriesNameAndId() throws Exception {
        final String event = """
                {"type":"content_block_start","index":0,
                 "content_block":{"type":"tool_use","id":"toolu_1","name":"get_weather"}}
                """;

        final JsonNode chunk = toJsonNode(adapter.transformStreamChunk(event));
        final JsonNode toolCall = chunk.path("choices").get(0).path("delta").path("tool_calls").get(0);

        assertThat(toolCall.path("id").asText()).isEqualTo("toolu_1");
        assertThat(toolCall.path("type").asText()).isEqualTo("function");
        assertThat(toolCall.path("function").path("name").asText()).isEqualTo("get_weather");
        assertThat(toolCall.path("function").path("arguments").asText()).isEmpty();
    }

    @Test
    @DisplayName("流式 input_json_delta 追加到 function.arguments")
    void streamInputJsonDeltaAppendsArguments() throws Exception {
        final String event = """
                {"type":"content_block_delta","index":0,
                 "delta":{"type":"input_json_delta","partial_json":"{\\"city\\":\\"Shang"}}
                """;

        final JsonNode chunk = toJsonNode(adapter.transformStreamChunk(event));
        final JsonNode toolCall = chunk.path("choices").get(0).path("delta").path("tool_calls").get(0);

        assertThat(toolCall.path("function").path("arguments").asText()).isEqualTo("{\"city\":\"Shang");
    }

    @Test
    @DisplayName("流式 message_delta(stop_reason=tool_use) 映射为 finish_reason=tool_calls")
    void streamMessageDeltaMapsToolUseStopReason() throws Exception {
        final String event = """
                {"type":"message_delta","index":0,"delta":{"stop_reason":"tool_use"}}
                """;

        final JsonNode chunk = toJsonNode(adapter.transformStreamChunk(event));

        assertThat(chunk.path("choices").get(0).path("finish_reason").asText()).isEqualTo("tool_calls");
    }

    @Test
    @DisplayName("非工具内容的 content_block_start 仍不下发帧")
    void streamTextBlockStartStaysSilent() {
        final String event = """
                {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
                """;

        assertThat(adapter.transformStreamChunk(event)).isNull();
    }
    @Test
    @DisplayName("流式：无参数增量的工具块在 stop 时补合法的空对象（#1568）")
    void streamToolBlockWithoutArgumentDeltaGetsEmptyObject() {
        final Function<String, String> transform = adapter.createStreamTransform();
        final String start = "{\"type\":\"content_block_start\",\"index\":1,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\","
                + "\"name\":\"get_time\",\"input\":{}}}";
        final String stop = "{\"type\":\"content_block_stop\",\"index\":1}";

        assertThat(transform.apply(start)).contains("\"arguments\":\"\"");
        assertThat(transform.apply(stop)).isNotNull().contains("\"arguments\":\"{}\"");
    }

    @Test
    @DisplayName("流式：有参数增量的工具块不在 stop 时补空对象（#1568）")
    void streamToolBlockWithArgumentDeltaDoesNotEmitEmptyObject() {
        final Function<String, String> transform = adapter.createStreamTransform();
        transform.apply("{\"type\":\"content_block_start\",\"index\":1,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\","
                + "\"name\":\"add\",\"input\":{}}}");

        final String delta = transform.apply("{\"type\":\"content_block_delta\",\"index\":1,"
                + "\"delta\":{\"type\":\"input_json_delta\","
                + "\"partial_json\":\"{\\\"a\\\":\"}}");
        assertThat(delta).contains("\"arguments\":\"{\\\"a\\\":\"");

        assertThat(transform.apply("{\"type\":\"content_block_stop\",\"index\":1}")).isNull();
    }

    // ------------------------------------------------------------------
    // #1579：tool_choice=none 时不得下发 tools，否则上游仍可发起工具调用
    // ------------------------------------------------------------------

    @Test
    @DisplayName("tool_choice=none 时请求体不带 tools 与 tool_choice")
    void toolChoiceNoneOmitsToolsCompletely() throws Exception {
        final JsonNode json = toJsonNode(adapter.transformRequest(requestWithTools("none"), "claude"));

        assertThat(json.has("tools")).isFalse();
        assertThat(json.has("tool_choice")).isFalse();
    }

    // ------------------------------------------------------------------
    // #1580：tool_calls[].index 是调用序号，不是 Anthropic 的块索引
    // ------------------------------------------------------------------

    @Test
    @DisplayName("文本块占 index 0 时，首个工具调用的 index 仍为 0")
    void toolCallIndexIsOrdinalNotBlockIndex() throws Exception {
        final Function<String, String> transform = adapter.createStreamTransform();
        final String textStart = "{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}";
        final String toolStart = "{\"type\":\"content_block_start\",\"index\":1,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\","
                + "\"name\":\"get_weather\",\"input\":{}}}";

        assertThat(transform.apply(textStart)).isNull();
        final String start = transform.apply(toolStart);
        final JsonNode toolCall = toJsonNode(start).path("choices").get(0)
                .path("delta").path("tool_calls").get(0);

        assertThat(toolCall.path("index").asInt(-1))
                .isEqualTo(0);
    }
}
