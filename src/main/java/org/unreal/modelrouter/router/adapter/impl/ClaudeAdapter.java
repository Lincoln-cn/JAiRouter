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
import java.util.function.Function;

/**
 * Anthropic Claude 适配器
 * 支持 Claude API 格式，包括：
 * - x-api-key 认证头（非 Authorization: Bearer）
 * - anthropic-version 头自动注入
 * - 请求/响应格式转换（Claude 格式 ↔ OpenAI 格式）
 *
 * @since v2.8.0
 */
@Slf4j
public class ClaudeAdapter extends BaseAdapter {

    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private final OpenAiRequestTransformer requestTransformer;
    private final OpenAiResponseTransformer responseTransformer;
    private final ObjectMapper objectMapper;

    public ClaudeAdapter(final AdapterContext context,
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
                .streaming(true)
                .build();
    }

    @Override
    protected String getAdapterType() {
        return "claude";
    }

    @Override
    protected Map<String, String> getAdditionalHeaders() {
        return Map.of("anthropic-version", ANTHROPIC_VERSION);
    }

    @Override
    protected String getAuthorizationHeader(final String authorization, final String adapterType) {
        // Claude 不使用 Authorization: Bearer 头
        // API Key 通过实例自定义头 x-api-key 传递
        // 此处返回 null 以阻止 NonStreamingRequestProcessor 添加 Authorization 头
        return null;
    }

    @Override
    protected Object transformRequest(final Object request, final String adapterType) {
        if (request instanceof ChatDTO.Request chatRequest) {
            return transformChatRequestToClaude(chatRequest);
        } else if (request instanceof EmbeddingDTO.Request embeddingRequest) {
            // Claude 目前不支持 Embedding API，但保留接口
            return requestTransformer.transformEmbeddingRequest(embeddingRequest, this::adaptModelName);
        }
        return request;
    }

