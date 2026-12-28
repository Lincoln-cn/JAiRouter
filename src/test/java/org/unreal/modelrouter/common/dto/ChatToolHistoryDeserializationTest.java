package org.unreal.modelrouter.common.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.JacksonConfig;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformerImpl;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("OpenAI 兼容入口工具调用历史解析")
class ChatToolHistoryDeserializationTest {

    private static final ObjectMapper MAPPER = new JacksonConfig().objectMapper();
    private static final OpenAiRequestTransformer TRANSFORMER = new OpenAiRequestTransformerImpl(MAPPER);

    private static JsonNode transform(final ChatDTO.Request request) {
        return (JsonNode) TRANSFORMER.transformChatRequest(request, model -> model);
    }

    @Test
    @DisplayName("TOOL-HIST-001: 纯文本多轮工具历史保留 assistant.tool_calls 与 role=tool 的 tool_call_id")
    void textToolHistorySurvivesDeserializationAndOutboundTransform() {
        final String json = """
                {
                  "model": "gpt-4o",
                  "messages": [
                    {"role": "system", "content": "be concise"},
                    {"role": "user", "content": "上海天气？"},
                    {"role": "assistant", "content": null, "tool_calls": [
                      {"id": "call_1", "type": "function",
                       "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"Shanghai\\"}"}}
                    ]},
                    {"role": "tool", "tool_call_id": "call_1", "content": "晴 25 度"}
                  ]
                }
                """;

        final ChatDTO.Request request = MAPPER.readValue(json, ChatDTO.Request.class);

        assertThat(request.messages()).hasSize(4);
        assertThat(request.messages().get(2).content()).isNull();
        assertThat(request.wireMessages()).isNotNull().hasSize(4);
        assertThat(request.wireMessages().get(2))
                .containsEntry("role", "assistant")
                .containsKey("tool_calls")
                .doesNotContainKey("content");
        final List<Map<String, Object>> toolCalls =
                (List<Map<String, Object>>) request.wireMessages().get(2).get("tool_calls");
        final Map<String, Object> function = (Map<String, Object>) toolCalls.get(0).get("function");
        assertThat(toolCalls.get(0)).containsEntry("id", "call_1").containsEntry("type", "function");
        assertThat(function).containsEntry("name", "get_weather")
                .containsEntry("arguments", "{\"city\":\"Shanghai\"}");
        assertThat(request.wireMessages().get(3))
                .containsEntry("role", "tool")
                .containsEntry("tool_call_id", "call_1")
                .containsEntry("content", "晴 25 度");

        final JsonNode messages = transform(request).path("messages");
        assertThat(messages).hasSize(4);
        assertThat(messages.get(2).path("tool_calls").get(0).path("id").asText()).isEqualTo("call_1");
        assertThat(messages.get(2).path("tool_calls").get(0).path("function").path("name").asText())
                .isEqualTo("get_weather");
        assertThat(messages.get(2).path("tool_calls").get(0).path("function").path("arguments").asText())
                .isEqualTo("{\"city\":\"Shanghai\"}");
        assertThat(messages.get(3).path("tool_call_id").asText()).isEqualTo("call_1");
        assertThat(messages.get(3).path("content").asText()).isEqualTo("晴 25 度");
    }

    @Test
    @DisplayName("TOOL-HIST-002: 含图多轮工具历史同时保留规范化图片块与工具调用元数据")
    void visionToolHistoryPreservesImagePartsAndToolMetadata() {
        final String json = """
                {
                  "model": "vision-model",
                  "messages": [
                    {"role": "user", "content": [
                      {"type": "text", "text": "看图后查上海天气"},
                      {"type": "image_url", "image_url": {
                        "url": "https://img.example.test/a.png?token=SECRET", "detail": "high"}}
                    ]},
                    {"role": "assistant", "content": null, "tool_calls": [
                      {"id": "call_9", "type": "function",
                       "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"Shanghai\\"}"}}
                    ]},
                    {"role": "tool", "tool_call_id": "call_9", "content": "晴 25 度"}
                  ]
                }
                """;

        final ChatDTO.Request request = MAPPER.readValue(json, ChatDTO.Request.class);

        assertThat(request.wireMessages()).isNotNull().hasSize(3);
        final List<Map<String, Object>> contentParts =
                (List<Map<String, Object>>) request.wireMessages().get(0).get("content");
        assertThat(contentParts).hasSize(2);
        assertThat(contentParts.get(0)).containsEntry("type", "text")
                .containsEntry("text", "看图后查上海天气");
        assertThat(contentParts.get(1)).containsEntry("type", "image_url");
        final Map<String, Object> imageUrl = (Map<String, Object>) contentParts.get(1).get("image_url");
        assertThat(imageUrl).containsEntry("url", "https://img.example.test/a.png?token=SECRET")
                .containsEntry("detail", "high");
        assertThat(request.wireMessages().get(1)).containsKey("tool_calls");
        assertThat(request.wireMessages().get(2)).containsEntry("tool_call_id", "call_9");

        final JsonNode messages = transform(request).path("messages");
        assertThat(messages.get(0).path("content").get(1).path("image_url").path("url").asText())
                .isEqualTo("https://img.example.test/a.png?token=SECRET");
        assertThat(messages.get(1).path("tool_calls").get(0).path("id").asText()).isEqualTo("call_9");
        assertThat(messages.get(2).path("tool_call_id").asText()).isEqualTo("call_9");
    }
}
