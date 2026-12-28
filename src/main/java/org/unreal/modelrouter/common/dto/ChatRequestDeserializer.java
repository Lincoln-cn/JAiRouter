package org.unreal.modelrouter.common.dto;

import org.unreal.modelrouter.common.exception.InvalidChatRequestException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * OpenAI 兼容 chat 请求反序列化器：文本视图保持既有形状，含图或工具调用历史等消息额外构造规范化的 wire 视图。
 *
 * <p>wire 中的图片只接受显式白名单 data URL 或绝对 http(s) URL，不访问网络、不重写原始图片地址；
 * 校验错误仅包含安全的字段说明，不回显原始 URL / base64 / 未知内容块载荷。</p>
 */
public final class ChatRequestDeserializer extends ValueDeserializer<ChatDTO.Request> {

    private static final Set<String> SUPPORTED_IMAGE_MEDIA_TYPES =
            Set.of("png", "jpeg", "webp", "gif");
    private static final Set<String> BASIC_MESSAGE_FIELDS = Set.of("role", "content", "name");
    private static final Pattern SAFE_PART_TYPE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    @Override
    public ChatDTO.Request deserialize(final JsonParser parser, final DeserializationContext context) {
        final JsonNode root = context.readTree(parser);
        if (root == null || root.isNull()) {
            return null;
        }
        if (!root.isObject()) {
            throw new InvalidChatRequestException("request body must be a JSON object");
        }

        final String model = decode(root.get("model"), String.class, context);
        final Boolean stream = decode(root.get("stream"), Boolean.class, context);
        final Integer maxTokens = decode(root.get("max_tokens"), Integer.class, context);
        final Double temperature = decode(root.get("temperature"), Double.class, context);
        final Double topP = decode(root.get("top_p"), Double.class, context);
        final Integer topK = decode(root.get("top_k"), Integer.class, context);
        final Double frequencyPenalty = decode(root.get("frequency_penalty"), Double.class, context);
        final Double presencePenalty = decode(root.get("presence_penalty"), Double.class, context);
        final Object stop = decode(root.get("stop"), Object.class, context);
        final String user = decode(root.get("user"), String.class, context);
        final ChatDTO.Options options = decode(root.get("options"), ChatDTO.Options.class, context);
        final ChatDTO.Request.StreamOptions streamOptions =
                decode(root.get("stream_options"), ChatDTO.Request.StreamOptions.class, context);
        final List<Map<String, Object>> topLevelTools = decodeTools(root.get("tools"), context);
        final Object topLevelToolChoice = decode(root.get("tool_choice"), Object.class, context);
        final MessagesResult parsed = parseMessages(root.get("messages"), context);

        if (options != null) {
            // OpenAI 兼容入口不接受外部直接注入 wire_messages；仅服务端规范化消息后设置。
            options.setWireMessages(null);
        }

        ChatDTO.Options effectiveOptions = options;
        if (parsed.requiresWireMessages()) {
            if (effectiveOptions == null) {
                effectiveOptions = ChatDTO.Options.builder().wireMessages(parsed.wireMessages()).build();
            } else {
                effectiveOptions.setWireMessages(parsed.wireMessages());
            }
        }

        return new ChatDTO.Request(model, parsed.messages(), stream, maxTokens, temperature, topP, topK,
                frequencyPenalty, presencePenalty, stop, user, effectiveOptions, streamOptions,
                topLevelTools, topLevelToolChoice);
    }

    private static <T> T decode(final JsonNode node, final Class<T> type, final DeserializationContext context) {
        if (node == null || node.isNull()) {
            return null;
        }
        return context.readTreeAsValue(node, type);
    }

