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
import org.unreal.modelrouter.common.dto.EmbeddingDTO;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.tracing.AdapterTracingManager;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformerImpl;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformerImpl;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * GeminiAdapter 单元测试
 * 验证 Gemini API 适配器的请求/响应转换逻辑
 *
 * @since v2.8.3
 */
@ExtendWith(MockitoExtension.class)
class GeminiAdapterTest {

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
    private TestGeminiAdapter adapter;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();

        OpenAiRequestTransformerImpl requestTransformer = new OpenAiRequestTransformerImpl(objectMapper);
        OpenAiResponseTransformerImpl responseTransformerImpl = new OpenAiResponseTransformerImpl(objectMapper);

        lenient().when(context.getObjectMapper()).thenReturn(objectMapper);
        lenient().when(requestSupport.getResponseTransformer()).thenReturn(responseTransformer);
        lenient().when(resilienceSupport.getTracingManager()).thenReturn(tracingManager);
        lenient().when(responseTransformer.adaptModelName(anyString())).thenAnswer(invocation -> invocation.getArgument(0));

        adapter = new TestGeminiAdapter(context, requestSupport, resilienceSupport,
                requestTransformer, responseTransformerImpl);
    }

    private JsonNode toJsonNode(Object result) throws Exception {
        if (result instanceof JsonNode) {
            return (JsonNode) result;
        }
        if (result instanceof String text) {
            return objectMapper.readTree(text);
        }
        // #1444: 适配器对已解析响应返回 Map，Map.toString() 不是 JSON
        return objectMapper.readTree(objectMapper.writeValueAsString(result));
    }

    /**
     * 测试用的 GeminiAdapter 子类，暴露 protected 方法
     */
    private static class TestGeminiAdapter extends GeminiAdapter {
        public TestGeminiAdapter(AdapterContext context,
                                 RequestProcessingSupport requestSupport,
                                 ResilienceSupport resilienceSupport,
                                 org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer openAiRequestTransformer,
                                 org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer openAiResponseTransformer) {
            super(context, requestSupport, resilienceSupport, openAiRequestTransformer, openAiResponseTransformer);
        }

        public String getAdapterTypePublic() { return getAdapterType(); }
        public Object transformRequestPublic(Object request, String adapterType) { return transformRequest(request, adapterType); }
        public Object transformResponsePublic(Object response, String adapterType) { return transformResponse(response, adapterType); }
        public String getAuthorizationHeaderPublic(String authorization, String adapterType) {
            return getAuthorizationHeader(authorization, adapterType);
        }
        public Map<String, String> getAdditionalHeadersPublic() { return getAdditionalHeaders(); }
        public String transformStreamChunkPublic(String chunk) { return transformStreamChunk(chunk); }
        public String adaptStreamingPathPublic(String path) { return adaptStreamingPath(path); }
    }

    // ========== 基本能力测试 ==========

    @Nested
    @DisplayName("supportCapability 测试")
    class SupportCapabilityTests {
        @Test
        @DisplayName("应支持 chat 和 streaming")
        void shouldSupportChatAndStreaming() {
            AdapterCapabilities capabilities = adapter.supportCapability();
            assertNotNull(capabilities);
            assertTrue(capabilities.isSupportChat());
            assertTrue(capabilities.isSupportStreaming());
        }

        @Test
        @DisplayName("应支持 embedding")
        void shouldSupportEmbedding() {
            AdapterCapabilities capabilities = adapter.supportCapability();
            assertTrue(capabilities.isSupportEmbedding());
        }
    }

    @Nested
    @DisplayName("getAdapterType 测试")
    class GetAdapterTypeTests {
        @Test
        @DisplayName("应返回 gemini 类型")
        void shouldReturnGeminiType() {
            assertEquals("gemini", adapter.getAdapterTypePublic());
        }
    }

    // ========== 认证头测试 ==========

    @Nested
    @DisplayName("认证头测试")
    class AuthenticationTests {
        @Test
        @DisplayName("getAuthorizationHeader 应返回 null（阻止 Bearer 头）")
        void shouldReturnNullForAuthorization() {
            String result = adapter.getAuthorizationHeaderPublic("Bearer test-key", "chat");
            assertNull(result);
        }

        @Test
        @DisplayName("getAdditionalHeaders 应返回空 Map")
        void shouldReturnEmptyAdditionalHeaders() {
            Map<String, String> headers = adapter.getAdditionalHeadersPublic();
            assertNotNull(headers);
            assertTrue(headers.isEmpty());
        }
    }

    // ========== 请求转换测试 ==========

    @Nested
    @DisplayName("Chat 请求转换测试")
    class TransformChatRequestTests {
        @Test
        @DisplayName("应正确转换基本 Chat 请求")
        void shouldTransformBasicChatRequest() throws Exception {
            List<ChatDTO.Message> messages = Collections.singletonList(
                    new ChatDTO.Message("user", "Hello", null));
            ChatDTO.Request request = new ChatDTO.Request(
                    "gemini-pro", messages, false, null, null, null, null, null, null, null, null, null);

            Object result = adapter.transformRequestPublic(request, "chat");
            JsonNode geminiRequest = toJsonNode(result);

            assertTrue(geminiRequest.has("contents"));
            assertEquals(1, geminiRequest.get("contents").size());
            assertEquals("user", geminiRequest.get("contents").get(0).get("role").asText());
            assertEquals("Hello", geminiRequest.get("contents").get(0).get("parts").get(0).get("text").asText());
        }

        @Test
        @DisplayName("应提取 system 消息到 systemInstruction 字段")
        void shouldExtractSystemMessage() throws Exception {
            List<ChatDTO.Message> messages = Arrays.asList(
                    new ChatDTO.Message("system", "You are helpful", null),
                    new ChatDTO.Message("user", "Hello", null));
            ChatDTO.Request request = new ChatDTO.Request(
                    "gemini-pro", messages, false, null, null, null, null, null, null, null, null, null);

            Object result = adapter.transformRequestPublic(request, "chat");
            JsonNode geminiRequest = toJsonNode(result);

            assertTrue(geminiRequest.has("systemInstruction"));
            assertEquals("You are helpful", geminiRequest.get("systemInstruction").get("parts").get(0).get("text").asText());
            assertEquals(1, geminiRequest.get("contents").size());
            assertEquals("user", geminiRequest.get("contents").get(0).get("role").asText());
        }

        @Test
        @DisplayName("应将 assistant 角色转换为 model 角色")
        void shouldConvertAssistantToModelRole() throws Exception {
            List<ChatDTO.Message> messages = Arrays.asList(
                    new ChatDTO.Message("user", "Hello", null),
                    new ChatDTO.Message("assistant", "Hi there", null));
            ChatDTO.Request request = new ChatDTO.Request(
                    "gemini-pro", messages, false, null, null, null, null, null, null, null, null, null);

            Object result = adapter.transformRequestPublic(request, "chat");
            JsonNode geminiRequest = toJsonNode(result);

            assertEquals(2, geminiRequest.get("contents").size());
            assertEquals("user", geminiRequest.get("contents").get(0).get("role").asText());
            assertEquals("model", geminiRequest.get("contents").get(1).get("role").asText());
        }

        @Test
        @DisplayName("应设置 generationConfig 参数")
        void shouldSetGenerationConfig() throws Exception {
            List<ChatDTO.Message> messages = Collections.singletonList(
                    new ChatDTO.Message("user", "Hello", null));
            ChatDTO.Request request = new ChatDTO.Request(
                    "gemini-pro", messages, false, 100, 0.7, null, null, null, null, null, null, null);

            Object result = adapter.transformRequestPublic(request, "chat");
            JsonNode geminiRequest = toJsonNode(result);

            assertTrue(geminiRequest.has("generationConfig"));
            JsonNode config = geminiRequest.get("generationConfig");
            assertEquals(0.7, config.get("temperature").asDouble(), 0.01);
            assertEquals(100, config.get("maxOutputTokens").asInt());
        }

        @Test
        @DisplayName("应转换 stop 参数为 stopSequences 数组")
        void shouldConvertStopToStopSequences() throws Exception {
            List<ChatDTO.Message> messages = Collections.singletonList(
                    new ChatDTO.Message("user", "Hello", null));
            ChatDTO.Request request = new ChatDTO.Request(
                    "gemini-pro", messages, false, null, null, null, null, null, null, "STOP", null, null);

            Object result = adapter.transformRequestPublic(request, "chat");
            JsonNode geminiRequest = toJsonNode(result);

            assertTrue(geminiRequest.get("generationConfig").has("stopSequences"));
            JsonNode stopSequences = geminiRequest.get("generationConfig").get("stopSequences");
            assertTrue(stopSequences.isArray());
            assertEquals(1, stopSequences.size());
            assertEquals("STOP", stopSequences.get(0).asText());
        }

        @Test
        @DisplayName("应支持 topK 参数")
        void shouldSupportTopK() throws Exception {
            List<ChatDTO.Message> messages = Collections.singletonList(
                    new ChatDTO.Message("user", "Hello", null));
            ChatDTO.Request request = new ChatDTO.Request(
                    "gemini-pro", messages, false, null, null, null, 40, null, null, null, null, null);

            Object result = adapter.transformRequestPublic(request, "chat");
            JsonNode geminiRequest = toJsonNode(result);

            assertEquals(40, geminiRequest.get("generationConfig").get("topK").asInt());
        }
    }

    // ========== 响应转换测试 ==========

    @Nested
    @DisplayName("响应转换测试")
    class TransformResponseTests {
        @Test
        @DisplayName("响应里的 modelVersion 映射为 OpenAI 的 model（#1597）")
        void mapsModelVersionToModelField() throws Exception {
            String geminiResponse = """
                    {
                      "candidates": [{"content": {"parts": [{"text": "hi"}], "role": "model"}, "finishReason": "STOP"}],
                      "usageMetadata": {"promptTokenCount": 1, "candidatesTokenCount": 1, "totalTokenCount": 2},
                      "modelVersion": "gemini-1.5-pro-001"
                    }
                    """;

            Object result = adapter.transformResponsePublic(geminiResponse, "chat");

            assertEquals("gemini-1.5-pro-001", toJsonNode(result).path("model").asText());
        }

        @Test
        @DisplayName("应正确转换 Gemini 响应为 OpenAI 格式")
        void shouldTransformGeminiResponseToOpenAi() throws Exception {
            String geminiResponse = """
                    {
                      "candidates": [
                        {
                          "content": {
                            "parts": [{"text": "Hello! How can I help you?"}],
                            "role": "model"
                          },
                          "finishReason": "STOP"
                        }
                      ],
                      "usageMetadata": {
                        "promptTokenCount": 10,
                        "candidatesTokenCount": 15,
                        "totalTokenCount": 25
                      }
                    }
                    """;

            Object result = adapter.transformResponsePublic(geminiResponse, "chat");
            JsonNode openAiResponse = toJsonNode(result);

            assertTrue(openAiResponse.has("id"));
            assertTrue(openAiResponse.get("id").asText().startsWith("chatcmpl-"));
            assertEquals("chat.completion", openAiResponse.get("object").asText());
            assertTrue(openAiResponse.has("created"));
            assertEquals("gemini", openAiResponse.get("model").asText());

            // 验证 choices
            assertTrue(openAiResponse.has("choices"));
            assertEquals(1, openAiResponse.get("choices").size());
            JsonNode choice = openAiResponse.get("choices").get(0);
            assertEquals("assistant", choice.get("message").get("role").asText());
            assertEquals("Hello! How can I help you?", choice.get("message").get("content").asText());
            assertEquals("stop", choice.get("finish_reason").asText());

            // 验证 usage
            assertTrue(openAiResponse.has("usage"));
            assertEquals(10, openAiResponse.get("usage").get("prompt_tokens").asInt());
            assertEquals(15, openAiResponse.get("usage").get("completion_tokens").asInt());
            assertEquals(25, openAiResponse.get("usage").get("total_tokens").asInt());
        }

        @Test
        @DisplayName("#1444: 已解析为 Map 的 Gemini 响应同样转换为 OpenAI 格式")
        void shouldTransformParsedGeminiResponseMap() throws Exception {
            Map<String, Object> parsed = new LinkedHashMap<>();
            parsed.put("candidates", List.of(Map.of(
                    "content", Map.of("parts", List.of(Map.of("text", "Hello!")), "role", "model"),
                    "finishReason", "STOP")));
            parsed.put("usageMetadata", Map.of(
                    "promptTokenCount", 10, "candidatesTokenCount", 15, "totalTokenCount", 25));

            Object result = adapter.transformResponsePublic(parsed, "chat");

            JsonNode openAiResponse = toJsonNode(result);
            assertEquals("chat.completion", openAiResponse.get("object").asText());
            assertEquals("Hello!", openAiResponse.get("choices").get(0).get("message").get("content").asText());
            assertEquals("stop", openAiResponse.get("choices").get(0).get("finish_reason").asText());
            assertEquals(25, openAiResponse.get("usage").get("total_tokens").asInt());
        }

        @Test
        @DisplayName("#1444: 非 Gemini 形状的 Map 原样返回")
        void shouldKeepNonGeminiMapUnchanged() throws Exception {
            Map<String, Object> openAiShape = Map.of("id", "chatcmpl-x", "object", "chat.completion");

            Object result = adapter.transformResponsePublic(openAiShape, "chat");

            JsonNode json = toJsonNode(result);
            assertEquals("chatcmpl-x", json.get("id").asText());
            assertFalse(json.has("candidates"));
        }

        @Test
        @DisplayName("应正确映射 MAX_TOKENS 为 length")
        void shouldMapMaxTokensToLength() throws Exception {
            String geminiResponse = """
                    {
                      "candidates": [
                        {
                          "content": {"parts": [{"text": "Truncated"}], "role": "model"},
                          "finishReason": "MAX_TOKENS"
                        }
                      ]
                    }
                    """;

            Object result = adapter.transformResponsePublic(geminiResponse, "chat");
            JsonNode openAiResponse = toJsonNode(result);

            assertEquals("length", openAiResponse.get("choices").get(0).get("finish_reason").asText());
        }

        @Test
        @DisplayName("应正确映射 SAFETY 为 content_filter")
        void shouldMapSafetyToContentFilter() throws Exception {
            String geminiResponse = """
                    {
                      "candidates": [
                        {
                          "content": {"parts": [{"text": ""}], "role": "model"},
                          "finishReason": "SAFETY"
                        }
                      ]
                    }
                    """;

            Object result = adapter.transformResponsePublic(geminiResponse, "chat");
            JsonNode openAiResponse = toJsonNode(result);

            assertEquals("content_filter", openAiResponse.get("choices").get(0).get("finish_reason").asText());
        }

        @Test
        @DisplayName("非 Gemini 格式响应应原样返回")
        void shouldReturnNonGeminiResponseAsIs() throws Exception {
            String nonGeminiResponse = "{\"some\": \"other format\"}";

            Object result = adapter.transformResponsePublic(nonGeminiResponse, "chat");
            assertEquals(nonGeminiResponse, result);
        }

        @Test
        @DisplayName("非字符串响应应原样返回")
        void shouldReturnNonStringResponseAsIs() {
            Object nonStringResponse = Map.of("some", "object");

            Object result = adapter.transformResponsePublic(nonStringResponse, "chat");
            assertEquals(nonStringResponse, result);
        }

        @Test
        @DisplayName("应处理多个 content parts 合并")
        void shouldMergeMultipleContentParts() throws Exception {
            String geminiResponse = """
                    {
                      "candidates": [
                        {
                          "content": {
                            "parts": [
                              {"text": "Hello "},
                              {"text": "World"}
                            ],
                            "role": "model"
                          },
                          "finishReason": "STOP"
                        }
                      ]
                    }
                    """;

            Object result = adapter.transformResponsePublic(geminiResponse, "chat");
            JsonNode openAiResponse = toJsonNode(result);

            assertEquals("Hello World", openAiResponse.get("choices").get(0).get("message").get("content").asText());
        }
    }

    // ========== Embedding 请求转换测试 ==========

    @Nested
    @DisplayName("Embedding 请求转换测试")
    class TransformEmbeddingRequestTests {
        @Test
        @DisplayName("应正确转换 Embedding 请求")
        void shouldTransformEmbeddingRequest() throws Exception {
            EmbeddingDTO.Request request = new EmbeddingDTO.Request(
                    "text-embedding-004",
                    "Hello world",
                    null, null, null, null
            );

            Object result = adapter.transformRequestPublic(request, "embedding");
            JsonNode geminiRequest = toJsonNode(result);

            assertTrue(geminiRequest.has("requests"));
            JsonNode embeddingReq = geminiRequest.get("requests").get(0);
            assertEquals("models/text-embedding-004", embeddingReq.get("model").asText());
            assertEquals("Hello world", embeddingReq.get("content").get("parts").get(0).get("text").asText());
        }
    }

    // ========== Embedding 响应转换测试（issue #2142） ==========

    @Nested
    @DisplayName("Embedding 响应转换测试")
    class TransformEmbeddingResponseTests {

        @Test
        @DisplayName("Gemini 原生 embeddings 响应应转换为 OpenAI list 格式")
        void shouldTransformEmbeddingResponse() throws Exception {
            final String geminiResponse = """
                    {"embeddings":[{"values":[0.1,0.2,0.3]},{"values":[0.4,0.5]}]}
                    """;

            final Object result = adapter.transformResponsePublic(geminiResponse, "embedding");
            final JsonNode openAiResponse = toJsonNode(result);

            assertEquals("list", openAiResponse.get("object").asText());
            assertEquals(2, openAiResponse.get("data").size());
            assertEquals("embedding", openAiResponse.get("data").get(0).get("object").asText());
            assertEquals(0, openAiResponse.get("data").get(0).get("index").asInt());
            assertEquals(0.1, openAiResponse.get("data").get(0).get("embedding").get(0).asDouble(), 0.0001);
            assertEquals(1, openAiResponse.get("data").get(1).get("index").asInt());
            assertEquals(0.5, openAiResponse.get("data").get(1).get("embedding").get(1).asDouble(), 0.0001);
            assertEquals("gemini", openAiResponse.get("model").asText());
            assertEquals(0, openAiResponse.get("usage").get("prompt_tokens").asInt());
            assertEquals(0, openAiResponse.get("usage").get("total_tokens").asInt());
        }

        @Test
        @DisplayName("已解析为 Map 的 embeddings 响应同样应转换")
        void shouldTransformParsedEmbeddingResponse() throws Exception {
            final Map<String, Object> geminiResponse = Map.of("embeddings",
                    List.of(Map.of("values", List.of(0.1, 0.2))));

            final Object result = adapter.transformResponsePublic(geminiResponse, "embedding");
            final JsonNode openAiResponse = toJsonNode(result);

            assertEquals("list", openAiResponse.get("object").asText());
            assertEquals(0.2, openAiResponse.get("data").get(0).get("embedding").get(1).asDouble(), 0.0001);
        }
    }

    // ========== 流式分块转换（issue #1242） ==========

    @Nested
    @DisplayName("Gemini → OpenAI 流式分块转换")
    class StreamChunkTransformation {

        private JsonNode asJson(String chunk) throws Exception {
            assertNotNull(chunk, "该事件本应产出 OpenAI 分块");
            return objectMapper.readTree(chunk);
        }

        @Test
        @DisplayName("candidate 的 text 变成 delta.content")
        void textBecomesContent() throws Exception {
            String chunk = adapter.transformStreamChunkPublic(
                    "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"你好\"}],\"role\":\"model\"}}]}");
            JsonNode json = asJson(chunk);
            assertEquals("chat.completion.chunk", json.get("object").asText());
            assertEquals("你好", json.get("choices").get(0).get("delta").get("content").asText());
            assertTrue(json.get("choices").get(0).get("finish_reason").isNull());
        }

        @Test
        @DisplayName("finishReason 映射成 finish_reason")
        void finishReasonIsMapped() throws Exception {
            JsonNode stop = asJson(adapter.transformStreamChunkPublic(
                    "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"完\"}]},\"finishReason\":\"STOP\"}]}"));
            assertEquals("完", stop.get("choices").get(0).get("delta").get("content").asText());
            assertEquals("stop", stop.get("choices").get(0).get("finish_reason").asText());

            JsonNode truncated = asJson(adapter.transformStreamChunkPublic(
                    "{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\"}]}"));
            assertEquals("length", truncated.get("choices").get(0).get("finish_reason").asText());

            JsonNode filtered = asJson(adapter.transformStreamChunkPublic(
                    "{\"candidates\":[{\"finishReason\":\"SAFETY\"}]}"));
            assertEquals("content_filter", filtered.get("choices").get(0).get("finish_reason").asText());
        }

        @Test
        @DisplayName("既无正文也无结束原因的块返回 null")
        void emptyBlockIsDropped() {
            assertNull(adapter.transformStreamChunkPublic(
                    "{\"usageMetadata\":{\"promptTokenCount\":3}}"));
            assertNull(adapter.transformStreamChunkPublic(
                    "{\"candidates\":[{\"finishReason\":\"FINISH_REASON_UNSPECIFIED\"}]}"));
        }

        @Test
        @DisplayName("非 JSON 原样返回")
    void nonJsonPassesThrough() {
            String plain = "not-json";
            assertEquals(plain, adapter.transformStreamChunkPublic(plain));
        }
    }

    // ========== 流式端点路径改写（issue #2145） ==========

    @Nested
    @DisplayName("Gemini 流式端点路径改写（#2145）")
    class StreamingPathAdaptation {

        @Test
        @DisplayName(":generateContent 在流式请求中改写为 :streamGenerateContent?alt=sse")
        void generateContentRewrittenForStreaming() {
            assertEquals(
                    "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                    adapter.adaptStreamingPathPublic(
                            "/v1beta/models/gemini-2.5-flash:generateContent"));
        }

        @Test
        @DisplayName("已有查询参数时用 & 追加 alt=sse")
        void existingQueryParamsUseAmpersand() {
            assertEquals(
                    "/v1beta/models/gemini-2.5-flash:streamGenerateContent?key=abc&alt=sse",
                    adapter.adaptStreamingPathPublic(
                            "/v1beta/models/gemini-2.5-flash:generateContent?key=abc"));
        }

        @Test
        @DisplayName("已配置流式路径且带 alt=sse 时保持不变")
        void existingStreamingPathWithSseIsKept() {
            final String path = "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse";
            assertEquals(path, adapter.adaptStreamingPathPublic(path));
        }

        @Test
        @DisplayName("已配置流式路径但缺 alt=sse 时只补查询参数")
        void existingStreamingPathGetsAltSseOnly() {
            assertEquals(
                    "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                    adapter.adaptStreamingPathPublic(
                            "/v1beta/models/gemini-2.5-flash:streamGenerateContent"));
        }

        @Test
        @DisplayName("非 Gemini 生成路径与 null 原样返回")
        void unrelatedPathAndNullUnchanged() {
            assertEquals("/v1/chat/completions", adapter.adaptStreamingPathPublic("/v1/chat/completions"));
            assertNull(adapter.adaptStreamingPathPublic(null));
        }
    }
}
