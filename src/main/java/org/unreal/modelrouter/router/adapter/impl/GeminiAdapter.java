package org.unreal.modelrouter.router.adapter.impl;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.BaseAdapter;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;

import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.dto.EmbeddingDTO;

import java.util.Map;

/**
 * Google Gemini 适配器
 * 支持 Gemini API 格式，包括：
 * - x-goog-api-key 认证头（非 Authorization: Bearer）
 * - 请求/响应格式转换（Gemini 格式 ↔ OpenAI 格式）
 *
 * Gemini API 端点:
 * - 生成内容: POST /v1beta/models/{model}:generateContent
 * - 流式生成: POST /v1beta/models/{model}:streamGenerateContent
 *
 * @since v2.8.3
 */
@Slf4j
public class GeminiAdapter extends BaseAdapter {

    private final OpenAiRequestTransformer requestTransformer;
    private final OpenAiResponseTransformer responseTransformer;
    private final ObjectMapper objectMapper;

    public GeminiAdapter(final AdapterContext context,
                         final RequestProcessingSupport requestSupport,
                         final ResilienceSupport resilienceSupport,
                         final OpenAiRequestTransformer openAiRequestTransformer,
                         final OpenAiResponseTransformer openAiResponseTransformer) {
        super(context, requestSupport, resilienceSupport);
        this.requestTransformer = openAiRequestTransformer;
        this.responseTransformer = openAiResponseTransformer;
        this.objectMapper = context.getObjectMapper();
    }

    @Override
    public AdapterCapabilities supportCapability() {
        return AdapterCapabilities.builder()
                .chat(true)
                .embedding(true)
                .streaming(true)
                .build();
    }

    @Override
    protected String getAdapterType() {
        return "gemini";
    }

    /**
     * #2145：Gemini 的流式与非流式生成使用不同端点动词。实例里通常配置
     * {@code /v1beta/models/{model}:generateContent}；流式请求必须走
     * {@code :streamGenerateContent}，并加 {@code alt=sse} 才会返回 SSE 帧
     * （否则 Gemini 返回 JSON 数组流，按 SSE 解析拿不到数据）。
     */
    @Override
    protected String adaptStreamingPath(final String path) {
        if (path == null) {
            return null;
        }
        String streamingPath = path;
        if (streamingPath.contains(":generateContent")) {
            streamingPath = streamingPath.replace(":generateContent", ":streamGenerateContent");
        }
        if (streamingPath.contains(":streamGenerateContent") && !streamingPath.contains("alt=sse")) {
            streamingPath = streamingPath + (streamingPath.contains("?") ? "&" : "?") + "alt=sse";
        }
        return streamingPath;
    }

    @Override
    protected Map<String, String> getAdditionalHeaders() {
        // Gemini 不需要额外头部，API Key 通过 x-goog-api-key 头传递
        return Map.of();
    }

    @Override
    protected String getAuthorizationHeader(final String authorization, final String adapterType) {
        // Gemini 不使用 Authorization: Bearer 头
        // API Key 通过实例自定义头 x-goog-api-key 传递
        return null;
    }

    @Override
    protected Object transformRequest(final Object request, final String adapterType) {
        if (request instanceof ChatDTO.Request chatRequest) {
            return transformChatRequestToGemini(chatRequest);
        } else if (request instanceof EmbeddingDTO.Request embeddingRequest) {
            return transformEmbeddingRequestToGemini(embeddingRequest);
        }
        return request;
    }

