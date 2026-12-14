package org.unreal.modelrouter.router.adapter.impl;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.BaseAdapter;
import org.unreal.modelrouter.router.adapter.UpstreamStreamErrorException;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Cohere Adapter —— 适配 Cohere Chat v2 协议（{@code POST /v2/chat}）。
 *
 * <p>与 OpenAI 协议的差异集中在本类：</p>
 * <ul>
 *   <li>请求：{@code top_p}/{@code top_k} 在 Cohere 侧叫 {@code p}/{@code k}，{@code stop} 叫
 *       {@code stop_sequences}；{@code messages} 只认 {@code role/content} 文本形态。</li>
 *   <li>响应：正文在 {@code message.content[]} 的 text 块里，用量在
 *       {@code usage.billed_units.{input_tokens,output_tokens}}（{@code tokens.*} 是未计费口径），
 *       结束原因是 {@code COMPLETE}/{@code MAX_TOKENS}/{@code TOOL_CALL} 这类大写枚举。</li>
 *   <li>流式：SSE 的 {@code data} 是带 {@code type} 的事件（{@code message-start} /
 *       {@code content-delta} / {@code content-end} / {@code message-end}），正文在
 *       {@code delta.message.content.text}。</li>
 * </ul>
 *
 * <p><b>范围说明</b>：本适配器支持纯文本对话与工具定义的透传（Cohere v2 的 {@code tools} 形状与
 * OpenAI 相同）；流式工具调用事件（{@code tool-call-*}）暂不下发，只打 warn —— 客户端在流式下
 * 依赖工具调用时请改用非流式。</p>
 *
 * @author JAiRouter Team
 */
public class CohereAdapter extends BaseAdapter {

    private static final Logger LOGGER = LoggerFactory.getLogger(CohereAdapter.class);

    private static final String ADAPTER_TYPE = "cohere";

    /** Cohere 的结束原因到 OpenAI 的 finish_reason 的映射。 */
    private static final Map<String, String> FINISH_REASON_MAPPING = Map.of(
            "COMPLETE", "stop",
            "STOP_SEQUENCE", "stop",
            "MAX_TOKENS", "length",
            "TOOL_CALL", "tool_calls",
            "ERROR", "stop");

    private final ObjectMapper objectMapper;

    /**
     * 构造 Cohere 适配器。
     *
     * @param context          适配器上下文
     * @param requestSupport   请求处理支撑组件
     * @param resilienceSupport 韧性支撑组件
     */
    public CohereAdapter(final AdapterContext context,
                         final RequestProcessingSupport requestSupport,
                         final ResilienceSupport resilienceSupport) {
        super(context, requestSupport, resilienceSupport);
        this.objectMapper = context.getObjectMapper();
    }

    @Override
    public AdapterCapabilities supportCapability() {
        return AdapterCapabilities.builder()
                .chat(true)
                .streaming(true)
                .build();
    }

    @Override
    protected String getAdapterType() {
        return ADAPTER_TYPE;
    }

    @Override
    protected Object transformRequest(final Object request, final String adapterType) {
        if (request instanceof ChatDTO.Request chatRequest) {
            return toCohereRequest(chatRequest);
        }
        return request;
    }

    @Override
    protected Object transformResponse(final Object response, final String adapterType) {
        if (response instanceof String responseStr) {
            return toOpenAiResponse(responseStr);
        }
        // 非流式链路里上游响应体可能已被解析成 Map/JsonNode 再交进来（同 ClaudeAdapter #1444）。
        if (response instanceof Map<?, ?> || response instanceof JsonNode) {
            try {
                final String converted = toOpenAiResponse(objectMapper.writeValueAsString(response));
                return objectMapper.readValue(converted, Object.class);
            } catch (tools.jackson.core.JacksonException e) {
                LOGGER.warn("Cohere 响应转换失败，原样透传: {}", e.getMessage());
                return response;
            }
        }
        return response;
    }

    @Override
    protected String transformStreamChunk(final String chunk) {
        return new StreamingState(objectMapper).transform(chunk);
    }

    @Override
    protected Function<String, String> createStreamTransform() {
        final StreamingState state = new StreamingState(objectMapper);
        return state::transform;
    }

    /* ---------------- 请求：OpenAI → Cohere v2 ---------------- */