    /**
     * 将 OpenAI 格式的 Chat 请求转换为 Claude 格式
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
     * Claude 格式:
     * {
     *   "model": "claude-3-sonnet-20240229",
     *   "max_tokens": 1000,
     *   "system": "You are helpful",
     *   "messages": [
     *     {"role": "user", "content": "hello"}
     *   ],
     *   "temperature": 0.7
     * }
     */
    private Object transformChatRequestToClaude(ChatDTO.Request request) {
        try {
            ObjectNode claudeRequest = objectMapper.createObjectNode();

            // 模型名称
            claudeRequest.put("model", adaptModelName(request.model()));

            // 提取 system 消息作为独立的 system 字段
            ArrayNode messages = objectMapper.createArrayNode();
            String systemPrompt = null;

            if (request.messages() != null) {
                for (Object msgObj : request.messages()) {
                    JsonNode msgNode = objectMapper.valueToTree(msgObj);
                    String role = msgNode.has("role") ? msgNode.get("role").asText() : "";
                    String content = msgNode.has("content") ? msgNode.get("content").asText() : "";

                    if ("system".equalsIgnoreCase(role)) {
                        // Claude 将 system 消息放在顶级 system 字段
                        systemPrompt = content;
                    } else {
                        messages.add(msgNode);
                    }
                }
            }

            if (systemPrompt != null) {
                claudeRequest.put("system", systemPrompt);
            }

            claudeRequest.set("messages", messages);

            // max_tokens（Claude 必填）
            if (request.maxTokens() != null) {
                claudeRequest.put("max_tokens", request.maxTokens());
            } else {
                claudeRequest.put("max_tokens", 4096); // Claude 默认值
            }

            // 可选参数
            if (request.temperature() != null) {
                claudeRequest.put("temperature", request.temperature());
            }
            if (request.topP() != null) {
                claudeRequest.put("top_p", request.topP());
            }
            if (request.stop() != null) {
                // stop 可以是 String 或 List，需要统一转换为数组
                Object stopValue = request.stop();
                if (stopValue instanceof String stopStr) {
                    ArrayNode stopArray = objectMapper.createArrayNode();
                    stopArray.add(stopStr);
                    claudeRequest.set("stop_sequences", stopArray);
                } else {
                    claudeRequest.set("stop_sequences", objectMapper.valueToTree(stopValue));
                }
            }
            if (request.stream() != null) {
                claudeRequest.put("stream", request.stream());
            }

            // Claude 特有参数
            if (request.topK() != null) {
                claudeRequest.put("top_k", request.topK());
            }

            // #1447：OpenAI 的 tools 是 [{type:"function", function:{name, description, parameters}}]，
            // Claude 要的是 [{name, description, input_schema}]；tool_choice 的
            // "auto" / "required" / {type:"function", function:{name}} 分别对应
            // {"type":"auto"} / {"type":"any"} / {"type":"tool","name":...}。
            // 不映射的话，走 claude 实例的请求永远不带工具定义，上游不会产生 tool_use。
            if (request.tools() != null && !request.tools().isEmpty()) {
                final ArrayNode claudeTools = objectMapper.createArrayNode();
                for (Object toolObj : request.tools()) {
                    final JsonNode toolNode = objectMapper.valueToTree(toolObj);
                    final JsonNode function = toolNode.path("function");
                    if (!function.has("name")) {
                        continue;
                    }
                    final ObjectNode claudeTool = objectMapper.createObjectNode();
                    claudeTool.put("name", function.get("name").asText());
                    if (function.has("description")) {
                        claudeTool.put("description", function.get("description").asText());
                    }
                    claudeTool.set("input_schema", function.has("parameters")
                            ? function.get("parameters")
                            : objectMapper.createObjectNode().put("type", "object"));
                    claudeTools.add(claudeTool);
                }
                final Object toolChoice = request.toolChoice();
                final JsonNode toolChoiceNode = toolChoice == null ? null : objectMapper.valueToTree(toolChoice);
                // #1579：tool_choice=none 表示禁止调用工具。Anthropic 没有等价取值，
                // 正确做法是整段不下发 tools/tool_choice，让模型无从发起调用。
                final boolean toolsForbidden = toolChoiceNode != null
                        && toolChoiceNode.isTextual()
                        && "none".equalsIgnoreCase(toolChoiceNode.asText());
                if (!claudeTools.isEmpty() && !toolsForbidden) {
                    claudeRequest.set("tools", claudeTools);
                    if (toolChoice != null) {
                        final JsonNode choiceNode = toolChoiceNode;
                        if (choiceNode.isTextual()) {
                            final String choiceText = choiceNode.asText();
                            if ("auto".equals(choiceText)) {
                                claudeRequest.set("tool_choice", objectMapper.createObjectNode().put("type", "auto"));
                            } else if ("required".equals(choiceText)) {
                                claudeRequest.set("tool_choice", objectMapper.createObjectNode().put("type", "any"));
                            }
                        } else if (choiceNode.isObject() && choiceNode.path("function").has("name")) {
                            final ObjectNode claudeChoice = objectMapper.createObjectNode();
                            claudeChoice.put("type", "tool");
                            claudeChoice.put("name", choiceNode.path("function").get("name").asText());
                            claudeRequest.set("tool_choice", claudeChoice);
                        }
                    }
                }
            }

            return claudeRequest;
        } catch (Exception e) {
            log.warn("Failed to transform request to Claude format: {}", e.getMessage());
            return request;
        }
    }

    @Override
    protected Object transformResponse(final Object response, final String adapterType) {
        if (response instanceof String responseStr) {
            return transformClaudeResponseToOpenAi(responseStr);
        }
        // #1444: 非流式链路里上游响应体已被解析成 Map/JsonNode 再交给本方法
        // （NonStreamingRequestProcessor 先 readValue(bodyStr, Object.class)），
        // 若只匹配 String，Claude 协议体永远转换不了 —— /v1 面把上游原始体返回给客户端，
        // /v1/messages 面则拿到空 content 与全 0 usage。
        if (response instanceof Map<?, ?> || response instanceof JsonNode) {
            try {
                final String converted = transformClaudeResponseToOpenAi(
                        objectMapper.writeValueAsString(response));
                return objectMapper.readValue(converted, Object.class);
            } catch (tools.jackson.core.JacksonException e) {
                log.warn("Failed to transform parsed Claude response to OpenAI format: {}", e.getMessage());
            }
        }
        return response;
    }