    /**
     * 将 OpenAI 格式的 Chat 请求转换为 Gemini 格式
     *
     * OpenAI 格式:
     * {
     *   "model": "gpt-4",
     *   "messages": [
     *     {"role": "system", "content": "You are helpful"},
     *     {"role": "user", "content": "hello"}
     *   ],
     *   "temperature": 0.7,
     *   "max_tokens": 1000
     * }
     *
     * Gemini 格式:
     * {
     *   "contents": [
     *     {"role": "user", "parts": [{"text": "hello"}]}
     *   ],
     *   "systemInstruction": {"parts": [{"text": "You are helpful"}]},
     *   "generationConfig": {
     *     "temperature": 0.7,
     *     "maxOutputTokens": 1000
     *   }
     * }
     */
    private Object transformChatRequestToGemini(ChatDTO.Request request) {
        try {
            ObjectNode geminiRequest = objectMapper.createObjectNode();

            // 转换 messages 为 contents
            ArrayNode contents = objectMapper.createArrayNode();
            ObjectNode systemInstruction = null;

            if (request.messages() != null) {
                for (Object msgObj : request.messages()) {
                    JsonNode msgNode = objectMapper.valueToTree(msgObj);
                    String role = msgNode.has("role") ? msgNode.get("role").asText() : "";
                    String content = msgNode.has("content") ? msgNode.get("content").asText() : "";

                    if ("system".equalsIgnoreCase(role)) {
                        // Gemini 将 system 消息放在 systemInstruction 字段
                        systemInstruction = objectMapper.createObjectNode();
                        ArrayNode parts = objectMapper.createArrayNode();
                        parts.add(objectMapper.createObjectNode().put("text", content));
                        systemInstruction.set("parts", parts);
                    } else {
                        // 转换为 Gemini 格式
                        ObjectNode geminiContent = objectMapper.createObjectNode();
                        // Gemini 使用 "user" 和 "model" 角色（不是 "assistant"）
                        String geminiRole = "assistant".equalsIgnoreCase(role) ? "model" : role;
                        geminiContent.put("role", geminiRole);

                        ArrayNode parts = objectMapper.createArrayNode();
                        parts.add(objectMapper.createObjectNode().put("text", content));
                        geminiContent.set("parts", parts);

                        contents.add(geminiContent);
                    }
                }
            }

            geminiRequest.set("contents", contents);

            if (systemInstruction != null) {
                geminiRequest.set("systemInstruction", systemInstruction);
            }

            // 构建 generationConfig
            ObjectNode generationConfig = objectMapper.createObjectNode();

            if (request.temperature() != null) {
                generationConfig.put("temperature", request.temperature());
            }
            if (request.topP() != null) {
                generationConfig.put("topP", request.topP());
            }
            if (request.maxTokens() != null) {
                generationConfig.put("maxOutputTokens", request.maxTokens());
            }
            if (request.stop() != null) {
                // stop 可以是 String 或 List，需要统一转换为数组
                Object stopValue = request.stop();
                if (stopValue instanceof String stopStr) {
                    ArrayNode stopArray = objectMapper.createArrayNode();
                    stopArray.add(stopStr);
                    generationConfig.set("stopSequences", stopArray);
                } else {
                    generationConfig.set("stopSequences", objectMapper.valueToTree(stopValue));
                }
            }
            // Gemini 特有参数
            if (request.topK() != null) {
                generationConfig.put("topK", request.topK());
            }

            if (generationConfig.size() > 0) {
                geminiRequest.set("generationConfig", generationConfig);
            }

            return geminiRequest;
        } catch (Exception e) {
            log.warn("Failed to transform request to Gemini format: {}", e.getMessage());
            return request;
        }
    }

    /**
     * 将 OpenAI 格式的 Embedding 请求转换为 Gemini 格式
     *
     * OpenAI 格式:
     * {
     *   "model": "text-embedding-ada-002",
     *   "input": "hello world"
     * }
     *
     * Gemini 格式:
     * {
     *   "requests": [
     *     {
     *       "model": "models/text-embedding-004",
     *       "content": {"parts": [{"text": "hello world"}]}
     *     }
     *   ]
     * }
     */
    private Object transformEmbeddingRequestToGemini(EmbeddingDTO.Request request) {
        try {
            ObjectNode geminiRequest = objectMapper.createObjectNode();

            // Gemini Embedding 使用不同的端点格式
            // 构建 requests 数组
            ArrayNode requests = objectMapper.createArrayNode();
            ObjectNode embeddingRequest = objectMapper.createObjectNode();

            embeddingRequest.put("model", "models/" + adaptModelName(request.model()));

            ObjectNode content = objectMapper.createObjectNode();
            ArrayNode parts = objectMapper.createArrayNode();

            // input 可以是 String 或 List<String>
            Object input = request.input();
            if (input instanceof String text) {
                parts.add(objectMapper.createObjectNode().put("text", text));
            } else if (input instanceof java.util.List<?> list) {
                for (Object item : list) {
                    parts.add(objectMapper.createObjectNode().put("text", item.toString()));
                }
            }

            content.set("parts", parts);
            embeddingRequest.set("content", content);

            requests.add(embeddingRequest);
            geminiRequest.set("requests", requests);

            return geminiRequest;
        } catch (Exception e) {
            log.warn("Failed to transform embedding request to Gemini format: {}", e.getMessage());
            return request;
        }
    }

    @Override
    protected Object transformResponse(final Object response, final String adapterType) {
        if (response instanceof String responseStr) {
            return transformGeminiResponseToOpenAi(responseStr);
        }
        // #1444: 非流式链路里上游响应体已被解析成 Map/JsonNode 再交给本方法
        // （NonStreamingRequestProcessor 先 readValue(bodyStr, Object.class)），
        // 若只匹配 String，Gemini 协议体永远转换不了，客户端拿到的是原生 candidates 结构。
        if (response instanceof Map<?, ?> || response instanceof JsonNode) {
            try {
                final String converted = transformGeminiResponseToOpenAi(
                        objectMapper.writeValueAsString(response));
                return objectMapper.readValue(converted, Object.class);
            } catch (tools.jackson.core.JacksonException e) {
                log.warn("Failed to transform parsed Gemini response to OpenAI format: {}", e.getMessage());
            }
        }
        return response;
    }

