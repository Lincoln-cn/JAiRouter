package org.unreal.modelrouter.router.cache;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.dto.EmbeddingDTO;
import org.unreal.modelrouter.common.dto.RerankDTO;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * v2.9.9: 响应缓存键构建器（静态工具）.
 *
 * <p>按 serviceType 对请求体做规范化（稳定序列化：字段序固定、null 剔除、
 * 字符串空白归一 trim、嵌套 Map 字典序归一、列表保序），组装租户隔离键：
 *
 * <pre>
 * key = rc:{serviceType}:{model}:{SHA-256(tenantKey | [user?] | serviceType | model | canonicalJson)}
 * </pre>
 *
 * <p>serviceType 与 model 在键中可读（用于按前缀失效），SHA-256 段防明文内容泄露。
 * P0 未发布无兼容负担，直接采用三段式。
 *
 * <p>规范化字段范围（P0 三种服务）：
 * <ul>
 *   <li>CHAT：messages(逐条 role+content+name，列表稳定序) / stream / maxTokens /
 *       temperature / topP / topK / frequencyPenalty / presencePenalty / n / stop
 *       + options 白名单（排除 requestId/priority/prefixCacheHash/enablePrefixCaching 元数据；
 *       cacheSalt 非空时整体返回 null 表示显式绕过；v3.1 PR-5 起含 tools / toolChoice /
 *       wireMessages——Anthropic 入口的工具会话消息，避免不同工具轮次互相命中；
 *       #722 起 include_stop_str_in_output / ignore_eos 亦入键）</li>
 *   <li>EMBEDDING：input(String 或 List 稳定序) / encodingFormat / dimensions</li>
 *   <li>RERANK：query / documents(稳定序) / topN / returnDocuments</li>
 * </ul>
 *
 * <p>键内不含明文 api key / user / 消息内容（整体 SHA-256 哈希化）。
 * 其余服务类型或 DTO 形态不匹配时返回 null（不缓存）。
 *
 * @author JAiRouter Team
 * @since 2.9.9
 */
public final class ResponseCacheKeyBuilder {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String SHA_256 = "SHA-256";

    /** 键前缀 */
    private static final String KEY_PREFIX = "rc:";

    /** 分隔符（与键段拼接一致） */
    private static final char DELIMITER = '|';

    /** 租户内 user 隔离粒度：与既往行为一致（#1730） */
    public static final String ISOLATION_OPTIONAL = "optional";

    /** 租户内 user 隔离粒度：必须带 user 才缓存（#1730） */
    public static final String ISOLATION_STRICT = "strict";

    /** 租户内 user 隔离粒度：忽略 user，同租户键共享（#1730） */
    public static final String ISOLATION_OFF = "off";

    private ResponseCacheKeyBuilder() {
        // 工具类，禁止实例化
    }

    /**
     * 构建响应缓存键.
     *
     * <p>键格式: {@code rc:{serviceType}:{model}:{sha256}}。
     * serviceType/model 可读，SHA-256 段防明文内容泄露。
     *
     * @param tenantKey 租户键（apiKeyId，缺省回退 clientIp，由调用方解析）
     * @param serviceType 服务类型（仅 P0 三种可缓存）
     * @param requestDto 原始请求 DTO
     * @return 三段式缓存键；不可缓存（类型不支持/cacheSalt 绕过/入参缺失）时返回 null
     */
    public static String build(final String tenantKey, final ServiceType serviceType,
                               final Object requestDto) {
        return build(tenantKey, serviceType, requestDto, ISOLATION_OPTIONAL);
    }

