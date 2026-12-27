package org.unreal.modelrouter.router.adapter.transformer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 流式分块的前缀识别（#1451）.
 *
 * <p>网关内部由 Spring 的 {@code ServerSentEvent} 序列化，产出的是
 * {@code data:{...}}（无尾随空格）；上游手写的 SSE 可能是 {@code data: {...}}。
 * 两者都必须被识别为 data 帧，否则原始块会被原样返回、再被外层包一层前缀，
 * 客户端拿到 {@code data: data:{...}} 解析不到 {@code choices}。</p>
 */
@DisplayName("OpenAI 流式分块前缀识别（#1451）")
class OpenAiResponseTransformerStreamChunkTest {

    private final OpenAiResponseTransformerImpl transformer =
            new OpenAiResponseTransformerImpl(new ObjectMapper());

    @Test
    @DisplayName("data: 带空格时按标准 chunk 转换")
    void transformsChunkWithSpacePrefix() {
        final String output = transformer.transformStreamChunk(
                "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}],\"model\":\"qwen3:4b\"}");

        assertThat(output).contains("\"object\":\"chat.completion.chunk\"");
        assertThat(output).contains("\"content\":\"hi\"");
        assertThat(output).doesNotStartWith("data:");
    }

    @Test
    @DisplayName("#1451 data: 无尾随空格（Spring 序列化形状）也必须被识别")
    void transformsChunkWithoutSpacePrefix() {
        final String output = transformer.transformStreamChunk(
                "data:{\"choices\":[{\"delta\":{\"content\":\"hi\"}}],\"model\":\"qwen3:4b\"}");

        assertThat(output).contains("\"object\":\"chat.completion.chunk\"");
        assertThat(output).contains("\"content\":\"hi\"");
        assertThat(output).doesNotStartWith("data:");
    }

    @Test
    @DisplayName("终止标记在两种前缀下都原样返回")
    void donePassesThroughInBothForms() {
        assertThat(transformer.transformStreamChunk("data: [DONE]")).isEqualTo("[DONE]");
        assertThat(transformer.transformStreamChunk("data:[DONE]")).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("非 data 帧（事件行、注释行）保持原样")
    void nonDataLinesAreNotTouched() {
        assertThat(transformer.transformStreamChunk("event: message")).isEqualTo("event: message");
        assertThat(transformer.transformStreamChunk(": keep-alive")).isEqualTo(": keep-alive");
    }

    @Test
    @DisplayName("#2109 已解析 Map 响应转换为合法 JSON 对象，不写入 Map.toString() 文本")
    void transformsParsedMapResponseAsJson() throws Exception {
        final Map<String, Object> response = Map.of(
                "id", "chatcmpl-map-2109",
                "model", "gpt-4",
                "choices", List.of(Map.of(
                        "index", 0,
                        "message", Map.of("role", "assistant", "content", "from-cache"),
                        "finish_reason", "stop")));

        final String output = transformer.transformResponse(response);
        final JsonNode json = new ObjectMapper().readTree(output);

        assertThat(json.isObject()).isTrue();
        assertThat(json.get("object").asText()).isEqualTo("chat.completion");
        assertThat(json.get("id").asText()).isEqualTo("chatcmpl-map-2109");
        assertThat(json.get("choices").get(0).get("message").get("content").asText())
                .isEqualTo("from-cache");
        assertThat(output).doesNotContain("={");
    }
}
