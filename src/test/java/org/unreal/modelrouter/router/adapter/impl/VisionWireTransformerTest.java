package org.unreal.modelrouter.router.adapter.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.transformer.LocalAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.XinferenceRequestTransformer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v3.12 V3：四条原有的文本扁平化出口必须先使用 wireMessages 结构。
 */
@DisplayName("v3.12 V3 出口转换保留 wireMessages 图文结构")
class VisionWireTransformerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ChatDTO.Request request(final List<Map<String, Object>> wireMessages) {
        final ChatDTO.Options options = wireMessages == null ? null : ChatDTO.Options.builder()
                .wireMessages(wireMessages)
                .build();
        return new ChatDTO.Request("model-under-test",
                List.of(new ChatDTO.Message("user", "plain-fallback", null)),
                false, 100, null, null, null, null, null, null, null, options,
                null, null, null);
    }

    private static List<Map<String, Object>> mixedWireMessages() {
        final Map<String, Object> image = Map.of(
                "type", "image_url",
                "image_url", Map.of("url", "https://example.com/cat.png", "detail", "high"));
        final Map<String, Object> text = Map.of("type", "text", "text", "describe this image");
        return List.of(Map.of("role", "user", "content", List.of(text, image)));
    }

    private JsonNode asJson(final Object result) {
        return objectMapper.valueToTree(result);
    }

    private void assertWireMessagesPreserved(final Object result) {
        final JsonNode messages = asJson(result).get("messages");
        assertThat(messages).isNotNull();
        assertThat(messages.get(0).get("content").isArray()).isTrue();
        assertThat(messages.get(0).get("content").get(0).get("text").asText()).isEqualTo("describe this image");
        assertThat(messages.get(0).get("content").get(1).get("type").asText()).isEqualTo("image_url");
        assertThat(messages.get(0).get("content").get(1).get("image_url").get("url").asText())
                .isEqualTo("https://example.com/cat.png");
        assertThat(asJson(result).toString()).doesNotContain("plain-fallback");
    }

    @Test
    @DisplayName("vLLM transformer 使用 wireMessages 图文内容")
    void vllmUsesWireMessages() {
        assertWireMessagesPreserved(new VllmRequestTransformer(objectMapper)
                .transformChatRequest(request(mixedWireMessages()), "vllm-model"));
    }

    @Test
    @DisplayName("GPUStack transformer 使用 wireMessages 图文内容")
    void gpuStackUsesWireMessages() {
        assertWireMessagesPreserved(new GpuStackRequestTransformer(objectMapper)
                .transformChatRequest(request(mixedWireMessages()), "gpu-model"));
    }

    @Test
    @DisplayName("Xinference transformer 使用 wireMessages 图文内容")
    void xinferenceUsesWireMessages() {
        assertWireMessagesPreserved(new XinferenceRequestTransformer(objectMapper)
                .transform(request(mixedWireMessages())));
    }

    @Test
    @DisplayName("LocalAI transformer 使用 wireMessages 图文内容")
    void localAiUsesWireMessages() {
        assertWireMessagesPreserved(new LocalAiRequestTransformer(objectMapper)
                .transform(request(mixedWireMessages())));
    }

    @Test
    @DisplayName("vLLM 无 wireMessages 时仍转换原文本 messages")
    void vllmFallsBackToTextMessages() {
        final JsonNode messages = asJson(new VllmRequestTransformer(objectMapper)
                .transformChatRequest(request(null), "vllm-model")).get("messages");

        assertThat(messages.isArray()).isTrue();
        assertThat(messages.get(0).get("content").asText()).isEqualTo("plain-fallback");
    }

    @Test
    @DisplayName("GPUStack 无 wireMessages 时仍转换原文本 messages")
    void gpuStackFallsBackToTextMessages() {
        final JsonNode messages = asJson(new GpuStackRequestTransformer(objectMapper)
                .transformChatRequest(request(null), "gpu-model")).get("messages");

        assertThat(messages.get(0).get("content").asText()).isEqualTo("plain-fallback");
    }

    @Test
    @DisplayName("Xinference 无 wireMessages 时仍转换原文本 messages")
    void xinferenceFallsBackToTextMessages() {
        final JsonNode messages = asJson(new XinferenceRequestTransformer(objectMapper)
                .transform(request(null))).get("messages");

        assertThat(messages.get(0).get("content").asText()).isEqualTo("plain-fallback");
    }

    @Test
    @DisplayName("LocalAI 无 wireMessages 时仍转换原文本 messages")
    void localAiFallsBackToTextMessages() {
        final JsonNode messages = asJson(new LocalAiRequestTransformer(objectMapper)
                .transform(request(null))).get("messages");

        assertThat(messages.get(0).get("content").asText()).isEqualTo("plain-fallback");
    }

    @Test
    @DisplayName("空的 wireMessages 也是显式 wire 输入，不回退到扁平文本")
    void emptyWireMessagesStillPreferWireView() {
        final JsonNode messages = asJson(new VllmRequestTransformer(objectMapper)
                .transformChatRequest(request(List.of()), "vllm-model")).get("messages");

        assertThat(messages.isArray()).isTrue();
        assertThat(messages.isEmpty()).isTrue();
    }

    private static List<Map<String, Object>> toolCallWireMessages() {
        final Map<String, Object> assistant = Map.of(
                "role", "assistant",
                "content", "",
                "tool_calls", List.of(Map.of(
                        "id", "call_1",
                        "type", "function",
                        "function", Map.of("name", "get_weather", "arguments", "{\"city\":\"Shanghai\"}"))));
        return List.of(
                Map.of("role", "user", "content", "weather?"),
                assistant,
                Map.of("role", "tool", "tool_call_id", "call_1", "content", "sunny"));
    }

    private void assertToolCallsPreserved(final Object result) {
        final JsonNode json = asJson(result);
        final JsonNode messages = json.get("messages");
        assertThat(messages.size()).isEqualTo(3);
        assertThat(messages.get(1).get("tool_calls").get(0).get("id").asText()).isEqualTo("call_1");
        assertThat(messages.get(1).get("tool_calls").get(0).get("type").asText()).isEqualTo("function");
        assertThat(messages.get(1).get("tool_calls").get(0).get("function").get("name").asText())
                .isEqualTo("get_weather");
        assertThat(messages.get(2).get("role").asText()).isEqualTo("tool");
        assertThat(messages.get(2).get("tool_call_id").asText()).isEqualTo("call_1");
        assertThat(json.toString()).doesNotContain("plain-fallback");
    }

    @Test
    @DisplayName("vLLM transformer 保留 wire 中的工具调用会话")
    void vllmPreservesToolCallConversation() {
        assertToolCallsPreserved(new VllmRequestTransformer(objectMapper)
                .transformChatRequest(request(toolCallWireMessages()), "vllm-model"));
    }

    @Test
    @DisplayName("GPUStack transformer 保留 wire 中的工具调用会话")
    void gpuStackPreservesToolCallConversation() {
        assertToolCallsPreserved(new GpuStackRequestTransformer(objectMapper)
                .transformChatRequest(request(toolCallWireMessages()), "gpu-model"));
    }

    @Test
    @DisplayName("Xinference transformer 保留 wire 中的工具调用会话")
    void xinferencePreservesToolCallConversation() {
        assertToolCallsPreserved(new XinferenceRequestTransformer(objectMapper)
                .transform(request(toolCallWireMessages())));
    }

    @Test
    @DisplayName("LocalAI transformer 保留 wire 中的工具调用会话")
    void localAiPreservesToolCallConversation() {
        assertToolCallsPreserved(new LocalAiRequestTransformer(objectMapper)
                .transform(request(toolCallWireMessages())));
    }
}