    private static List<Map<String, Object>> decodeTools(final JsonNode node,
                                                          final DeserializationContext context) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new InvalidChatRequestException("tools must be an array");
        }
        final List<Map<String, Object>> tools = new ArrayList<>();
        for (final JsonNode tool : node) {
            if (!tool.isObject()) {
                throw new InvalidChatRequestException("tools must be an array of objects");
            }
            @SuppressWarnings("unchecked")
            final Map<String, Object> value = context.readTreeAsValue(tool, Map.class);
            tools.add(value);
        }
        return tools;
    }

    private static MessagesResult parseMessages(final JsonNode messagesNode,
                                                final DeserializationContext context) {
        if (messagesNode == null || messagesNode.isNull()) {
            return new MessagesResult(null, null, false);
        }
        if (!messagesNode.isArray()) {
            throw new InvalidChatRequestException("messages must be an array");
        }

        final List<ChatDTO.Message> messages = new ArrayList<>();
        final List<Map<String, Object>> wireMessages = new ArrayList<>();
        boolean hasImage = false;
        boolean hasWireOnlyFields = false;
        for (final JsonNode messageNode : messagesNode) {
            if (!messageNode.isObject()) {
                throw new InvalidChatRequestException("messages must be an array of objects");
            }
            final String role = decodeText(messageNode.get("role"), context);
            final String name = decodeText(messageNode.get("name"), context);
            final JsonNode contentNode = messageNode.get("content");
            final ParsedContent parsed = parseContent(contentNode, role, context);
            hasImage |= parsed.hasImage();
            messages.add(new ChatDTO.Message(role, parsed.textView(), name));

            final Map<String, Object> wireMessage = new LinkedHashMap<>();
            if (role != null) {
                wireMessage.put("role", role);
            }
            if (name != null && !name.isEmpty()) {
                wireMessage.put("name", name);
            }
            if (parsed.wireContent() != null) {
                wireMessage.put("content", parsed.wireContent());
            }
            hasWireOnlyFields |= appendWireOnlyFields(messageNode, wireMessage, context);
            wireMessages.add(wireMessage);
        }
        final boolean requiresWireMessages = hasImage || hasWireOnlyFields;
        return new MessagesResult(messages, requiresWireMessages ? wireMessages : null, requiresWireMessages);
    }

    private static boolean appendWireOnlyFields(final JsonNode messageNode,
                                                final Map<String, Object> wireMessage,
                                                final DeserializationContext context) {
        boolean found = false;
        for (final String fieldName : messageNode.propertyNames()) {
            if (BASIC_MESSAGE_FIELDS.contains(fieldName)) {
                continue;
            }
            final JsonNode value = messageNode.get(fieldName);
            if (value == null || value.isNull()) {
                continue;
            }
            wireMessage.put(fieldName, context.readTreeAsValue(value, Object.class));
            found = true;
        }
        return found;
    }

    private static String decodeText(final JsonNode node, final DeserializationContext context) {
        return decode(node, String.class, context);
    }

    private static ParsedContent parseContent(final JsonNode contentNode, final String role,
                                               final DeserializationContext context) {
        if (contentNode == null || contentNode.isNull()) {
            return new ParsedContent(null, null, false);
        }
        if (contentNode.isTextual()) {
            final String text = contentNode.asText();
            return new ParsedContent(text, text, false);
        }
        if (!contentNode.isArray()) {
            throw new InvalidChatRequestException("content must be a string or an array of content parts");
        }
        if (contentNode.isEmpty()) {
            throw new InvalidChatRequestException("content must not be empty");
        }

        final List<String> texts = new ArrayList<>();
        final List<Map<String, Object>> wireParts = new ArrayList<>();
        boolean messageHasImage = false;
        for (final JsonNode partNode : contentNode) {
            final NormalizedPart part = parsePart(partNode, role, context);
            wireParts.add(part.wirePart());
            if (part.image()) {
                messageHasImage = true;
            } else {
                texts.add(part.text());
            }
        }
        final String joinedText = String.join("\n", texts);
        final Object wireContent = messageHasImage ? wireParts : joinedText;
        return new ParsedContent(joinedText, wireContent, messageHasImage);
    }

    private static NormalizedPart parsePart(final JsonNode partNode, final String role,
                                             final DeserializationContext context) {
        if (partNode == null || !partNode.isObject()) {
            throw new InvalidChatRequestException("content part must be an object");
        }
        final JsonNode typeNode = partNode.get("type");
        if (typeNode == null || !typeNode.isTextual() || typeNode.asText().isBlank()) {
            throw new InvalidChatRequestException("content part type must be a non-empty string");
        }
        final String type = typeNode.asText();
        if ("text".equals(type)) {
            final String text = requireNonEmptyText(partNode.get("text"));
            final Map<String, Object> wirePart = new LinkedHashMap<>();
            wirePart.put("type", "text");
            wirePart.put("text", text);
            return new NormalizedPart(false, text, wirePart);
        }
        if ("image_url".equals(type)) {
            if (!"user".equals(role)) {
                throw new InvalidChatRequestException("image parts are only supported in user messages");
            }
            final JsonNode imageUrlNode = partNode.get("image_url");
            if (imageUrlNode == null || !imageUrlNode.isObject()) {
                throw new InvalidChatRequestException("image_url must be an object");
            }
            final JsonNode urlNode = imageUrlNode.get("url");
            if (urlNode == null || !urlNode.isTextual() || urlNode.asText().isBlank()) {
                throw new InvalidChatRequestException("image_url.url must be a non-empty string");
            }
            final String url = urlNode.asText();
            validateImageUrl(url);
            final JsonNode detailNode = imageUrlNode.get("detail");
            final String detail;
            if (detailNode == null || detailNode.isNull()) {
                detail = null;
            } else if (!detailNode.isTextual()) {
                throw new InvalidChatRequestException("image_url.detail must be a string");
            } else {
                detail = detailNode.asText();
            }

            final Map<String, Object> normalizedImageUrl = new LinkedHashMap<>();
            normalizedImageUrl.put("url", url);
            if (detail != null) {
                normalizedImageUrl.put("detail", detail);
            }
            final Map<String, Object> wirePart = new LinkedHashMap<>();
            wirePart.put("type", "image_url");
            wirePart.put("image_url", normalizedImageUrl);
            return new NormalizedPart(true, null, wirePart);
        }

        throw new InvalidChatRequestException(safeUnsupportedPartMessage(type));
    }

    private static String requireNonEmptyText(final JsonNode textNode) {
        if (textNode == null || !textNode.isTextual() || textNode.asText().isEmpty()) {
            throw new InvalidChatRequestException("text content part requires a non-empty string 'text' field");
        }
        return textNode.asText();
    }

    private static String safeUnsupportedPartMessage(final String type) {
        if (SAFE_PART_TYPE.matcher(type).matches()) {
            return "unsupported content part type: " + type;
        }
        return "unsupported content part type";
    }

    private static void validateImageUrl(final String url) {
        final String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:")) {
            validateDataImageUrl(url, lower);
            return;
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            validateHttpUrl(url);
            return;
        }
        throw new InvalidChatRequestException("image_url.url must use a supported data:image or http(s) URL");
    }

    private static void validateDataImageUrl(final String url, final String lower) {
        final int comma = url.indexOf(',');
        if (comma < 0) {
            throw new InvalidChatRequestException("image_url.url must use a supported data:image base64 URL");
        }
        final String lowerHeader = lower.substring(0, comma);
        if (!lowerHeader.startsWith("data:image/") || !lowerHeader.endsWith(";base64")) {
            throw new InvalidChatRequestException("image_url.url must use a supported data:image base64 URL");
        }
        final String mediaType = lowerHeader.substring("data:image/".length(), lowerHeader.length() - ";base64".length());
        if (!SUPPORTED_IMAGE_MEDIA_TYPES.contains(mediaType)) {
            throw new InvalidChatRequestException("unsupported image media type");
        }
        if (!isValidBase64(url.substring(comma + 1))) {
            throw new InvalidChatRequestException("invalid base64 data");
        }
    }

    private static void validateHttpUrl(final String url) {
        try {
            final URI uri = new URI(url);
            final String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new InvalidChatRequestException("image_url.url must be a valid absolute http(s) URL");
            }
        } catch (URISyntaxException e) {
            throw new InvalidChatRequestException("image_url.url must be a valid absolute http(s) URL");
        }
    }

    private static boolean isValidBase64(final String raw) {
        final StringBuilder cleaned = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char ch = raw.charAt(i);
            if (!Character.isWhitespace(ch)) {
                cleaned.append(ch);
            }
        }
        final int length = cleaned.length();
        if (length == 0 || length % 4 != 0) {
            return false;
        }
        int padding = 0;
        for (int i = 0; i < length; i++) {
            final char ch = cleaned.charAt(i);
            if (ch == '=') {
                padding++;
                if (i < length - 2 || padding > 2) {
                    return false;
                }
                continue;
            }
            if (padding > 0) {
                return false;
            }
            final boolean alphabet = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == '+' || ch == '/';
            if (!alphabet) {
                return false;
            }
        }
        return true;
    }

    private record ParsedContent(String textView, Object wireContent, boolean hasImage) {
    }

    private record MessagesResult(List<ChatDTO.Message> messages, List<Map<String, Object>> wireMessages,
                                  boolean requiresWireMessages) {
    }

    private record NormalizedPart(boolean image, String text, Map<String, Object> wirePart) {
    }
}
