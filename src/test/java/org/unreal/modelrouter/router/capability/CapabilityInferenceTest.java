package org.unreal.modelrouter.router.capability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.anthropic.AnthropicMessagesRequest;
import org.unreal.modelrouter.router.anthropic.AnthropicRequestTranslator;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v3.11 A1：请求侧能力推断纯函数单测.
 *
 * <p>推断只读取归一化 {@link ChatDTO.Request} 的 tools 字段：非空即需要
 * {@link Capability#TOOLS}；不读取模型名、自然语言或 tool_choice。</p>
 */
@DisplayName("能力推断器")
class CapabilityInferenceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final List<Map<String, Object>> WEATHER_TOOLS = List.of(
            Map.<String, Object>of("type", "function",
                    "function", Map.<String, Object>of("name", "get_weather")));

    private static ChatDTO.Request requestWithTools(final List<Map<String, Object>> tools) {
        return new ChatDTO.Request("test-model",
                List.of(new ChatDTO.Message("user", "hi", null)),
                false, 128, 0.7, null, null, null, null, null, null, null, null,
                tools, null);
    }

    private static ChatDTO.Request requestWithWireMessages(final List<Map<String, Object>> wireMessages) {
        final ChatDTO.Options options = ChatDTO.Options.builder().wireMessages(wireMessages).build();
        return new ChatDTO.Request("test-model",
                List.of(new ChatDTO.Message("user", "fallback-text", null)),
                false, 128, 0.7, null, null, null, null, null, null, options, null, null, null);
    }

    private static Map<String, Object> imageUrlBlock(final String url) {
        return Map.of("type", "image_url", "image_url", Map.of("url", url));
    }

    private static Map<String, Object> wireMessage(final Object... contentParts) {
        return Map.of("role", "user", "content", List.of(contentParts));
    }

    @Test
    @DisplayName("OpenAI 顶层 tools 非空 → 需要 tools 能力")
    void nonEmptyTopLevelToolsRequiresTools() {
        assertEquals(Set.of(Capability.TOOLS),
                CapabilityInference.infer(ServiceType.chat, requestWithTools(WEATHER_TOOLS)));
    }

    @Test
    @DisplayName("归一化 JSON（OpenAI 面形状）中的 tools 命中推断")
    void openAiShapedJsonHitsInference() throws Exception {
        final String body = """
                {"model":"qwen3:4b","messages":[{"role":"user","content":"上海天气"}],
                 "tools":[{"type":"function","function":{"name":"get_weather",
                   "parameters":{"type":"object"}}}],
                 "tool_choice":"auto"}
                """;
        final ChatDTO.Request request = MAPPER.readValue(body, ChatDTO.Request.class);

        assertEquals(Set.of(Capability.TOOLS), CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("Anthropic 翻译后的 DTO（options.tools）同样命中")
    void anthropicTranslatedToolsHitsInference() throws Exception {
        final String body = """
                {"model":"claude-test","max_tokens":64,
                 "messages":[{"role":"user","content":"上海天气"}],
                 "tools":[{"name":"get_weather","description":"查询天气",
                   "input_schema":{"type":"object","properties":{"city":{"type":"string"}}}}]}
                """;
        final AnthropicMessagesRequest anthropic = MAPPER.readValue(body, AnthropicMessagesRequest.class);
        final ChatDTO.Request chat = new AnthropicRequestTranslator().toChatRequest(anthropic);
        assertTrue(chat.tools() != null && !chat.tools().isEmpty(), "前置条件：翻译器应保留 tools");

        assertEquals(Set.of(Capability.TOOLS), CapabilityInference.infer(ServiceType.chat, chat));
    }

    @Test
    @DisplayName("tools 为空数组 → 不推断")
    void emptyToolsDoesNotRequireTools() {
        final ChatDTO.Request request = requestWithTools(List.of());

        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("只有 tool_choice 而没有 tools → 不推断")
    void toolChoiceAloneDoesNotRequireTools() {
        final ChatDTO.Request request = new ChatDTO.Request("test-model",
                List.of(new ChatDTO.Message("user", "hi", null)),
                false, 128, 0.7, null, null, null, null, null, null, null, null,
                null, "auto");

        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("null 请求 DTO → 空集")
    void nullRequestDtoIsInert() {
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, null));
    }

    @Test
    @DisplayName("非 ChatDTO.Request 的 DTO → 空集")
    void nonChatDtoIsInert() {
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, Map.of("tools", WEATHER_TOOLS)));
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, "tools"));
    }

    @Test
    @DisplayName("非 CHAT 服务类型即使带有 tools → 空集")
    void nonChatServiceTypeIsInert() {
        final ChatDTO.Request request = requestWithTools(WEATHER_TOOLS);

        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.embedding, request));
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.imgGen, request));
    }

    @Test
    @DisplayName("服务类型为 null → 空集")
    void nullServiceTypeIsInert() {
        assertEquals(Set.of(), CapabilityInference.infer(null, requestWithTools(WEATHER_TOOLS)));
    }

    @Test
    @DisplayName("旧 functions 字段不进入归一化 DTO，也不被推断（不支持旧协议透传）")
    void legacyFunctionsAreNotInferred() throws Exception {
        final String body = """
                {"model":"qwen3:4b","messages":[{"role":"user","content":"上海天气"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """;
        final ChatDTO.Request request = MAPPER.readValue(body, ChatDTO.Request.class);

        assertNull(request.tools(), "归一化 DTO 没有 functions 字段，旧协议内容会被忽略");
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("wireMessages 的 content 数组含 image_url 对象块 → 需要 vision")
    void wireImageUrlBlockRequiresVision() {
        final ChatDTO.Request request = requestWithWireMessages(List.of(wireMessage(
                Map.of("type", "text", "text", "看看这张图"),
                imageUrlBlock("https://images.example.test/cat.png"))));

        assertEquals(Set.of(Capability.VISION), CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("wireMessages 仅文本块 / 纯字符串 content → 不推断 vision")
    void wireTextOnlyDoesNotRequireVision() {
        final List<Map<String, Object>> wireMessages = List.of(
                wireMessage(Map.of("type", "text", "text", "image_url 只是普通文本")),
                Map.of("role", "assistant", "content", "image_url"),
                Map.of("role", "user", "content", List.of("image_url", 42)));

        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, requestWithWireMessages(wireMessages)));
    }

    @Test
    @DisplayName("只看对象块的 type，不要求 url 合法（合法性交给入口解析）")
    void wireImageMarkerWithoutUrlStillSignalsVision() {
        final ChatDTO.Request request = requestWithWireMessages(List.of(wireMessage(
                Map.of("type", "image_url", "image_url", Map.of("detail", "high")))));

        assertEquals(Set.of(Capability.VISION), CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("image_url 字符串不是对象块、message 级 type 也不参与推断")
    void nonBlockImageShapesAreInert() {
        final List<Map<String, Object>> shapes = List.of(
                Map.of("role", "user", "content", "image_url"),
                Map.of("role", "user", "type", "image_url", "content", "https://images.example.test/a.png"),
                Map.of("role", "user", "content", List.of("data:image/png;base64,AAAA")));

        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, requestWithWireMessages(shapes)));
    }

    @Test
    @DisplayName("同一条消息里多张图片只推断一次，跨消息图片同样识别")
    void multipleImagesAcrossMessagesStillYieldSingleVisionCapability() {
        final ChatDTO.Request request = requestWithWireMessages(List.of(
                wireMessage(imageUrlBlock("data:image/png;base64,AAAA"), imageUrlBlock("https://images.example.test/b.jpg")),
                wireMessage(Map.of("type", "text", "text", "ok")),
                wireMessage(imageUrlBlock("data:image/webp;base64,BBBB"))));

        assertEquals(Set.of(Capability.VISION), CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("tools 与图片同时存在 → 同时要求 tools 与 vision")
    void toolsAndVisionRequireBothCapabilities() {
        final ChatDTO.Options options = ChatDTO.Options.builder()
                .wireMessages(List.of(wireMessage(imageUrlBlock("https://images.example.test/a.png"))))
                .build();
        final ChatDTO.Request request = new ChatDTO.Request("test-model",
                List.of(new ChatDTO.Message("user", "look", null)),
                false, 128, 0.7, null, null, null, null, null, null, options, null,
                WEATHER_TOOLS, null);

        assertEquals(Set.of(Capability.TOOLS, Capability.VISION),
                CapabilityInference.infer(ServiceType.chat, request));
    }

    @Test
    @DisplayName("options / wireMessages 为 null 或空、或消息为空 → 不推断 vision")
    void nullOrEmptyWireMessagesAreInert() {
        assertEquals(Set.of(Capability.TOOLS), CapabilityInference.infer(ServiceType.chat, requestWithTools(WEATHER_TOOLS)));
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, requestWithWireMessages(List.of())));
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, requestWithWireMessages(null)));
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.chat, requestWithTools(null)));
    }

    @Test
    @DisplayName("非 chat 服务类型即使 wireMessages 带图片也不推断 vision")
    void nonChatServiceTypeIgnoresWireImages() {
        final ChatDTO.Request request = requestWithWireMessages(List.of(wireMessage(
                imageUrlBlock("https://images.example.test/a.png"))));

        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.embedding, request));
        assertEquals(Set.of(), CapabilityInference.infer(ServiceType.imgGen, request));
    }

    @Test
    @DisplayName("返回的能力集合不可修改")
    void returnedCapabilitySetIsImmutable() {
        final Set<Capability> both = CapabilityInference.infer(ServiceType.chat,
                new ChatDTO.Request("test-model",
                        List.of(new ChatDTO.Message("user", "look", null)),
                        false, 128, 0.7, null, null, null, null, null, null,
                        ChatDTO.Options.builder().wireMessages(List.of(wireMessage(
                                imageUrlBlock("https://images.example.test/a.png")))).build(),
                        null, WEATHER_TOOLS, null));

        assertEquals(2, both.size());
        assertThrows(UnsupportedOperationException.class, () -> both.add(Capability.TOOLS));
    }
}
