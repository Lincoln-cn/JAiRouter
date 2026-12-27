package org.unreal.modelrouter.router.vision;

import org.unreal.modelrouter.common.dto.ChatDTO;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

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
 * V5a：视觉请求记录副本的脱敏与结构判定。
 *
 * <p>只用于日志、调用历史、捕获副本等记录面；不参与上游实际请求体。</p>
 */
public final class VisionPayloadRedactor {

    /** 图片块的 wire type：OpenAI image_url / Anthropic image / input_image. */
    private static final Set<String> IMAGE_BLOCK_TYPES = Set.of("image", "image_url", "input_image");
    private static final Pattern SAFE_IMAGE_MEDIA_TYPE = Pattern.compile("image/[a-z0-9][a-z0-9.+-]{0,62}");
    private static final Pattern SENSITIVE_IMAGE_TEXT = Pattern.compile(
            "(?i)data:image/[^\\s\"'<>\\\\]+|https?://[^\\s\"'<>\\\\]+");

    private VisionPayloadRedactor() {
    }

    /**
     * 通过 ChatDTO 的结构化 wireMessages 判断是否包含图片块。
     *
     * @param request 任意请求对象
     * @return 仅 ChatDTO.Request 且 wireMessages 中有图片块时为 true
     */
    public static boolean isVisionRequest(final Object request) {
        if (!(request instanceof ChatDTO.Request chatRequest)) {
            return false;
        }
        final List<Map<String, Object>> wireMessages = chatRequest.wireMessages();
        if (wireMessages == null) {
            return false;
        }
        for (final Map<String, Object> message : wireMessages) {
            if (message == null || !(message.get("content") instanceof List<?> parts)) {
                continue;
            }
            for (final Object part : parts) {
                if (part instanceof Map<?, ?> block) {
                    final Object type = block.get("type");
                    if (type instanceof CharSequence text
                            && IMAGE_BLOCK_TYPES.contains(text.toString())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * 序列化并返回脱敏后的记录副本 JSON。不修改入参对象。
     *
     * @param value  待记录的 DTO / Map / List
     * @param mapper 序列化器
     * @return 脱敏 JSON
     * @throws JacksonException JSON 序列化或反序列化失败
     */
    public static String toRedactedJson(final Object value, final ObjectMapper mapper) throws JacksonException {
        final String serialized = value instanceof String text ? text : mapper.writeValueAsString(value);
        final Object tree = mapper.readValue(serialized, Object.class);
        final Object redacted = redactNode(tree);
        return redacted.equals(tree) ? serialized : mapper.writeValueAsString(redacted);
    }

    private static Object redactNode(final Object node) {
        if (node instanceof Map<?, ?> map) {
            final Object type = map.get("type");
            if (type instanceof CharSequence text
                    && IMAGE_BLOCK_TYPES.contains(text.toString())) {
                return redactImageBlock(map);
            }
            final Map<String, Object> copy = new LinkedHashMap<>();
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), redactNode(entry.getValue()));
            }
            return copy;
        }
        if (node instanceof Iterable<?> items) {
            final List<Object> copy = new ArrayList<>();
            for (final Object item : items) {
                copy.add(redactNode(item));
            }
            return copy;
        }
        return node;
    }

    /**
     * 清除日志或异常消息中的图片 data URL 与普通 URL 查询串（含 fragment）。
     *
     * <p>用于解析异常等可能携带请求原文的文本；只保留安全 location 摘要。</p>
     *
     * @param text 待记录文本，可为 null
     * @return 已脱敏文本
     */
    public static String redactSensitiveText(final String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        final java.util.regex.Matcher matcher = SENSITIVE_IMAGE_TEXT.matcher(text);
        final StringBuffer sanitized = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(sanitized,
                    java.util.regex.Matcher.quoteReplacement(redactImageLocation(matcher.group())));
        }
        matcher.appendTail(sanitized);
        return sanitized.toString();
    }

    private static Map<String, Object> redactImageBlock(final Map<?, ?> imageBlock) {
        final Map<String, Object> copy = new LinkedHashMap<>();
        final Object mediaType = imageBlock.get("media_type");
        for (final Map.Entry<?, ?> entry : imageBlock.entrySet()) {
            final String key = String.valueOf(entry.getKey());
            final Object value = entry.getValue();
            switch (key) {
                case "image_url" -> copy.put(key, redactImageUrlValue(value));
                case "url" -> copy.put(key, value instanceof CharSequence text
                        ? redactImageLocation(text.toString()) : value);
                case "source" -> copy.put(key, value instanceof Map<?, ?> source
                        ? redactImageSource(source, mediaType) : redactNode(value));
                case "media_type" -> copy.put(key, safeImageMediaType(value));
                case "data", "base64" -> copy.put(key, value instanceof CharSequence text
                        ? base64Placeholder(mediaType, text.toString()) : value);
                default -> copy.put(key, redactNode(value));
            }
        }
        return copy;
    }

    private static Object redactImageUrlValue(final Object value) {
        if (value instanceof CharSequence text) {
            return redactImageLocation(text.toString());
        }
        if (value instanceof Map<?, ?> urlMap) {
            final Map<String, Object> copy = new LinkedHashMap<>();
            for (final Map.Entry<?, ?> entry : urlMap.entrySet()) {
                final String key = String.valueOf(entry.getKey());
                final Object fieldValue = entry.getValue();
                if ("url".equals(key) && fieldValue instanceof CharSequence text) {
                    copy.put(key, redactImageLocation(text.toString()));
                } else {
                    copy.put(key, redactNode(fieldValue));
                }
            }
            return copy;
        }
        return redactNode(value);
    }

    private static Map<String, Object> redactImageSource(final Map<?, ?> source, final Object fallbackMediaType) {
        final Object mediaType = source.get("media_type") != null ? source.get("media_type") : fallbackMediaType;
        final Map<String, Object> copy = new LinkedHashMap<>();
        for (final Map.Entry<?, ?> entry : source.entrySet()) {
            final String key = String.valueOf(entry.getKey());
            final Object value = entry.getValue();
            if ("data".equals(key) && value instanceof CharSequence text) {
                copy.put(key, base64Placeholder(mediaType, text.toString()));
            } else if ("media_type".equals(key)) {
                copy.put(key, safeImageMediaType(value));
            } else if ("url".equals(key) && value instanceof CharSequence text) {
                copy.put(key, redactImageLocation(text.toString()));
            } else {
                copy.put(key, redactNode(value));
            }
        }
        return copy;
    }

    private static String base64Placeholder(final Object mediaType, final String data) {
        final String type = safeImageMediaType(mediaType);
        final long length = data.replaceAll("\\s", "").length();
        return "[image data:" + type + ";base64 " + length + " chars]";
    }

    private static String safeImageMediaType(final Object mediaType) {
        if (!(mediaType instanceof CharSequence text)) {
            return "image/*";
        }
        final String candidate = text.toString().trim().toLowerCase(Locale.ROOT);
        return SAFE_IMAGE_MEDIA_TYPE.matcher(candidate).matches() ? candidate : "image/*";
    }

    /**
     * 图片位置的记录占位符：data URL 保留 mime 与长度；http(s) URL 只保留 scheme/host/port/path。
     */
    static String redactImageLocation(final String raw) {
        if (raw == null) {
            return null;
        }
        final String trimmed = raw.trim();
        if (trimmed.regionMatches(true, 0, "data:", 0, 5)) {
            final int comma = trimmed.indexOf(',');
            if (comma < 0) {
                return "[image data malformed]";
            }
            final String meta = trimmed.substring(5, comma);
            final int semicolon = meta.indexOf(';');
            if (semicolon <= 0 || !meta.substring(semicolon + 1).equalsIgnoreCase("base64")
                    || !meta.substring(0, semicolon).toLowerCase(Locale.ROOT).startsWith("image/")) {
                return "[image data malformed]";
            }
            final String rawMime = meta.substring(0, semicolon);
            final String candidate = rawMime.toLowerCase(Locale.ROOT);
            final String mime = SAFE_IMAGE_MEDIA_TYPE.matcher(candidate).matches() ? candidate : "image/*";
            final String payload = trimmed.substring(comma + 1);
            return "[image data:" + mime + ";base64 " + payload.replaceAll("\\s", "").length() + " chars]";
        }
        try {
            final URI uri = new URI(trimmed);
            final String scheme = uri.getScheme();
            final String host = uri.getHost();
            if (host == null || scheme == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                return "[image url]";
            }
            final StringBuilder safe = new StringBuilder(scheme.toLowerCase(Locale.ROOT))
                    .append("://").append(host);
            if (uri.getPort() != -1) {
                safe.append(':').append(uri.getPort());
            }
            if (uri.getRawPath() != null) {
                safe.append(uri.getRawPath());
            }
            return "[image " + safe + "]";
        } catch (URISyntaxException e) {
            return "[image url]";
        }
    }
}