    /**
     * 将 Claude 格式的响应转换为 OpenAI 格式
     *
     * Claude 格式:
     * {
     *   "id": "msg_01XFDUDYJgAACjnvnFvZwEge",
     *   "type": "message",
     *   "role": "assistant",
     *   "content": [{"type": "text", "text": "Hello!"}],
     *   "model": "claude-3-sonnet-20240229",
     *   "stop_reason": "end_turn",
     *   "usage": {"input_tokens": 10, "output_tokens": 5}
     * }
     *
     * OpenAI 格式:
     * {
     *   "id": "chatcmpl-xxx",
     *   "object": "chat.completion",
     *   "choices": [{"message": {"role": "assistant", "content": "Hello!"}, "finish_reason": "stop"}],
     *   "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
     * }
     */
    private String transformClaudeResponseToOpenAi(String responseStr) {
        try {
            JsonNode claudeResponse = objectMapper.readTree(responseStr);

            // 如果不是 Claude 格式，直接返回
            if (!claudeResponse.has("type") || !"message".equals(claudeResponse.get("type").asText())) {
                return responseStr;
            }

            ObjectNode openAiResponse = objectMapper.createObjectNode();

            // 基本信息
            openAiResponse.put("id", "chatcmpl-" + (claudeResponse.has("id")
                    ? claudeResponse.get("id").asText() : System.currentTimeMillis()));
            openAiResponse.put("object", "chat.completion");
            openAiResponse.put("created", System.currentTimeMillis() / 1000);
            openAiResponse.put("model", claudeResponse.has("model") ? claudeResponse.get("model").asText() : "unknown");

            // 转换 choices
            ArrayNode choices = objectMapper.createArrayNode();
            ObjectNode choice = objectMapper.createObjectNode();

            // 提取内容
            ObjectNode message = objectMapper.createObjectNode();
            message.put("role", claudeResponse.has("role") ? claudeResponse.get("role").asText() : "assistant");

            if (claudeResponse.has("content") && claudeResponse.get("content").isArray()) {
                final StringBuilder contentBuilder = new StringBuilder();
                // #1447：Claude 的 tool_use 内容块要转成 OpenAI 的 tool_calls，
                // 否则客户端拿到的是空 content + 一个根本不会触发的 finish_reason。
                final ArrayNode toolCalls = objectMapper.createArrayNode();
                for (JsonNode contentBlock : claudeResponse.get("content")) {
                    if ("tool_use".equals(contentBlock.path("type").asText())) {
                        final ObjectNode call = objectMapper.createObjectNode();
                        call.put("id", contentBlock.path("id").asText());
                        call.put("type", "function");
                        final ObjectNode function = call.putObject("function");
                        function.put("name", contentBlock.path("name").asText());
                        function.put("arguments", contentBlock.has("input")
                                ? contentBlock.get("input").toString() : "{}");
                        toolCalls.add(call);
                    } else if (contentBlock.has("text")) {
                        contentBuilder.append(contentBlock.get("text").asText());
                    }
                }
                message.put("content", contentBuilder.toString());
                if (!toolCalls.isEmpty()) {
                    message.set("tool_calls", toolCalls);
                }
            }

            choice.set("message", message);

            // 转换 finish_reason
            String stopReason = claudeResponse.has("stop_reason") ? claudeResponse.get("stop_reason").asText() : "stop";
            choice.put("finish_reason", mapClaudeStopReason(stopReason));

            choices.add(choice);
            openAiResponse.set("choices", choices);

            // 转换 usage
            if (claudeResponse.has("usage")) {
                JsonNode usage = claudeResponse.get("usage");
                ObjectNode openAiUsage = objectMapper.createObjectNode();
                openAiUsage.put("prompt_tokens",
                        usage.has("input_tokens") ? usage.get("input_tokens").asInt() : 0);
                openAiUsage.put("completion_tokens",
                        usage.has("output_tokens") ? usage.get("output_tokens").asInt() : 0);
                openAiUsage.put("total_tokens",
                        openAiUsage.get("prompt_tokens").asInt() + openAiUsage.get("completion_tokens").asInt());
                openAiResponse.set("usage", openAiUsage);
            }

            return objectMapper.writeValueAsString(openAiResponse);
        } catch (Exception e) {
            log.debug("Failed to transform Claude response: {}", e.getMessage());
            return responseStr;
        }
    }

