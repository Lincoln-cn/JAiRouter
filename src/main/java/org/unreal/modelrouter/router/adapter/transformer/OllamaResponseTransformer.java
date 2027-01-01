package org.unreal.modelrouter.router.adapter.transformer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * Ollama响应转换器
 * 负责将Ollama API响应转换为标准格式
 */
public class OllamaResponseTransformer {

    private static final Logger LOGGER = LoggerFactory.getLogger(OllamaResponseTransformer.class);

    private final ObjectMapper objectMapper;

    public OllamaResponseTransformer(final ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 转换响应JSON为标准格式
     */
    public String transformResponseJson(final JsonNode ollamaResponse) {
        try {
            ObjectNode standardResponse = objectMapper.createObjectNode();

            if (ollamaResponse.has("choices")) {
                transformChatResponse(ollamaResponse, standardResponse);
            } else if (ollamaResponse.has("message") && ollamaResponse.get("message").isObject()) {
                // Ollama /api/chat 非流式原生响应: {"model","created_at","message":{...},"done":true}
                transformNativeChatResponse(ollamaResponse, standardResponse);
            } else if (ollamaResponse.has("embedding")) {
                // Ollama embedding 响应格式: {"embedding": [...]}
                transformOllamaEmbeddingResponse(ollamaResponse, standardResponse);
            } else if (ollamaResponse.has("data") && ollamaResponse.has("model")) {
                transformEmbeddingResponse(ollamaResponse, standardResponse);
            } else if (ollamaResponse.has("results")) {
                transformRerankResponse(ollamaResponse, standardResponse);
            } else {
                return ollamaResponse.toString();
            }

            return standardResponse.toString();
        } catch (Exception e) {
            LOGGER.warn("Failed to transform response from Ollama: {}", e.getMessage());
            return ollamaResponse.toString();
        }
    }

    /**
     * 转换流式响应块。
     *
     * <p>返回值是 SSE 的 <b>data 载荷本身，不带 {@code data: } 前缀</b> —— 外层
     * {@code StreamingRequestProcessor.transformAndWrapChunk} 用
     * {@code ServerSentEvent.builder().data(...)} 负责加前缀（issue #1351：此前本方法在转换分支里
     * 自己再拼一次前缀，客户端会收到 {@code data: data: {...}}）。</p>
     *
     * <p>三段式（issue #1351）：空/空白原样返回；{@code data: } 前缀兼容输入先剥前缀；
     * 其余按 Ollama 原生 {@code application/x-ndjson} 行解析并产出标准
     * {@code chat.completion.chunk}。</p>
     *
     * @param chunk 上游流式块
     * @return SSE data 载荷（不带 {@code data: } 前缀）；坏帧绝不回显
     */
    public String transformStreamChunk(final String chunk) {
        if (chunk == null || chunk.isBlank()) {
            // 空/空白原样返回：外层会丢弃（null）或按空载荷包装
            return chunk;
        }
        String payload = chunk;
        if (payload.startsWith("data:")) {
            payload = payload.substring("data:".length());
            if (payload.startsWith(" ")) {
                payload = payload.substring(1);
            }
        }
        if ("[DONE]".equals(payload.trim())) {
            return "[DONE]";
        }
        try {
            JsonNode chunkJson = objectMapper.readTree(payload);
            return buildStandardStreamChunk(chunkJson);
        } catch (Exception e) {
            LOGGER.warn("Failed to transform stream chunk from Ollama: {}", e.getMessage());
            // issue #1351：坏帧绝不回显给客户端（会变成 OpenAI SDK 解析失败的废帧），
            // 以终止帧收尾，保证流出的每一帧都是可解析的。
            return "[DONE]";
        }
    }

    // ==================== 私有方法 ====================

    /**
     * 构造标准 {@code chat.completion.chunk} 流式帧（issue #1351）。
     *
     * <p>形状：{@code {"id":...,"object":"chat.completion.chunk","created":<epoch 秒>,
     * "model":<上游 model>,"choices":[{"index":0,"delta":{...},"finish_reason":null| "stop"}]}}。</p>
     *
     * @param chunkJson 已解析的上游块（Ollama NDJSON 形状或带 {@code choices} 的 OpenAI 形状）
     * @return 标准帧 JSON 串（不带 {@code data: } 前缀）
     */
    private String buildStandardStreamChunk(final JsonNode chunkJson) {
        final String model = chunkJson.has("model") ? chunkJson.get("model").asText() : "";
        final ObjectNode standardChunk = objectMapper.createObjectNode();
        standardChunk.put("id", stableStreamId(model));
        standardChunk.put("object", "chat.completion.chunk");
        standardChunk.put("created", System.currentTimeMillis() / 1000);
        if (!model.isEmpty()) {
            standardChunk.put("model", model);
        }

        final JsonNode choices = chunkJson.get("choices");
        if (choices != null && choices.isArray()) {
            // OpenAI 兼容代理已经给好了 choices 形状：原样保留，只补标准外层字段
            standardChunk.set("choices", choices);
            return standardChunk.toString();
        }

        final JsonNode message = chunkJson.path("message");
        final ObjectNode delta = objectMapper.createObjectNode();
        final JsonNode role = message.path("role");
        if (role.isTextual()) {
            delta.put("role", role.asText());
        }
        delta.put("content", extractStreamContent(message.path("content")));
        final JsonNode toolCalls = message.path("tool_calls");
        if (toolCalls.isArray() && toolCalls.size() > 0) {
            delta.set("tool_calls", convertStreamToolCalls(toolCalls));
        }

        final ObjectNode choice = objectMapper.createObjectNode();
        choice.put("index", 0);
        choice.set("delta", delta);
        // issue #1351：done 帧给 "stop" 终止原因（content 与终止原因同帧是 OpenAI 合法形状）；
        // 非 done 帧显式给 null，便于客户端区分「中间帧」与「结束帧」。
        if (chunkJson.path("done").asBoolean(false)) {
            choice.put("finish_reason", "stop");
        } else {
            choice.set("finish_reason", objectMapper.getNodeFactory().nullNode());
        }
        standardChunk.set("choices", objectMapper.createArrayNode().add(choice));
        return standardChunk.toString();
    }

    /**
     * 取 {@code message.content} 并拼接成单个字符串（Ollama 分片是纯文本，兼容数组形态）。
     *
     * @param content {@code message.content} 节点
     * @return 文本内容（缺失/空为 {@code ""}）
     */
    private String extractStreamContent(final JsonNode content) {
        if (content == null || content.isMissingNode() || content.isNull()) {
            return "";
        }
        if (content.isTextual()) {
            return content.asText();
        }
        if (content.isArray()) {
            final StringBuilder builder = new StringBuilder();
            for (JsonNode part : content) {
                final JsonNode text = part.path("text");
                builder.append(text.isTextual() ? text.asText() : part.toString());
            }
            return builder.toString();
        }
        return content.asText();
    }

    /**
     * 把 Ollama 的 {@code message.tool_calls} 映射为 OpenAI 的 {@code delta.tool_calls} 形状。
     *
     * <p>Ollama 给 {@code {"function":{"name":...,"arguments":{...}}}}，OpenAI 要求
     * {@code arguments} 是 JSON <b>字符串</b> 且带 {@code index}/{@code type}。</p>
     *
     * @param toolCalls Ollama tool_calls 数组
     * @return OpenAI 形状的 tool_calls 数组
     */
    private ArrayNode convertStreamToolCalls(final JsonNode toolCalls) {
        final ArrayNode converted = objectMapper.createArrayNode();
        int index = 0;
        for (JsonNode toolCall : toolCalls) {
            final ObjectNode item = objectMapper.createObjectNode();
            item.put("index", index++);
            final JsonNode id = toolCall.path("id");
            if (id.isTextual()) {
                item.put("id", id.asText());
            }
            item.put("type", "function");
            final JsonNode function = toolCall.path("function");
            final ObjectNode fn = objectMapper.createObjectNode();
            final JsonNode name = function.path("name");
            if (name.isTextual()) {
                fn.put("name", name.asText());
            }
            final JsonNode args = function.path("arguments");
            fn.put("arguments", args.isTextual() ? args.asText() : args.toString());
            item.set("function", fn);
            converted.add(item);
        }
        return converted;
    }

    /**
     * 计算同一条流内稳定的 {@code id}（issue #1351）。
     *
     * <p>转换器是适配器级长生命周期对象，逐帧 {@code System.currentTimeMillis()} 会让客户端
     * 把同一回答识别成多条流、无法聚合；这里用「model 的确定性散列」—— 同 model 同 id，
     * 既稳定又不需要跨帧状态。</p>
     *
     * @param model 上游 model 名（可空）
     * @return 稳定的流式 id
     */
    private String stableStreamId(final String model) {
        return "chatcmpl-ollama-" + Integer.toHexString((model == null ? "" : model).hashCode());
    }

    private void transformChatResponse(final JsonNode ollamaResponse, final ObjectNode standardResponse) {
        standardResponse.set("id", ollamaResponse.path("id"));
        standardResponse.put("object", "chat.completion");
        standardResponse.put("created", System.currentTimeMillis() / 1000);

        if (ollamaResponse.has("model")) {
            standardResponse.put("model", ollamaResponse.get("model").asText());
        }

        standardResponse.set("choices", ollamaResponse.get("choices"));
        addUsageInfo(ollamaResponse, standardResponse);
    }

    /**
     * 将 Ollama {@code /api/chat} 非流式原生响应转换为 OpenAI {@code chat.completion}（issue #2141）。
     *
     * <p>Ollama 原生形状为 {@code {"model","created_at","message":{"role","content","tool_calls"},"done",
     * "done_reason","prompt_eval_count","eval_count"}}，没有 OpenAI 要求的 {@code choices} 与 {@code usage}。
     * 此前转换器只认 {@code choices} 形状，原生响应被原样透传，导致同一实例的流式与非流式协议不一致。</p>
     *
     * @param ollamaResponse Ollama 原生 chat 响应
     * @param standardResponse 待填充的标准响应
     */
    private void transformNativeChatResponse(final JsonNode ollamaResponse, final ObjectNode standardResponse) {
        final String model = ollamaResponse.path("model").asText("");
        standardResponse.put("id", stableStreamId(model));
        standardResponse.put("object", "chat.completion");
        standardResponse.put("created", resolveCreatedAt(ollamaResponse));
        if (!model.isEmpty()) {
            standardResponse.put("model", model);
        }

        final JsonNode nativeMessage = ollamaResponse.get("message");
        final ObjectNode message = objectMapper.createObjectNode();
        message.put("role", nativeMessage.path("role").asText("assistant"));
        message.put("content", extractStreamContent(nativeMessage.path("content")));
        final JsonNode toolCalls = nativeMessage.path("tool_calls");
        if (toolCalls.isArray() && toolCalls.size() > 0) {
            message.set("tool_calls", convertStreamToolCalls(toolCalls));
        }

        final ObjectNode choice = objectMapper.createObjectNode();
        choice.put("index", 0);
        choice.set("message", message);
        choice.put("finish_reason", resolveFinishReason(ollamaResponse));
        standardResponse.set("choices", objectMapper.createArrayNode().add(choice));

        addNativeChatUsageInfo(ollamaResponse, standardResponse);
    }

    /**
     * 解析 Ollama 的 {@code created_at}（ISO-8601）为 epoch 秒；缺失或不可解析时退回当前时间。
     */
    private long resolveCreatedAt(final JsonNode ollamaResponse) {
        final String createdAt = ollamaResponse.path("created_at").asText("");
        if (!createdAt.isEmpty()) {
            try {
                return Instant.parse(createdAt).getEpochSecond();
            } catch (DateTimeParseException ignored) {
                // 回退到当前时间
            }
        }
        return System.currentTimeMillis() / 1000;
    }

    /**
     * 映射 Ollama 的 {@code done_reason} 为 OpenAI 的 {@code finish_reason}。
     */
    private String resolveFinishReason(final JsonNode ollamaResponse) {
        final String doneReason = ollamaResponse.path("done_reason").asText("");
        if ("length".equalsIgnoreCase(doneReason)) {
            return "length";
        }
        return "stop";
    }

    /**
     * 从 Ollama 原生计数字段生成 OpenAI {@code usage}；缺失时回退到全 0 的默认形状。
     */
    private void addNativeChatUsageInfo(final JsonNode ollamaResponse, final ObjectNode standardResponse) {
        if (ollamaResponse.has("usage")) {
            standardResponse.set("usage", ollamaResponse.get("usage"));
            return;
        }
        if (!ollamaResponse.has("prompt_eval_count") && !ollamaResponse.has("eval_count")) {
            addUsageInfo(ollamaResponse, standardResponse);
            return;
        }
        final long promptTokens = ollamaResponse.path("prompt_eval_count").asLong(0);
        final long completionTokens = ollamaResponse.path("eval_count").asLong(0);
        final ObjectNode usage = objectMapper.createObjectNode();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", promptTokens + completionTokens);
        standardResponse.set("usage", usage);
    }

    private void transformEmbeddingResponse(final JsonNode ollamaResponse, final ObjectNode standardResponse) {
        standardResponse.put("object", "list");
        standardResponse.set("data", ollamaResponse.get("data"));
        standardResponse.put("model", ollamaResponse.get("model").asText());

        ObjectNode usage = objectMapper.createObjectNode();
        usage.put("prompt_tokens", 0);
        usage.put("total_tokens", 0);
        standardResponse.set("usage", ollamaResponse.has("usage") ? ollamaResponse.get("usage") : usage);
    }

    /**
     * 转换Ollama embedding响应为标准OpenAI格式
     * Ollama格式: {"embedding": [0.1, 0.2, ...]}
     * OpenAI格式: {"data": [{"object": "embedding", "index": 0, "embedding": [...]}], "model": "xxx", "usage": {...}}
     */
    private void transformOllamaEmbeddingResponse(final JsonNode ollamaResponse, final ObjectNode standardResponse) {
        standardResponse.put("object", "list");

        // 构建 data 数组
        ObjectNode embeddingData = objectMapper.createObjectNode();
        embeddingData.put("object", "embedding");
        embeddingData.put("index", 0);
        embeddingData.set("embedding", ollamaResponse.get("embedding"));

        standardResponse.set("data", objectMapper.createArrayNode().add(embeddingData));

        // 添加 model 字段（如果有）
        if (ollamaResponse.has("model")) {
            standardResponse.put("model", ollamaResponse.get("model").asText());
        }

        // 添加 usage 字段
        ObjectNode usage = objectMapper.createObjectNode();
        usage.put("prompt_tokens", 0);
        usage.put("total_tokens", 0);
        standardResponse.set("usage", usage);
    }

    private void transformRerankResponse(final JsonNode ollamaResponse, final ObjectNode standardResponse) {
        standardResponse.set("id", objectMapper.getNodeFactory().textNode("ollama-" + System.currentTimeMillis()));
        standardResponse.set("results", ollamaResponse.get("results"));

        if (ollamaResponse.has("model")) {
            standardResponse.put("model", ollamaResponse.get("model").asText());
        }

        addUsageInfo(ollamaResponse, standardResponse);
    }

    private void addUsageInfo(final JsonNode ollamaResponse, final ObjectNode standardResponse) {
        if (ollamaResponse.has("usage")) {
            standardResponse.set("usage", ollamaResponse.get("usage"));
        } else {
            ObjectNode usage = objectMapper.createObjectNode();
            usage.put("prompt_tokens", 0);
            usage.put("completion_tokens", 0);
            usage.put("total_tokens", 0);
            standardResponse.set("usage", usage);
        }
    }
}