    /**
     * 构建响应缓存键（带租户内 user 隔离粒度，#1730）.
     *
     * @param tenantKey   租户键（apiKeyId，缺省回退 clientIp，由调用方解析）
     * @param serviceType 服务类型（仅 P0 三种可缓存）
     * @param requestDto  原始请求 DTO
     * @param isolation   隔离粒度，见 {@link #ISOLATION_OPTIONAL} / {@link #ISOLATION_STRICT} /
     *                    {@link #ISOLATION_OFF}；{@code null}、空白或未知值按 optional 处理
     * @return 三段式缓存键；不可缓存（类型不支持/cacheSalt 绕过/入参缺失/strict 下缺 user）时返回 null
     */
    public static String build(final String tenantKey, final ServiceType serviceType,
                               final Object requestDto, final String isolation) {
        if (tenantKey == null || tenantKey.isBlank() || serviceType == null || requestDto == null) {
            return null;
        }
        final String effectiveIsolation = normalizeIsolation(isolation);
        Map<String, Object> body = normalizeBody(serviceType, requestDto);
        if (body == null) {
            return null;
        }
        String model = extractModel(requestDto);
        String modelSegment = model != null ? model.trim() : "";
        // SHA-256 段: 纯哈希内容，无前缀
        StringBuilder input = new StringBuilder(tenantKey.trim());
        input.append(DELIMITER);
        if (!ISOLATION_OFF.equals(effectiveIsolation)) {
            String user = extractUser(requestDto);
            if (user != null && !user.isBlank()) {
                input.append(user.trim()).append(DELIMITER);
            } else if (ISOLATION_STRICT.equals(effectiveIsolation)) {
                // strict：没有 user 就不写不读，避免同租户内不同终端用户共享缓存。
                return null;
            }
        }
        input.append(serviceType.name()).append(DELIMITER);
        input.append(modelSegment).append(DELIMITER);
        input.append(canonicalJson(body));
        String hash = sha256Hex(input.toString());
        // 三段式: rc:{serviceType}:{model}:{sha256}；模型段转义 ':' 与 '%' 防止前缀互相误匹配（#1824）
        return KEY_PREFIX + serviceType.name() + ":" + encodeModelSegment(modelSegment) + ":" + hash;
    }

    /**
     * 构建键前缀（用于按 serviceType 或 serviceType+model 失效）.
     *
     * <p>返回格式:
     * <ul>
     *   <li>{@code rc:{serviceType}:} — 按服务类型失效</li>
     *   <li>{@code rc:{serviceType}:{model}:} — 按模型失效</li>
     * </ul>
     *
     * @param serviceType 服务类型
     * @param model 模型名称（可选，null 时仅按服务类型）
     * @return 键前缀
     */
    public static String buildPrefix(final ServiceType serviceType, final String model) {
        if (serviceType == null) {
            return KEY_PREFIX;
        }
        String prefix = KEY_PREFIX + serviceType.name() + ":";
        if (model != null && !model.isBlank()) {
            prefix += encodeModelSegment(model.trim()) + ":";
        }
        return prefix;
    }

    /**
     * 转义模型名里的 ':' 与 '%'（#1824）.
     *
     * <p>键格式以 ':' 分隔段；模型名里本就可能有 ':'（如 {@code gpt-4:latest}），
     * 不转义时 {@code buildPrefix(chat, "gpt-4")} 的 {@code rc:chat:gpt-4:} 会误删
     * {@code gpt-4:latest} 的条目。先转 '%' 再转 ':'；不含这两个字符的模型名
     * 生成的历史键保持不变。</p>
     */
    static String encodeModelSegment(final String model) {
        if (model == null) {
            return "";
        }
        return model.replace("%", "%25").replace(":", "%3A");
    }

    /**
     * 按服务类型分派并规范化请求体.
     *
     * @param serviceType 服务类型
     * @param requestDto 请求 DTO
     * @return 规范化字段 Map；不可缓存时返回 null
     */
    private static Map<String, Object> normalizeBody(final ServiceType serviceType,
                                                     final Object requestDto) {
        switch (serviceType) {
            case chat:
                return normalizeChat(requestDto);
            case embedding:
                return normalizeEmbedding(requestDto);
            case rerank:
                return normalizeRerank(requestDto);
            default:
                return null;
        }
    }