    private Object toCohereRequest(final ChatDTO.Request chatRequest) {
        final ObjectNode body = objectMapper.createObjectNode();
        if (chatRequest.model() != null) {
            body.put("model", chatRequest.model());
        }
        if (chatRequest.stream() != null) {
            body.put("stream", chatRequest.stream());
        }
        body.set("messages", buildMessages(chatRequest));

        if (chatRequest.temperature() != null) {
            body.put("temperature", chatRequest.temperature());
        }
        if (chatRequest.topP() != null) {
            body.put("p", chatRequest.topP());
        }
        if (chatRequest.topK() != null) {
            body.put("k", chatRequest.topK());
        }
        if (chatRequest.maxTokens() != null) {
            body.put("max_tokens", chatRequest.maxTokens());
        }
        if (chatRequest.frequencyPenalty() != null) {
            body.put("frequency_penalty", chatRequest.frequencyPenalty());
        }
        if (chatRequest.presencePenalty() != null) {
            body.put("presence_penalty", chatRequest.presencePenalty());
        }
        final List<String> stopSequences = normalizeStop(chatRequest.stop());
        if (!stopSequences.isEmpty()) {
            final ArrayNode stopNode = body.putArray("stop_sequences");
            stopSequences.forEach(stopNode::add);
        }
        final List<Map<String, Object>> tools = chatRequest.tools();
        if (tools != null && !tools.isEmpty()) {
            // Cohere v2 的 tools 形状与 OpenAI 一致（type/function{name,description,parameters}）。
            body.set("tools", objectMapper.valueToTree(tools));
            final String toolChoice = normalizeToolChoice(chatRequest.toolChoice());
            if (toolChoice != null) {
                body.put("tool_choice", toolChoice);
            }
        }
        return body;
    }

    private ArrayNode buildMessages(final ChatDTO.Request chatRequest) {
        final ArrayNode messages = objectMapper.createArrayNode();
        if (chatRequest.messages() == null) {
            return messages;
        }
        for (final ChatDTO.Message message : chatRequest.messages()) {
            if (message == null) {
                continue;
            }
            final ObjectNode node = messages.addObject();
            node.put("role", normalizeRole(message.role()));
            node.put("content", message.content() == null ? "" : message.content());
        }
        return messages;
    }

    private static String normalizeRole(final String role) {
        if (role == null) {
            return "user";
        }
        return switch (role.trim().toLowerCase()) {
            case "developer" -> "system";
            case "function" -> "tool";
            default -> role.trim().toLowerCase();
        };
    }

    private static List<String> normalizeStop(final Object stop) {
        final List<String> result = new ArrayList<>();
        if (stop instanceof String single) {
            if (!single.isBlank()) {
                result.add(single);
            }
        } else if (stop instanceof List<?> list) {
            for (final Object item : list) {
                if (item instanceof String text && !text.isBlank()) {
                    result.add(text);
                }
            }
        }
        return result;
    }

    private static String normalizeToolChoice(final Object toolChoice) {
        if (toolChoice instanceof String choice) {
            return switch (choice.trim().toLowerCase()) {
                case "required" -> "REQUIRED";
                case "none" -> "NONE";
                default -> null;
            };
        }
        return null;
    }

    /* ---------------- 响应：Cohere v2 → OpenAI ---------------- */

    private String toOpenAiResponse(final String cohereBody) {
        final JsonNode root;
        try {
            root = objectMapper.readTree(cohereBody);
        } catch (tools.jackson.core.JacksonException e) {
            return cohereBody;
        }
        final JsonNode message = root.path("message");
        // 错误响应形如 {"message":"invalid api token"} —— message 是字符串，原样透传给中央错误处理。
        if (!message.isObject()) {
            return cohereBody;
        }
        final ObjectNode openAi = objectMapper.createObjectNode();
        openAi.put("id", "chatcmpl-" + root.path("id").asText(String.valueOf(System.currentTimeMillis())));
        openAi.put("object", "chat.completion");
        openAi.put("created", System.currentTimeMillis() / 1000);
        openAi.put("model", root.path("model").asText("unknown"));

        final ObjectNode choice = openAi.putArray("choices").addObject();
        choice.put("index", 0);
        final ObjectNode messageNode = choice.putObject("message");
        messageNode.put("role", "assistant");
        messageNode.put("content", extractText(message.path("content")));
        final JsonNode toolCalls = message.path("tool_calls");
        if (toolCalls.isArray() && !toolCalls.isEmpty()) {
            messageNode.set("tool_calls", toolCalls.deepCopy());
        }
        choice.put("finish_reason", mapFinishReason(root.path("finish_reason").asText(null)));

        openAi.set("usage", buildUsage(root.path("usage")));
        return openAi.toString();
    }

    private static String extractText(final JsonNode content) {
        if (content.isTextual()) {
            return content.asText();
        }
        if (!content.isArray()) {
            return "";
        }
        final StringBuilder text = new StringBuilder();
        for (final JsonNode block : content) {
            if ("text".equals(block.path("type").asText()) && block.has("text")) {
                text.append(block.get("text").asText());
            }
        }
        return text.toString();
    }