    /**
     * 映射 Claude 的 stop_reason 到 OpenAI 的 finish_reason
     */
    private String mapClaudeStopReason(String claudeStopReason) {
        return switch (claudeStopReason) {
            case "end_turn" -> "stop";
            case "max_tokens" -> "length";
            case "stop_sequence" -> "stop";
            case "tool_use" -> "tool_calls";
            default -> "stop";
        };
    }

    /**
     * 把 Anthropic 的流式事件翻译成 OpenAI 的 {@code chat.completion.chunk}（issue #1242）。
     *
     * <p>只在「OpenAI 协议入站 + Claude 上游」这条链上被调用：{@link BaseAdapter} 把
     * {@code this::transformStreamChunk} 传给 {@code StreamingRequestProcessor}，由它逐块调用。
     * Anthropic 入站（{@code /v1/messages}）走的是 {@code AnthropicStreamingTranslator}，不经这里。
     *
     * @param chunk 上游一个 SSE 事件的 data（不含 {@code data: } 前缀）
     * @return 等价的 OpenAI 分块；{@code null} 表示该事件不下发（如 {@code ping} /
     *         {@code content_block_start}），由处理器过滤掉
     */
    @Override
    protected String transformStreamChunk(final String chunk) {
        // 单帧场景没有跨帧状态，新建一个即可（既有单测按帧调用本方法）。
        return new StreamingState().transform(chunk);
    }

    @Override
    protected Function<String, String> createStreamTransform() {
        final StreamingState state = new StreamingState();
        return state::transform;
    }

    /**
     * 单个流式请求的转换状态。
     *
     * <p>#1568：Anthropic 对「无参数工具」通常不发送任何 {@code input_json_delta}，
     * 若首帧给的 {@code arguments} 是空串，客户端收到后 {@code json.loads("")} 会失败。
     * 因此需要记住哪些工具块真的收到过参数增量，在 {@code content_block_stop} 时
     * 为「零增量」的工具块补一个合法的空对象。状态必须按请求隔离，不能放到单例适配器上。</p>
     */
    private final class StreamingState {

        /** 已下发首帧、尚未收到 stop 的工具块索引。 */
        private final java.util.Set<Integer> openToolBlocks = new java.util.HashSet<>();

        /** 真的收到过参数增量的工具块索引。 */
        private final java.util.Set<Integer> toolBlocksWithDelta = new java.util.HashSet<>();

        /**
         * OpenAI 的 {@code tool_calls[].index} 是「本次响应内的第几个调用」（从 0 递增），
         * 与 Anthropic 的 content_block 索引（文本块也占号）不是一回事（#1580）。
         */
        private final java.util.Map<Integer, Integer> toolCallIndexByBlock = new java.util.HashMap<>();

        String transform(final String chunk) {
            if (chunk == null || chunk.isBlank()) {
                return chunk;
            }
            try {
                final JsonNode event = objectMapper.readTree(chunk);
                final String type = event.path("type").asText("");
                return switch (type) {
                    case "message_start" -> buildOpenAiChunk(null, "assistant", null);
                    case "content_block_start" -> handleBlockStart(event);
                    case "content_block_delta" -> handleBlockDelta(event);
                    case "message_delta" -> {
                        final String stopReason = event.path("delta").path("stop_reason").asText(null);
                        yield (stopReason == null || stopReason.isEmpty())
                                ? null
                                : buildOpenAiChunk(null, null, mapClaudeStopReason(stopReason));
                    }
                    case "content_block_stop" -> handleBlockStop(event);
                    // 终止标记交给处理器：它会在补 usage 帧后统一重发 [DONE]（#720 的既有约定）
                    case "message_stop" -> "[DONE]";
                    case "ping" -> null;
                    default -> chunk;
                };
            } catch (tools.jackson.core.JacksonException e) {
                log.debug("Failed to transform Claude stream chunk: {}", e.getMessage());
                return chunk;
            }
        }

        private String handleBlockStart(final JsonNode event) {
            final JsonNode block = event.path("content_block");
            if (!"tool_use".equals(block.path("type").asText(""))) {
                return null;
            }
            final int index = event.path("index").asInt(0);
            final int toolCallIndex = toolCallIndexByBlock.size();
            toolCallIndexByBlock.put(index, toolCallIndex);
            openToolBlocks.add(index);
            return buildToolCallStartChunk(block.path("id").asText(""),
                    block.path("name").asText(""), toolCallIndex);
        }

