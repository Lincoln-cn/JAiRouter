package org.unreal.modelrouter.monitor.tracing.sanitization;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.sanitization.SanitizationService;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 追踪数据脱敏服务
 *
 * 专门处理分布式追踪系统中的敏感数据脱敏，包括：
 * - Span属性的敏感数据脱敏
 * - Span事件中的敏感数据脱敏
 * - 追踪上下文中的敏感信息处理
 * - 追踪特定的脱敏规则管理
 * - 脱敏操作的审计记录
 *
 * <p>配置消费（issue #2139）：</p>
 * <ul>
 *   <li>{@code security.sanitization.enabled}：总开关；</li>
 *   <li>{@code security.sanitization.inherit-global-rules}：true 时委托 {@link SanitizationService#sanitizeForStorage}
 *       应用全局脱敏规则；false 时只做本地固定掩码，不调用全局规则；</li>
 *   <li>{@code security.sanitization.additional-patterns}：正则表达式列表，同时匹配属性/字段名与字符串值，
 *       命中即视为敏感并脱敏；</li>
 *   <li>{@code security.sanitization.sensitive-attributes}：显式的敏感属性名（大小写不敏感的完整匹配）。</li>
 * </ul>
 *
 * @author JAiRouter Team
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TracingSanitizationService {

    private static final String LOCAL_MASK = "***";

    private final SanitizationService sanitizationService;
    private final TracingConfiguration tracingConfiguration;
    private final @Lazy StructuredLogger structuredLogger;

    // 追踪特定的敏感字段集合
    private final Set<String> tracingSensitiveFields = ConcurrentHashMap.newKeySet();

    // 显式配置的敏感属性名（小写）
    private final Set<String> configuredSensitiveAttributes = ConcurrentHashMap.newKeySet();

    // 配置的附加敏感模式（正则）
    private final List<Pattern> additionalPatterns = new ArrayList<>();

    // 追踪敏感属性键的模式
    private static final String[] SENSITIVE_ATTRIBUTE_PATTERNS = {
        "user.id", "user.email", "user.name", "user.phone",
        "auth.token", "auth.key", "auth.credential",
        "request.body", "response.body", "sql.query",
        "db.statement", "http.request.header.authorization",
        "http.request.header.cookie", "error.stack_trace"
    };

    /**
     * 初始化追踪脱敏服务（issue #2139：用 @PostConstruct 保证 Spring 创建后自动加载配置）
     */
    @PostConstruct
    public synchronized void initialize() {
        log.info("初始化追踪数据脱敏服务");

        // 加载默认的追踪敏感字段
        loadDefaultTracingSensitiveFields();

        // 加载配置中的追踪脱敏规则
        loadTracingSanitizationRules();

        log.info("追踪数据脱敏服务初始化完成，敏感字段数量: {}, 敏感属性数量: {}, 附加模式数量: {}",
                tracingSensitiveFields.size(), configuredSensitiveAttributes.size(), additionalPatterns.size());
    }

    /**
     * 脱敏Span属性
     *
     * @param attributes 原始属性
     * @param context 追踪上下文
     * @return 脱敏后的属性
     */
    public Mono<Attributes> sanitizeSpanAttributes(final Attributes attributes, final TracingContext context) {
        if (!isTracingSanitizationEnabled() || attributes == null || attributes.isEmpty()) {
            return Mono.just(attributes == null ? Attributes.empty() : attributes);
        }

        List<Map.Entry<AttributeKey<?>, Object>> entries = new ArrayList<>();
        attributes.forEach((attributeKey, attributeValue) ->
                entries.add(new AbstractMap.SimpleEntry<>(attributeKey, attributeValue)));

        return Flux.fromIterable(entries)
                .concatMap(entry -> sanitizeAttributeEntry(entry, context))
                .collectList()
                .map(sanitizedEntries -> {
                    AttributesBuilder builder = Attributes.builder();
                    for (Map.Entry<AttributeKey<?>, Object> entry : sanitizedEntries) {
                        putAttributeSafely(builder, entry.getKey(), entry.getValue());
                    }
                    return builder.build();
                });
    }

    private Mono<Map.Entry<AttributeKey<?>, Object>> sanitizeAttributeEntry(
            final Map.Entry<AttributeKey<?>, Object> entry, final TracingContext context) {
        AttributeKey<?> key = entry.getKey();
        Object value = entry.getValue();
        if (value instanceof String stringValue && isSensitiveAttribute(key, stringValue)) {
            return sanitizeValue(stringValue, context, "span_attribute", key.getKey())
                    .map(sanitized -> new AbstractMap.SimpleEntry<>(key, (Object) sanitized));
        }
        return Mono.just(new AbstractMap.SimpleEntry<>(key, value));
    }

    /**
     * 脱敏Span事件属性
     *
     * @param eventName 事件名称
     * @param eventAttributes 事件属性
     * @param context 追踪上下文
     * @return 脱敏后的事件属性
     */
    public Mono<Map<String, Object>> sanitizeEventAttributes(final String eventName,
                                                           final Map<String, Object> eventAttributes,
                                                           final TracingContext context) {
        if (!isTracingSanitizationEnabled() || eventAttributes == null || eventAttributes.isEmpty()) {
            return Mono.just(eventAttributes == null ? Map.of() : eventAttributes);
        }

        List<Map.Entry<String, Object>> entries = new ArrayList<>(eventAttributes.entrySet());
        return Flux.fromIterable(entries)
                .concatMap(entry -> {
                    String key = entry.getKey();
                    Object value = entry.getValue();
                    if (value instanceof String stringValue
                            && (isSensitiveEventAttribute(key) || matchesAdditionalPattern(stringValue))) {
                        return sanitizeValue(stringValue, context, "event_attribute", key)
                                .map(sanitized -> new AbstractMap.SimpleEntry<>(key, (Object) sanitized));
                    }
                    return Mono.just(new AbstractMap.SimpleEntry<>(key, value));
                })
                .collectList()
                .map(sanitizedEntries -> {
                    Map<String, Object> sanitizedAttributes = new HashMap<>();
                    for (Map.Entry<String, Object> entry : sanitizedEntries) {
                        sanitizedAttributes.put(entry.getKey(), entry.getValue());
                    }
                    return sanitizedAttributes;
                });
    }

    /**
     * 脱敏结构化日志数据
     *
     * @param logData 日志数据
     * @param context 追踪上下文
     * @return 脱敏后的日志数据
     */
    public Mono<Map<String, Object>> sanitizeLogData(final Map<String, Object> logData, final TracingContext context) {
        if (!isTracingSanitizationEnabled() || logData == null || logData.isEmpty()) {
            return Mono.just(logData == null ? Map.of() : logData);
        }

        return sanitizeMapRecursively(logData, context);
    }

    /**
     * 递归脱敏Map数据（返回的 Mono 只有所有异步脱敏都完成后才发出结果）
     */
    @SuppressWarnings("unchecked")
    private Mono<Map<String, Object>> sanitizeMapRecursively(
            final Map<String, Object> data, final TracingContext context) {
        List<Map.Entry<String, Object>> entries = new ArrayList<>(data.entrySet());
        return Flux.fromIterable(entries)
                .concatMap(entry -> {
                    String key = entry.getKey();
                    Object value = entry.getValue();

                    if (value instanceof String stringValue
                            && (isSensitiveLogField(key) || matchesAdditionalPattern(stringValue))) {
                        return sanitizeValue(stringValue, context, "log_field", key)
                                .map(sanitized -> new AbstractMap.SimpleEntry<>(key, (Object) sanitized));
                    } else if (value instanceof Map) {
                        return sanitizeMapRecursively((Map<String, Object>) value, context)
                                .map(sanitized -> new AbstractMap.SimpleEntry<>(key, (Object) sanitized));
                    }
                    return Mono.just(new AbstractMap.SimpleEntry<>(key, value));
                })
                .collectList()
                .map(sanitizedEntries -> {
                    Map<String, Object> sanitizedData = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> entry : sanitizedEntries) {
                        sanitizedData.put(entry.getKey(), entry.getValue());
                    }
                    return sanitizedData;
                });
    }

    /**
     * 对单个敏感字符串脱敏。
     *
     * <p>{@code inherit-global-rules=true} 时调用全局脱敏服务；若全局规则未把该值改写（例如没有任何全局规则命中），
     * 兜底为固定掩码，保证被判定为敏感的字段不会以原值输出。全局脱敏失败时降级为固定掩码，
     * 不向上游传播异常，也不返回原值。</p>
     */
    private Mono<String> sanitizeValue(final String value, final TracingContext context,
                                       final String dataType, final String fieldName) {
        if (!inheritsGlobalRules()) {
            recordSanitizationAudit(dataType, fieldName, "mask", context);
            return Mono.just(LOCAL_MASK);
        }
        return sanitizationService.sanitizeForStorage(value, "text/plain")
                .map(sanitized -> {
                    String result = (sanitized == null || sanitized.equals(value)) ? LOCAL_MASK : sanitized;
                    recordSanitizationAudit(dataType, fieldName, "mask", context);
                    return result;
                })
                .onErrorResume(error -> {
                    log.debug("全局脱敏服务调用失败，对字段使用固定掩码: {}", fieldName, error);
                    recordSanitizationAudit(dataType, fieldName, "mask", context);
                    return Mono.just(LOCAL_MASK);
                });
    }

    /**
     * 安全地放置属性到AttributesBuilder中，处理泛型类型问题
     */
    @SuppressWarnings("unchecked")
    private void putAttributeSafely(final AttributesBuilder builder, final AttributeKey<?> key, final Object value) {
        try {
            // 根据值的类型创建对应的AttributeKey并放置值
            if (value instanceof String) {
                builder.put(AttributeKey.stringKey(key.getKey()), (String) value);
            } else if (value instanceof Long) {
                builder.put(AttributeKey.longKey(key.getKey()), (Long) value);
            } else if (value instanceof Integer) {
                builder.put(AttributeKey.longKey(key.getKey()), ((Integer) value).longValue());
            } else if (value instanceof Double) {
                builder.put(AttributeKey.doubleKey(key.getKey()), (Double) value);
            } else if (value instanceof Float) {
                builder.put(AttributeKey.doubleKey(key.getKey()), ((Float) value).doubleValue());
            } else if (value instanceof Boolean) {
                builder.put(AttributeKey.booleanKey(key.getKey()), (Boolean) value);
            } else {
                // 如果类型不匹配，转换为String类型
                builder.put(AttributeKey.stringKey(key.getKey()), String.valueOf(value));
            }
        } catch (Exception e) {
            log.debug("放置属性失败: {}, 使用默认值", key.getKey(), e);
            builder.put(AttributeKey.stringKey(key.getKey()), String.valueOf(value));
        }
    }

    /**
     * 检查是否为敏感属性
     */
    private boolean isSensitiveAttribute(final AttributeKey<?> attributeKey, final String value) {
        String key = attributeKey.getKey().toLowerCase();

        // 显式配置的敏感属性名
        if (configuredSensitiveAttributes.contains(key)) {
            return true;
        }

        // 检查是否匹配预定义的敏感属性模式
        for (String pattern : SENSITIVE_ATTRIBUTE_PATTERNS) {
            if (key.contains(pattern.toLowerCase())) {
                return true;
            }
        }

        // 检查配置中的敏感字段
        if (tracingSensitiveFields.stream().anyMatch(field -> key.contains(field.toLowerCase()))) {
            return true;
        }

        // 附加模式（同时匹配键名与字符串值）
        return matchesAdditionalPattern(key) || matchesAdditionalPattern(value);
    }

    /**
     * 检查是否为敏感事件属性
     */
    private boolean isSensitiveEventAttribute(final String key) {
        String lowerKey = key.toLowerCase();
        return lowerKey.contains("password")
               || lowerKey.contains("token")
               || lowerKey.contains("secret")
               || lowerKey.contains("credential")
               || lowerKey.contains("authorization")
               || tracingSensitiveFields.contains(lowerKey)
               || configuredSensitiveAttributes.contains(lowerKey)
               || matchesAdditionalPattern(lowerKey);
    }

    /**
     * 检查是否为敏感日志字段
     */
    private boolean isSensitiveLogField(final String key) {
        String lowerKey = key.toLowerCase();
        return lowerKey.contains("password")
               || lowerKey.contains("token")
               || lowerKey.contains("secret")
               || lowerKey.contains("email")
               || lowerKey.contains("phone")
               || lowerKey.contains("id_card")
               || tracingSensitiveFields.contains(lowerKey)
               || configuredSensitiveAttributes.contains(lowerKey)
               || matchesAdditionalPattern(lowerKey);
    }

    /**
     * 检查值是否命中配置的附加敏感模式
     */
    private boolean matchesAdditionalPattern(final String value) {
        if (value == null || value.isEmpty() || additionalPatterns.isEmpty()) {
            return false;
        }
        for (Pattern pattern : additionalPatterns) {
            if (pattern.matcher(value).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 记录脱敏操作审计日志
     */
    private void recordSanitizationAudit(
            final String dataType, final String fieldName,
            final String action, final TracingContext context) {
        try {
            structuredLogger.logSanitization(
                String.format("%s.%s", dataType, fieldName),
                action,
                "tracing-sanitization",
                context
            );
        } catch (Exception e) {
            log.debug("记录脱敏审计日志失败", e);
        }
    }

    /**
     * 检查是否启用追踪脱敏
     */
    private boolean isTracingSanitizationEnabled() {
        return sanitizationConfig() != null && sanitizationConfig().isEnabled();
    }

    /**
     * 是否继承全局脱敏规则（issue #2139）
     */
    private boolean inheritsGlobalRules() {
        return sanitizationConfig() != null && sanitizationConfig().isInheritGlobalRules();
    }

    private org.unreal.modelrouter.monitor.tracing.config.TracingSecurityConfig.SanitizationConfig sanitizationConfig() {
        if (tracingConfiguration.getSecurity() == null) {
            return null;
        }
        return tracingConfiguration.getSecurity().getSanitization();
    }

    /**
     * 加载默认的追踪敏感字段
     */
    private void loadDefaultTracingSensitiveFields() {
        Set<String> configuredFields = tracingConfiguration.getLogging() == null
                ? null : tracingConfiguration.getLogging().getSensitiveFields();
        if (configuredFields != null) {
            for (String field : configuredFields) {
                if (field != null && !field.isBlank()) {
                    tracingSensitiveFields.add(field.toLowerCase());
                }
            }
        }

        // 添加追踪特定的敏感字段
        tracingSensitiveFields.add("user_id");
        tracingSensitiveFields.add("email");
        tracingSensitiveFields.add("phone");
        tracingSensitiveFields.add("token");
        tracingSensitiveFields.add("password");
        tracingSensitiveFields.add("secret");
        tracingSensitiveFields.add("credential");
        tracingSensitiveFields.add("authorization");
    }

    /**
     * 加载追踪脱敏规则（issue #2139：additional-patterns 与 sensitive-attributes 真正生效）
     */
    private void loadTracingSanitizationRules() {
        configuredSensitiveAttributes.clear();
        additionalPatterns.clear();

        var sanitization = sanitizationConfig();
        if (sanitization == null) {
            return;
        }
        List<String> attributes = sanitization.getSensitiveAttributes();
        if (attributes != null) {
            for (String attribute : attributes) {
                if (attribute != null && !attribute.isBlank()) {
                    configuredSensitiveAttributes.add(attribute.toLowerCase());
                }
            }
        }
        List<String> patterns = sanitization.getAdditionalPatterns();
        if (patterns != null) {
            for (String pattern : patterns) {
                if (pattern == null || pattern.isEmpty()) {
                    continue;
                }
                try {
                    additionalPatterns.add(Pattern.compile(pattern, Pattern.CASE_INSENSITIVE));
                } catch (RuntimeException e) {
                    log.warn("忽略无效的追踪脱敏附加模式: {} ({})", pattern, e.getMessage());
                }
            }
        }
    }

    /**
     * 添加追踪敏感字段
     *
     * @param field 敏感字段名称
     */
    public void addTracingSensitiveField(final String field) {
        if (field == null) {
            return;
        }
        tracingSensitiveFields.add(field.toLowerCase());
        log.debug("添加追踪敏感字段: {}", field);
    }

    /**
     * 移除追踪敏感字段
     *
     * @param field 敏感字段名称
     */
    public void removeTracingSensitiveField(final String field) {
        if (field == null) {
            return;
        }
        tracingSensitiveFields.remove(field.toLowerCase());
        log.debug("移除追踪敏感字段: {}", field);
    }

    /**
     * 获取当前追踪敏感字段列表
     *
     * @return 敏感字段集合
     */
    public Set<String> getTracingSensitiveFields() {
        return Set.copyOf(tracingSensitiveFields);
    }
}