    private ObjectNode buildUsage(final JsonNode usage) {
        final ObjectNode node = objectMapper.createObjectNode();
        // billed_units 是计费口径，tokens 是原始口径；没有 billed_units 时才回落。
        final JsonNode billed = usage.path("billed_units");
        final JsonNode source = billed.isObject() ? billed : usage.path("tokens");
        final int promptTokens = source.path("input_tokens").asInt(0);
        final int completionTokens = source.path("output_tokens").asInt(0);
        node.put("prompt_tokens", promptTokens);
        node.put("completion_tokens", completionTokens);
        node.put("total_tokens", promptTokens + completionTokens);
        return node;
    }

    private static String mapFinishReason(final String cohereFinishReason) {
        if (cohereFinishReason == null) {
            return "stop";
        }
        return FINISH_REASON_MAPPING.getOrDefault(cohereFinishReason, "stop");
    }

    /* ---------------- 流式：Cohere SSE → OpenAI chunk ---------------- */

    /**
     * 单个流式请求的转换状态。
     *
     * <p>{@code id} 来自 {@code message-start}，后续 chunk 复用；单帧调用（{@link #transformStreamChunk}）
     * 没有跨帧状态，每次新建一个 —— 与 ClaudeAdapter 的处理一致。</p>
     */
    private static final class StreamingState {

        private final ObjectMapper mapper;
        private String id = "chatcmpl-cohere";
        private long created = System.currentTimeMillis() / 1000;
        private boolean toolCallWarned;

        StreamingState(final ObjectMapper mapper) {
            this.mapper = mapper;
        }

        String transform(final String chunk) {
            if (chunk == null || chunk.isBlank()) {
                return null;
            }
            final JsonNode event;
            try {
                event = mapper.readTree(chunk);
            } catch (tools.jackson.core.JacksonException e) {
                return null;
            }
            final String type = event.path("type").asText("");
            return switch (type) {
                case "message-start" -> {
                    id = "chatcmpl-" + event.path("id").asText(id);
                    yield buildChunk(deltaWithRole(), null, null);
                }
                case "content-delta" -> {
                    final String text = event.path("delta").path("message").path("content").path("text").asText(null);
                    yield text == null ? null : buildChunk(deltaWithContent(text), null, null);
                }
                case "message-end" -> {
                    final String finishReason = event.path("delta").path("finish_reason").asText(null);
                    if (isErrorFinishReason(finishReason)) {
                        throw new UpstreamStreamErrorException("Cohere 上游流式返回错误事件");
                    }
                    yield buildChunk(
                            mapper.createObjectNode(),
                            mapFinishReason(finishReason),
                            event.path("delta").path("usage"));
                }
                // #1844：Cohere 以流内事件/结束原因报告失败时不能当普通事件放行或映射成 stop，
                // 否则处理器会把它当正常收尾（补 [DONE]、记成功、写缓存）。
                case "stream-error", "error" -> throw new UpstreamStreamErrorException(
                        "Cohere 上游流式返回错误事件");
                case "tool-call-start", "tool-call-delta", "tool-plan-delta" -> {
                    if (!toolCallWarned) {
                        toolCallWarned = true;
                        LOGGER.warn("Cohere 流式工具调用事件暂不下发（{}），客户端如需工具调用请改用非流式", type);
                    }
                    yield null;
                }
                default -> null;
            };
        }

        /** message-end 的 finish_reason 是否为失败标记（Cohere 用大写 ERROR）。 */
        private static boolean isErrorFinishReason(final String finishReason) {
            return "ERROR".equalsIgnoreCase(finishReason);
        }

        private ObjectNode deltaWithRole() {
            final ObjectNode delta = mapper.createObjectNode();
            delta.put("role", "assistant");
            return delta;
        }

        private ObjectNode deltaWithContent(final String text) {
            final ObjectNode delta = mapper.createObjectNode();
            delta.put("content", text);
            return delta;
        }

        private String buildChunk(final ObjectNode delta, final String finishReason, final JsonNode usage) {
            final ObjectNode root = mapper.createObjectNode();
            root.put("id", id);
            root.put("object", "chat.completion.chunk");
            root.put("created", created);
            root.put("model", "unknown");
            final ObjectNode choice = root.putArray("choices").addObject();
            choice.put("index", 0);
            choice.set("delta", delta);
            if (finishReason == null) {
                choice.putNull("finish_reason");
            } else {
                choice.put("finish_reason", finishReason);
            }
            if (usage != null && usage.isObject() && !usage.isEmpty()) {
                final ObjectNode usageNode = mapper.createObjectNode();
                final JsonNode billed = usage.path("billed_units");
                final JsonNode source = billed.isObject() ? billed : usage.path("tokens");
                final int promptTokens = source.path("input_tokens").asInt(0);
                final int completionTokens = source.path("output_tokens").asInt(0);
                usageNode.put("prompt_tokens", promptTokens);
                usageNode.put("completion_tokens", completionTokens);
                usageNode.put("total_tokens", promptTokens + completionTokens);
                root.set("usage", usageNode);
            }
            return root.toString();
        }
    }
}