        private String handleBlockDelta(final JsonNode event) {
            final JsonNode delta = event.path("delta");
            final int index = event.path("index").asInt(0);
            if ("input_json_delta".equals(delta.path("type").asText(""))) {
                // #1447：空参数片段没有内容可下发，与文本空帧一样丢弃（既有 "content-free events" 约定）
                final String partialJson = delta.path("partial_json").asText("");
                if (partialJson.isEmpty()) {
                    return null;
                }
                toolBlocksWithDelta.add(index);
                return buildToolCallArgumentsChunk(partialJson, toolCallIndex(index));
            }
            final String text = delta.path("text").asText(null);
            return (text == null || text.isEmpty()) ? null : buildOpenAiChunk(text, null, null);
        }

        private String handleBlockStop(final JsonNode event) {
            final int index = event.path("index").asInt(0);
            final boolean wasToolBlock = openToolBlocks.remove(index);
            final boolean hadDelta = toolBlocksWithDelta.remove(index);
            final int toolCallIndex = toolCallIndex(index);
            toolCallIndexByBlock.remove(index);
            if (wasToolBlock && !hadDelta) {
                // #1568：零增量的工具块补一个合法的空对象，避免客户端解析空串失败。
                return buildToolCallArgumentsChunk("{}", toolCallIndex);
            }
            return null;
        }

        /** 工具块 → OpenAI 调用序号；未登记时退回块索引（理论上不会发生）。 */
        private int toolCallIndex(final int blockIndex) {
            final Integer mapped = toolCallIndexByBlock.get(blockIndex);
            return mapped == null ? blockIndex : mapped;
        }
    }

    /**
     * 构造一个 OpenAI 流式分块。
     *
     * @param content      正文增量，{@code null} 表示本块不带正文
     * @param role         角色，只有首个分块需要
     * @param finishReason 结束原因，{@code null} 表示流未结束
     * @return OpenAI {@code chat.completion.chunk} 的 JSON
     */
    /**
     * #1447：OpenAI 流式工具调用的首帧 —— {@code delta.tool_calls[0]} 携带 id / name，
     * arguments 先给空串，随后由 {@code input_json_delta} 逐段补齐。
     */
    private String buildToolCallStartChunk(final String id, final String name, final int index) {
        final ObjectNode chunk = objectMapper.createObjectNode();
        chunk.put("id", "chatcmpl-proxy");
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", System.currentTimeMillis() / 1000L);
        chunk.put("model", "");
        final ObjectNode choice = chunk.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putNull("finish_reason");
        final ObjectNode call = choice.putObject("delta").putArray("tool_calls").addObject();
        call.put("index", index);
        call.put("id", id);
        call.put("type", "function");
        final ObjectNode function = call.putObject("function");
        function.put("name", name);
        function.put("arguments", "");
        return objectMapper.writeValueAsString(chunk);
    }

    /**
     * #1447：工具调用参数的增量帧 —— OpenAI 约定按 {@code function.arguments} 拼接 JSON 片段。
     */
    private String buildToolCallArgumentsChunk(final String partialJson, final int index) {
        final ObjectNode chunk = objectMapper.createObjectNode();
        chunk.put("id", "chatcmpl-proxy");
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", System.currentTimeMillis() / 1000L);
        chunk.put("model", "");
        final ObjectNode choice = chunk.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putNull("finish_reason");
        final ObjectNode call = choice.putObject("delta").putArray("tool_calls").addObject();
        call.put("index", index);
        call.putObject("function").put("arguments", partialJson);
        return objectMapper.writeValueAsString(chunk);
    }

    private String buildOpenAiChunk(final String content, final String role, final String finishReason) {
        final ObjectNode chunk = objectMapper.createObjectNode();
        chunk.put("id", "chatcmpl-proxy");
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", System.currentTimeMillis() / 1000L);
        chunk.put("model", "");
        final ObjectNode choice = chunk.putArray("choices").addObject();
        choice.put("index", 0);
        final ObjectNode delta = choice.putObject("delta");
        if (role != null) {
            delta.put("role", role);
        }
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
