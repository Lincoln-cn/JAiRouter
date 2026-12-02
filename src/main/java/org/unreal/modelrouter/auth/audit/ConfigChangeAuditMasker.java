package org.unreal.modelrouter.auth.audit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 配置变更审计落库前的敏感值脱敏（issue #1343）。
 *
 * <p>审计记录要把「改动前后的值」写进 {@code config_change_audit_log}，而配置树里
 * 带着上游凭证（实例的 {@code headers} 里是 {@code Authorization} / {@code x-api-key}）。
 * 凭证原文落库等于把密钥复制进第二张表 —— 审计表的读权限比实例读面更宽。
 * 因此**先脱敏、再落库**，且脱敏发生在序列化之前，任何分支都不产出原文。</p>
 *
 * <p>三条脱敏规则：</p>
 * <ol>
 *   <li><b>键名命中即打码</b>：键名按 camelCase 与分隔符拆词，任一词命中
 *       {@code password / passwd / pwd / secret / token / key / credential / apikey /
 *       authorization / auth} ⇒ 整个值替换为掩码（issue #1343 给定的键名规则，
 *       外加 {@code passwd} / {@code pwd} / {@code authorization} 三个保守扩展）。
 *       拆词而非子串匹配：{@code monkey} 不会被当成 {@code key}，{@code configKey}
 *       会被打码（保守取向：宁可多脱一个业务标签，不落一条凭证）。</li>
 *   <li><b>连接串里的口令打码</b>：{@code scheme://user:pass@host} 的 {@code pass} 与
 *       {@code ?password=xxx} / {@code &token=xxx} 查询参数里的值，即便键名不敏感
 *       （例如 {@code url} 这个键）也一并打码。</li>
 *   <li><b>掩码形态</b>：值长度 ≥ {@value #MIN_LENGTH_FOR_TAIL} 时保留前 2 后 2
 *       （{@code ab***yz}），更短则纯 {@code ***} —— 短值保留首尾几乎等于泄漏全长。
 *       门槛沿用 {@code SensitiveHeaderMasker#MIN_LENGTH_FOR_TAIL}（issue #1053）。</li>
 * </ol>
 *
 * <p>递归覆盖 {@code Map} 与 {@code List}（配置树是 {@code instances -> [ {...} ]} 形态）。
 * 只在<b>副本</b>上脱敏：入参不被修改，业务写入仍保存原文。</p>
 */
public final class ConfigChangeAuditMasker {

    /** 掩码主体。 */
    private static final String MASK = "***";

    /** 截断标记（{@code old_value} / {@code new_value} 只有 varchar(255)，见 #1343 回报）。 */
    private static final String TRUNCATION_MARK = "...[TRUNCATED]";

    /** 保留首尾的最小值长度，短于它一律整值打码。 */
    private static final int MIN_LENGTH_FOR_TAIL = 12;

    /** 敏感词（拆词后整词比较，小写）。 */
    private static final List<String> SENSITIVE_WORDS = List.of(
            "password", "passwd", "pwd", "secret", "token", "key",
            "credential", "credentials", "apikey", "authorization", "auth");

    /** 连接串里的用户口令：{@code ://user:pass@}。 */
    private static final Pattern URI_CREDENTIAL = Pattern.compile("(://[^/:\\s@]+:)([^@\\s/]+)(@)");

    /** 查询/属性串里的口令：{@code password=xxx}（分隔符 & ; , 空白 或结尾）。 */
    private static final Pattern PARAM_CREDENTIAL = Pattern.compile(
            "(?i)((?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|credential)=)([^&;\\s\"']*)");

    private ConfigChangeAuditMasker() {
    }

    /**
     * 递归脱敏一棵配置树（issue #1343）。
     *
     * @param value 配置值（通常是 {@code ServiceConfiguration#toMap()} 的产物）
     * @return 脱敏后的副本；入参为 null 时返回 null
     */
    public static Map<String, Object> mask(final Map<String, Object> value) {
        if (value == null) {
            return null;
        }
        Map<String, Object> masked = new LinkedHashMap<>(value.size());
        value.forEach((key, item) -> {
            String name = key == null ? "" : key;
            masked.put(key, maskSensitive(name, item));
        });
        return masked;
    }

    /**
     * issue #1343 点名的 {@code maskSensitive(key, value)}：键名敏感则打码，
     * 否则按节点类型递归（Map / List）或对字符串做连接串口令清洗。
     */
    public static Object maskSensitive(final String key, final Object value) {
        if (value == null) {
            return null;
        }
        if (isSensitiveKey(key)) {
            return maskDeep(value);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> masked = new LinkedHashMap<>(map.size());
            map.forEach((childKey, childValue) -> {
                String name = childKey == null ? "" : String.valueOf(childKey);
                masked.put(name, maskSensitive(name, childValue));
            });
            return masked;
        }
        if (value instanceof List<?> list) {
            List<Object> masked = new ArrayList<>(list.size());
            for (Object item : list) {
                masked.add(item instanceof Map<?, ?> || item instanceof List<?>
                        ? maskSensitive(key, item)
                        : maskText(String.valueOf(item)));
            }
            return masked;
        }
        return value instanceof String text ? maskText(text) : value;
    }

    /**
     * 键名是否属于「值不能明文落审计表」的那一类。
     *
     * <p>拆词后整词比较：{@code api_key} / {@code apiKey} / {@code X-Api-Key} 都拆出
     * {@code api} + {@code key} ⇒ 命中；{@code monkey} / {@code keyboardLayout} 不命中。
     * 复数形态同样命中（{@code tokens} / {@code keys} / {@code secrets}），
     * 否则 {@code tokens: {read: …}} 这类凭证结构会明文落库。</p>
     */
    public static boolean isSensitiveKey(final String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        for (String word : splitWords(key)) {
            if (SENSITIVE_WORDS.contains(word)) {
                return true;
            }
            // 复数命中：tokens / keys / secrets / passwords ⇒ token / key / secret / password
            if (word.length() > 1 && word.endsWith("s") && SENSITIVE_WORDS.contains(word.substring(0, word.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 字符串值的兜底清洗：连接串与查询参数里的口令打码（{@code url} / {@code dsn}
     * 这类键名不敏感的字段同样可能带口令）。
     */
    public static String maskText(final String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String masked = URI_CREDENTIAL.matcher(text).replaceAll("$1" + MASK + "$3");
        return PARAM_CREDENTIAL.matcher(masked).replaceAll("$1" + MASK);
    }

    /**
     * 把序列化结果压进 {@code old_value} / {@code new_value} 的 varchar(255) 列。
     *
     * <p>表列宽度见 {@code db/migration/postgres/V1__baseline.sql} 的
     * {@code config_change_audit_log}；按 issue #1343 的约束**不改表结构**，超长即截断
     * 并保留截断标记，调用方不必再判长度。</p>
     */
    public static String fitToColumn(final String json) {
        return truncate(json, 255);
    }

    /** 截断到指定长度，尾部保留 {@value #TRUNCATION_MARK}；不超长则原样返回。 */
    static String truncate(final String json, final int maxLength) {
        if (json == null || json.length() <= maxLength) {
            return json;
        }
        return json.substring(0, Math.max(0, maxLength - TRUNCATION_MARK.length())) + TRUNCATION_MARK;
    }

    // ==================== 内部实现 ====================

    /**
     * 键名已命中敏感词：保留结构、抹掉每个叶子（{@code tokens: {read: "***", write: "***"}}
     * 比整段 toString 更有审计价值），但**不再看子键名** —— 敏感节点下的任何值都不落原文。
     */
    private static Object maskDeep(final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> masked = new LinkedHashMap<>(map.size());
            map.forEach((childKey, childValue) ->
                    masked.put(childKey == null ? "" : String.valueOf(childKey), maskDeep(childValue)));
            return masked;
        }
        if (value instanceof List<?> list) {
            List<Object> masked = new ArrayList<>(list.size());
            for (Object item : list) {
                masked.add(maskDeep(item));
            }
            return masked;
        }
        return maskString(String.valueOf(value));
    }

    private static String maskString(final String raw) {
        if (raw == null || raw.isEmpty()) {
            return MASK;
        }
        if (raw.length() < MIN_LENGTH_FOR_TAIL) {
            return MASK;
        }
        return raw.substring(0, 2) + MASK + raw.substring(raw.length() - 2);
    }

    /**
     * 拆词：驼峰边界 + 非字母数字分隔符，统一小写。
     *
     * <p>{@code X-Api-Key} → {@code [x, api, key]}；{@code API_KEY} → {@code [api, key]}；
     * {@code apiKey} → {@code [api, key]}。</p>
     */
    private static List<String> splitWords(final String key) {
        String[] parts = key.split("[^A-Za-z0-9]+");
        List<String> words = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            // 驼峰拆分：小写字母/数字与大写字母的边界，以及连续大写串的末位（HTTPApi → HTTP, Api）
            String[] camelParts = part.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
            for (String camel : camelParts) {
                if (!camel.isEmpty()) {
                    words.add(camel.toLowerCase(Locale.ROOT));
                }
            }
        }
        return words;
    }
}
