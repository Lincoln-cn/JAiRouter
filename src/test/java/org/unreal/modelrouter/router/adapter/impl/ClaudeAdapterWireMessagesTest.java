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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/**
 * #1843：Anthropic 入站工具会话历史（wire_messages）→ Claude 请求体还原测试.
 *
 * <p>回归点：文本视图 {@code messages()} 只有 role/content/name，assistant 的
 * {@code tool_calls} 与 {@code role:"tool"} 的 {@code tool_call_id} 在翻译成三字段时被丢弃；
 * 之前 ClaudeAdapter 直接遍历文本视图，导致 Claude 上游只看到空文本，多轮工具会话断裂。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Claude 适配器 wire_messages 工具会话还原（#1843）")
class ClaudeAdapterWireMessagesTest {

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

    private ChatDTO.Request requestWithWireMessages(final List<Map<String, Object>> wireMessages) {
        final ChatDTO.Options options = ChatDTO.Options.builder()
                .wireMessages(wireMessages)
                .build();
        return new ChatDTO.Request("claude-3-opus-20240229",
                List.of(new ChatDTO.Message("user", "上海天气怎么样", null)),
                false, 1000, null, null, null, null, null, null, null, options,
                null, null, null);
    }

    @Test
    @DisplayName("assistant.tool_calls → tool_use 块，role=tool → user 的 tool_result 块")
    void wireToolConversationRestoredAsClaudeBlocks() throws Exception {
        final List<Map<String, Object>> wireMessages = List.of(
                Map.of("role", "system", "content", "你是天气助手"),
                Map.of("role", "user", "content", "上海天气怎么样"),
                Map.of("role", "assistant", "content", "",
                        "tool_calls", List.of(Map.of(
                                "id", "call_1",
                                "type", "function",
                                "function", Map.of("name", "get_weather",
                                        "arguments", "{\"city\":\"Shanghai\"}")))),
                Map.of("role", "tool", "tool_call_id", "call_1", "content", "晴 25 度"));

        final JsonNode json = toJsonNode(adapter.transformRequest(
                requestWithWireMessages(wireMessages), "claude"));

        assertThat(json.path("system").asText()).isEqualTo("你是天气助手");
        final JsonNode messages = json.path("messages");
        assertThat(messages.size()).isEqualTo(3);

        assertThat(messages.get(0).path("role").asText()).isEqualTo("user");
        assertThat(messages.get(0).path("content").asText()).isEqualTo("上海天气怎么样");

        final JsonNode assistant = messages.get(1);
        assertThat(assistant.path("role").asText()).isEqualTo("assistant");
        assertThat(assistant.path("content").isArray()).isTrue();
        final JsonNode toolUse = assistant.path("content").get(0);
        assertThat(toolUse.path("type").asText()).isEqualTo("tool_use");
        assertThat(toolUse.path("id").asText()).isEqualTo("call_1");
        assertThat(toolUse.path("name").asText()).isEqualTo("get_weather");
        assertThat(toolUse.path("input").path("city").asText()).isEqualTo("Shanghai");

        final JsonNode toolResultMessage = messages.get(2);
        assertThat(toolResultMessage.path("role").asText()).isEqualTo("user");
        final JsonNode toolResult = toolResultMessage.path("content").get(0);
        assertThat(toolResult.path("type").asText()).isEqualTo("tool_result");
        assertThat(toolResult.path("tool_use_id").asText()).isEqualTo("call_1");
        assertThat(toolResult.path("content").asText()).isEqualTo("晴 25 度");
    }

    @Test
    @DisplayName("相邻的多个 role=tool 合并进同一条 user 消息的多个 tool_result 块")
    void adjacentToolMessagesMergedIntoOneUserMessage() throws Exception {
        final List<Map<String, Object>> wireMessages = List.of(
                Map.of("role", "user", "content", "查两个城市"),
                Map.of("role", "assistant", "content", "",
                        "tool_calls", List.of(
                                Map.of("id", "call_1", "type", "function",
                                        "function", Map.of("name", "get_weather", "arguments", "{\"city\":\"上海\"}")),
                                Map.of("id", "call_2", "type", "function",
                                        "function", Map.of("name", "get_weather", "arguments", "{\"city\":\"北京\"}")))),
                Map.of("role", "tool", "tool_call_id", "call_1", "content", "晴"),
                Map.of("role", "tool", "tool_call_id", "call_2", "content", "雨"));

        final JsonNode json = toJsonNode(adapter.transformRequest(
                requestWithWireMessages(wireMessages), "claude"));

        final JsonNode messages = json.path("messages");
        assertThat(messages.size()).isEqualTo(3);
        assertThat(messages.get(1).path("content").size()).isEqualTo(2);
        final JsonNode mergedUser = messages.get(2);
        assertThat(mergedUser.path("role").asText()).isEqualTo("user");
        assertThat(mergedUser.path("content").size()).isEqualTo(2);
        assertThat(mergedUser.path("content").get(0).path("tool_use_id").asText()).isEqualTo("call_1");
        assertThat(mergedUser.path("content").get(1).path("tool_use_id").asText()).isEqualTo("call_2");
    }

    @Test
    @DisplayName("无 wireMessages 时沿用文本视图（OpenAI 入站路径不变）")
    void fallsBackToTextMessagesWhenWireMessagesAbsent() throws Exception {
        final ChatDTO.Request request = new ChatDTO.Request("claude-3-opus-20240229",
                List.of(new ChatDTO.Message("system", "sys", null),
                        new ChatDTO.Message("user", "hi", null)),
                false, 1000, null, null, null, null, null, null, null, null,
                null, null, null);

        final JsonNode json = toJsonNode(adapter.transformRequest(request, "claude"));

        assertThat(json.path("system").asText()).isEqualTo("sys");
        assertThat(json.path("messages").size()).isEqualTo(1);
        assertThat(json.path("messages").get(0).path("content").asText()).isEqualTo("hi");
    }
}