    /**
     * 将 Gemini 格式的响应转换为 OpenAI 格式
     *
     * Gemini 格式:
     * {
     *   "candidates": [
     *     {
     *       "content": {
     *         "parts": [{"text": "Hello!"}],
     *         "role": "model"
     *       },
     *       "finishReason": "STOP",
     *       "safetyRatings": [...]
     *     }
     *   ],
     *   "usageMetadata": {
     *     "promptTokenCount": 10,
     *     "candidatesTokenCount": 20,
     *     "totalTokenCount": 30
     *   }
     * }
     *
     * OpenAI 格式:
     * {
     *   "id": "chatcmpl-xxx",
     *   "object": "chat.completion",
     *   "choices": [{"message": {"role": "assistant", "content": "Hello!"}, "finish_reason": "stop"}],
     *   "usage": {"prompt_tokens": 10, "completion_tokens": 20, "total_tokens": 30}
     * }
     */
    private String transformGeminiResponseToOpenAi(String responseStr) {
        try {
            JsonNode geminiResponse = objectMapper.readTree(responseStr);

            // embedding 响应（batchEmbedContents 等）没有 candidates（issue #2142）
            if (!geminiResponse.has("candidates") && geminiResponse.has("embeddings")) {
                return transformGeminiEmbeddingResponseToOpenAi(geminiResponse);
            }

            // 如果不是 Gemini 格式（没有 candidates），直接返回
            if (!geminiResponse.has("candidates")) {
                return responseStr;
            }

            ObjectNode openAiResponse = objectMapper.createObjectNode();

            // 基本信息
            openAiResponse.put("id", "chatcmpl-" + System.currentTimeMillis());
            openAiResponse.put("object", "chat.completion");
            openAiResponse.put("created", System.currentTimeMillis() / 1000);

            // #1597：Gemini 原生响应用 modelVersion 表达模型名，拿不到时才回落到协议名
            openAiResponse.put("model", resolveModelVersion(geminiResponse));

            // 转换 choices
            ArrayNode choices = objectMapper.createArrayNode();

            JsonNode candidates = geminiResponse.get("candidates");
            if (candidates.isArray() && candidates.size() > 0) {
                JsonNode candidate = candidates.get(0);
                ObjectNode choice = objectMapper.createObjectNode();

                // 提取内容
                ObjectNode message = objectMapper.createObjectNode();
                message.put("role", "assistant");

                if (candidate.has("content") && candidate.get("content").has("parts")) {
                    JsonNode parts = candidate.get("content").get("parts");
                    if (parts.isArray()) {
                        StringBuilder contentBuilder = new StringBuilder();
                        for (JsonNode part : parts) {
                            if (part.has("text")) {
                                contentBuilder.append(part.get("text").asText());
                            }
                        }
                        message.put("content", contentBuilder.toString());
                    }
                }

                choice.set("message", message);

                // 转换 finishReason
                String finishReason = candidate.has("finishReason")
                        ? candidate.get("finishReason").asText()
                        : "STOP";
                choice.put("finish_reason", mapGeminiFinishReason(finishReason));

                choices.add(choice);
            }

            openAiResponse.set("choices", choices);

            // 转换 usage
            if (geminiResponse.has("usageMetadata")) {
                JsonNode usage = geminiResponse.get("usageMetadata");
                ObjectNode openAiUsage = objectMapper.createObjectNode();
                openAiUsage.put("prompt_tokens",
                        usage.has("promptTokenCount") ? usage.get("promptTokenCount").asInt() : 0);
                openAiUsage.put("completion_tokens",
                        usage.has("candidatesTokenCount") ? usage.get("candidatesTokenCount").asInt() : 0);
                openAiUsage.put("total_tokens",
                        usage.has("totalTokenCount") ? usage.get("totalTokenCount").asInt() : 0);
                openAiResponse.set("usage", openAiUsage);
            }

            return objectMapper.writeValueAsString(openAiResponse);
        } catch (Exception e) {
            log.debug("Failed to transform Gemini response: {}", e.getMessage());
            return responseStr;
        }
    }