    /**
     * 规范化 chat 请求体.
     */
    private static Map<String, Object> normalizeChat(final Object requestDto) {
        if (!(requestDto instanceof ChatDTO.Request request)) {
            return null;
        }
        // cacheSalt 非空 → 显式绕过缓存
        if (request.cacheSalt() != null && !request.cacheSalt().isBlank()) {
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        List<Map<String, Object>> messages = normalizeMessages(request.messages());
        if (messages != null && !messages.isEmpty()) {
            body.put("messages", messages);
        }
        // stream: null 与 false 同义（均走非流式处理），归一为 false
        body.put("stream", Boolean.TRUE.equals(request.stream()));
        // #1923: stream_options.include_usage=true 的响应必须带 usage 帧，
        // 不能与不要求 usage 的请求共用同一缓存键（仅 true 参与，保持旧键兼容）。
        if (request.includeUsage()) {
            body.put("streamOptions", Map.of("includeUsage", Boolean.TRUE));
        }
        putIfNotNull(body, "maxTokens", request.maxTokens());
        putIfNotNull(body, "temperature", request.temperature());
        putIfNotNull(body, "topP", request.topP());
        putIfNotNull(body, "topK", request.topK());
        putIfNotNull(body, "frequencyPenalty", request.frequencyPenalty());
        putIfNotNull(body, "presencePenalty", request.presencePenalty());
        putIfNotNull(body, "n", request.n());
        putIfNotNull(body, "stop", request.stop());
        putChatOptions(body, request);
        return body;
    }

    /**
     * 规范化 embedding 请求体.
     */
    private static Map<String, Object> normalizeEmbedding(final Object requestDto) {
        if (!(requestDto instanceof EmbeddingDTO.Request request)) {
            return null;
        }
        // cacheSalt 非空 → 显式绕过缓存
        if (request.cacheSalt() != null && !request.cacheSalt().isBlank()) {
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        putIfNotNull(body, "input", request.input());
        putIfNotNull(body, "encodingFormat", request.encodingFormat());
        putIfNotNull(body, "dimensions", request.dimensions());
        return body;
    }

    /**
     * 规范化 rerank 请求体.
     */
    private static Map<String, Object> normalizeRerank(final Object requestDto) {
        if (!(requestDto instanceof RerankDTO.Request request)) {
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        putIfNotNull(body, "query", request.query());
        putIfNotNull(body, "documents", request.documents());
        putIfNotNull(body, "topN", request.topN());
        putIfNotNull(body, "returnDocuments", request.returnDocuments());
        return body;
    }

    /**
     * chat options 白名单：除元数据字段外的全部 options 入键（非空才参与）.
     */
    private static void putChatOptions(final Map<String, Object> body, final ChatDTO.Request request) {
        putIfNotNull(body, "seed", request.seed());
        putIfNotNull(body, "logprobs", request.logprobs());
        putIfNotNull(body, "topLogprobs", request.topLogprobs());
        putIfNotNull(body, "useBeamSearch", request.useBeamSearch());
        putIfNotNull(body, "minP", request.minP());
        putIfNotNull(body, "repetitionPenalty", request.repetitionPenalty());
        putIfNotNull(body, "lengthPenalty", request.lengthPenalty());
        // #722: 这两个参数直接改变输出（stop 串是否保留、EOS 是否提前截断），必须入键
        putIfNotNull(body, "includeStopStrInOutput", request.includeStopStrInOutput());
        putIfNotNull(body, "ignoreEos", request.ignoreEos());
        putIfNotNull(body, "minTokens", request.minTokens());
        putIfNotNull(body, "skipSpecialTokens", request.skipSpecialTokens());
        putIfNotNull(body, "spacesBetweenSpecialTokens", request.spacesBetweenSpecialTokens());
        putIfNotNull(body, "truncatePromptTokens", request.truncatePromptTokens());
        putIfNotNull(body, "echo", request.echo());
        putIfNotNull(body, "addGenerationPrompt", request.addGenerationPrompt());
        putIfNotNull(body, "continueFinalMessage", request.continueFinalMessage());
        putIfNotNull(body, "addSpecialTokens", request.addSpecialTokens());
        putIfNotNull(body, "documents", request.documents());
        putIfNotNull(body, "chatTemplate", request.chatTemplate());
        putIfNotNull(body, "chatTemplateKwargs", request.chatTemplateKwargs());
        putIfNotNull(body, "structuredOutputs", request.structuredOutputs());
        putIfNotNull(body, "returnTokensAsTokenIds", request.returnTokensAsTokenIds());
        putIfNotNull(body, "returnTokenIds", request.returnTokenIds());
        putIfNotNull(body, "repetitionDetection", request.repetitionDetection());
        putIfNotNull(body, "repeatPenalty", request.repeatPenalty());
        putIfNotNull(body, "numKeep", request.numKeep());
        putIfNotNull(body, "tfsZ", request.tfsZ());
        putIfNotNull(body, "typicalP", request.typicalP());
        putIfNotNull(body, "repeatLastN", request.repeatLastN());
        putIfNotNull(body, "penalizeNewline", request.penalizeNewline());
        // v3.1 PR-5: Anthropic 入口的工具调用透传字段（其余入口恒为 null → 键不变）
        putIfNotNull(body, "tools", request.tools());
        putIfNotNull(body, "toolChoice", request.toolChoice());
        putIfNotNull(body, "wireMessages", request.wireMessages());
    }

    /**
     * 规范化消息列表（逐条 role/content/name，null 剔除、字符串 trim、列表保序）.
     */
    private static List<Map<String, Object>> normalizeMessages(final List<ChatDTO.Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> normalized = new ArrayList<>(messages.size());
        for (ChatDTO.Message message : messages) {
            if (message == null) {
                continue;
            }
            String role = trimToNull(message.role());
            String content = trimToNull(message.content());
            String name = trimToNull(message.name());
            if (role == null && content == null && name == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            putIfNotNull(item, "role", role);
            putIfNotNull(item, "content", content);
            putIfNotNull(item, "name", name);
            normalized.add(item);
        }
        return normalized.isEmpty() ? null : normalized;
    }

    /**
     * 提取 user 段（chat/embedding；仅非空入键，空则退化为 apiKey 粒度）.
     */
    /**
     * 归一隔离粒度：{@code null}/空白/未知值一律回落到 {@link #ISOLATION_OPTIONAL}。
     *
     * <p>缓存处于请求热路径，写错的隔离档位不应该让请求失败；用 debug 之外的级别也不合适
     * （每个请求都会走），因此静默回落 —— 配置正确性由绑定守卫测试兜住。</p>
     */
    static String normalizeIsolation(final String isolation) {
        if (isolation == null || isolation.isBlank()) {
            return ISOLATION_OPTIONAL;
        }
        final String normalized = isolation.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case ISOLATION_OFF, ISOLATION_STRICT -> normalized;
            default -> ISOLATION_OPTIONAL;
        };
    }

    private static String extractUser(final Object requestDto) {
        if (requestDto instanceof ChatDTO.Request request) {
            return request.user();
        }
        if (requestDto instanceof EmbeddingDTO.Request request) {
            return request.user();
        }
        return null;
    }

    /**
     * 提取 model 段.
     */
    private static String extractModel(final Object requestDto) {
        if (requestDto instanceof ChatDTO.Request request) {
            return request.model();
        }
        if (requestDto instanceof EmbeddingDTO.Request request) {
            return request.model();
        }
        if (requestDto instanceof RerankDTO.Request request) {
            return request.model();
        }
        return null;
    }

    /**
     * 稳定序列化为 canonical JSON（null 剔除、字符串 trim、嵌套 Map 字典序、列表保序）.
     */
    private static String canonicalJson(final Map<String, Object> body) {
        try {
            return OBJECT_MAPPER.writeValueAsString(canonicalize(body));
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to canonicalize response cache request body", e);
        }
    }

    /**
     * 递归规范化：Map 键排序（TreeMap）、字符串 trim、null/空剔除、列表保序.
     */
    private static Object canonicalize(final Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object normalized = canonicalize(entry.getValue());
                if (normalized != null) {
                    sorted.put(String.valueOf(entry.getKey()), normalized);
                }
            }
            return sorted.isEmpty() ? null : sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> normalized = new ArrayList<>(list.size());
            for (Object item : list) {
                Object itemValue = canonicalize(item);
                if (itemValue != null) {
                    normalized.add(itemValue);
                }
            }
            return normalized.isEmpty() ? null : normalized;
        }
        if (value instanceof String text) {
            return trimToNull(text);
        }
        return value;
    }

    /**
     * 计算 SHA-256 十六进制.
     */
    private static String sha256Hex(final String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance(SHA_256);
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    /**
     * 非 null 且 trim 后非空才放入 Map.
     */
    private static void putIfNotNull(final Map<String, Object> map, final String key, final Object value) {
        if (value instanceof String text) {
            String trimmed = trimToNull(text);
            if (trimmed != null) {
                map.put(key, trimmed);
            }
        } else if (value != null) {
            map.put(key, value);
        }
    }

    /**
     * 字符串空白归一：trim 后为空返回 null.
     */
    private static String trimToNull(final String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
