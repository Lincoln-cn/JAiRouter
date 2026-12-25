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
}