    /**
     * 将 Gemini embedding 响应转换为 OpenAI {@code list} 格式（issue #2142）。
     *
     * <p>Gemini {@code batchEmbedContents} 返回 {@code {"embeddings":[{"values":[...]}, ...]}}；
     * OpenAI 客户端期望 {@code {"object":"list","data":[{"object":"embedding","index":0,
     * "embedding":[...]}],"model":"...","usage":{...}}}。此前没有 candidates 时原样返回，
     * 客户端拿到的是 Gemini 原生结构。</p>
     *
     * @param geminiResponse Gemini embedding 响应节点
     * @return OpenAI list 格式的响应 JSON
     */
    private String transformGeminiEmbeddingResponseToOpenAi(final JsonNode geminiResponse) throws Exception {
        final ObjectNode openAiResponse = objectMapper.createObjectNode();
        openAiResponse.put("object", "list");

        final ArrayNode data = objectMapper.createArrayNode();
        final JsonNode embeddings = geminiResponse.get("embeddings");
        if (embeddings.isArray()) {
            int index = 0;
            for (JsonNode embedding : embeddings) {
                final ObjectNode item = objectMapper.createObjectNode();
                item.put("object", "embedding");
                item.put("index", index++);
                final JsonNode values = embedding.path("values");
                item.set("embedding", values.isArray() ? values : objectMapper.createArrayNode());
                data.add(item);
            }
        }
        openAiResponse.set("data", data);

        // Gemini embedding 响应通常没有 modelVersion；沿用 chat 的回落规则（#1597）
        openAiResponse.put("model", resolveModelVersion(geminiResponse));

        final ObjectNode usage = objectMapper.createObjectNode();
        usage.put("prompt_tokens", 0);
        usage.put("total_tokens", 0);
        openAiResponse.set("usage", usage);

        return objectMapper.writeValueAsString(openAiResponse);
    }

    /**
     * 映射 Gemini 的 finishReason 到 OpenAI 的 finish_reason
     */
    private String mapGeminiFinishReason(String geminiFinishReason) {
        return switch (geminiFinishReason) {
            case "STOP" -> "stop";
            case "MAX_TOKENS" -> "length";
            case "SAFETY" -> "content_filter";
            case "RECITATION" -> "content_filter";
            default -> "stop";
        };
    }

    /**
     * 把 Gemini 的流式响应块翻译成 OpenAI 的 {@code chat.completion.chunk}（issue #1242）。
     *
     * <p>只在「OpenAI 协议入站 + Gemini 上游」这条链上被调用：{@link BaseAdapter} 把
     * {@code this::transformStreamChunk} 传给 {@code StreamingRequestProcessor}，由它逐块调用。
     *
     * @param chunk 上游一个流式响应块的 data（不含 {@code data: } 前缀）
     * @return 等价的 OpenAI 分块；{@code null} 表示该块既没有正文也没有结束信息，不必下发
     */
    @Override
    protected String transformStreamChunk(final String chunk) {
        if (chunk == null || chunk.isBlank()) {
            return chunk;
        }
        try {
            final JsonNode node = objectMapper.readTree(chunk);
            final JsonNode candidate = node.path("candidates").path(0);
            final String text = candidate.path("content").path("parts").path(0).path("text").asText(null);
            final String rawFinishReason = candidate.path("finishReason").asText("");
            final String finishReason =
                    rawFinishReason.isEmpty() || "FINISH_REASON_UNSPECIFIED".equals(rawFinishReason)
                            ? null
                            : mapGeminiFinishReason(rawFinishReason);
            if ((text == null || text.isEmpty()) && finishReason == null) {
                // 没有正文也没有结束原因：这类块（只有 usageMetadata / safetyRatings）不必下发
                return null;
            }
            return buildOpenAiChunk(text == null || text.isEmpty() ? null : text, finishReason);
        } catch (tools.jackson.core.JacksonException e) {
            log.debug("Failed to transform Gemini stream chunk: {}", e.getMessage());
            return chunk;
        }
    }

    /**
     * 构造一个 OpenAI 流式分块。
     *
     * @param content      正文增量，{@code null} 表示本块不带正文
     * @param finishReason 结束原因，{@code null} 表示流未结束
     * @return OpenAI {@code chat.completion.chunk} 的 JSON
     */
    private String resolveModelVersion(final JsonNode response) {
        final JsonNode version = response.path("modelVersion");
        return version.isTextual() && !version.asText().isBlank() ? version.asText() : "gemini";
    }

    private String buildOpenAiChunk(final String content, final String finishReason) {
        final ObjectNode chunk = objectMapper.createObjectNode();
        chunk.put("id", "chatcmpl-proxy");
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", System.currentTimeMillis() / 1000L);
        chunk.put("model", "");
        final ObjectNode choice = chunk.putArray("choices").addObject();
        choice.put("index", 0);
        final ObjectNode delta = choice.putObject("delta");
        if (content != null) {
            delta.put("content", content);
        }
        if (finishReason == null) {
            choice.putNull("finish_reason");
        } else {
            choice.put("finish_reason", finishReason);
        }
        return objectMapper.writeValueAsString(chunk);
    }
}
