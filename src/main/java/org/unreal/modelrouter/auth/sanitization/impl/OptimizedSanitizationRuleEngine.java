package org.unreal.modelrouter.auth.sanitization.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.SanitizationException;
import org.unreal.modelrouter.common.util.SafeRegexValidator;
import org.unreal.modelrouter.auth.sanitization.SanitizationRuleEngine;
import org.unreal.modelrouter.auth.sanitization.SensitiveWordPatterns;
import org.unreal.modelrouter.auth.security.model.RuleType;
import org.unreal.modelrouter.auth.security.model.SanitizationRule;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

/**
 * 优化的脱敏规则引擎实现
 * 提供高性能的脱敏处理，包括：
 * 1. 编译后正则表达式的缓存
 * 2. 脱敏规则的优先级排序
 * 3. 大文件的流式脱敏处理
 * 4. 并行处理支持
 */
@Slf4j
@Component
@Primary
@ConditionalOnProperty(name = "jairouter.security.sanitization.optimized", havingValue = "true", matchIfMissing = true)
public class OptimizedSanitizationRuleEngine implements SanitizationRuleEngine {
    
    /**
     * 编译后的正则表达式缓存
     */
    private final Map<String, CompiledRule> compiledRules = new ConcurrentHashMap<>();
    
    /**
     * 规则匹配统计
     */
    private final Map<String, Long> ruleMatchCounts = new ConcurrentHashMap<>();
    
    /**
     * 按内容类型分组的规则缓存
     */
    private final Map<String, List<CompiledRule>> rulesByContentType = new ConcurrentHashMap<>();
    
    /**
     * 大文件处理的阈值（字节）
     */
    private static final int LARGE_CONTENT_THRESHOLD = 1024 * 1024; // 1MB
    
    /**
     * 流式处理的缓冲区大小
     */
    /** 大内容走单遍全文脱敏的次数（issue #1291：超阈值不再静默跳过/漏匹配）。 */
    private final AtomicLong largeContentCount = new AtomicLong(0);
    
    /**
     * 默认掩码字符
     */
    private static final String DEFAULT_MASK_CHAR = "*";
    
    /**
     * 默认哈希算法
     */
    private static final String DEFAULT_HASH_ALGORITHM = "SHA-256";
    
    @Override
    public Mono<String> applySanitizationRules(final String content,
                                                 final List<SanitizationRule> rules,
                                                 final String contentType) {
        if (content == null || content.isEmpty()) {
            return Mono.justOrEmpty(content);
        }
        
        if (rules == null || rules.isEmpty()) {
            return Mono.just(content);
        }
        
        // 检查是否需要流式处理
        if (content.length() > LARGE_CONTENT_THRESHOLD) {
            return processLargeContentSinglePass(content, rules, contentType);
        }
        
        return processContentInMemory(content, rules, contentType);
    }

    @Override
    public Mono<String> applySanitizationRules(final String content,
                                                 final List<SanitizationRule> rules,
                                                 final String contentType,
                                                 final boolean preserveJsonStructure) {
        if (preserveJsonStructure && contentType != null && contentType.startsWith("application/json")) {
            return applySanitizationRulesJsonAware(content, rules, contentType);
        }
        return applySanitizationRules(content, rules, contentType);
    }

    /**
     * JSON 结构保护脱敏：仅对 JSON 字符串字面量内部应用规则，不破坏数值字面量和结构字符。
     */
    private Mono<String> applySanitizationRulesJsonAware(final String content,
                                                          final List<SanitizationRule> rules,
                                                          final String contentType) {
        if (content == null || content.isEmpty()) {
            return Mono.justOrEmpty(content);
        }
        if (rules == null || rules.isEmpty()) {
            return Mono.just(content);
        }

        return Mono.fromCallable(() -> {
            List<CompiledRule> applicableRules = getApplicableRules(rules, contentType);
            if (applicableRules.isEmpty()) {
                return content;
            }

            StringBuilder result = new StringBuilder(content.length());
            int i = 0;

            // 当前字符串值所属的键名（原样，比较时转小写）。JSON 键名本就不脱敏，
            // 这里复用同一处「键名 vs 值」判定顺带记下来，供 JsonKeyExemption 豁免使用。
            String currentKey = null;

            while (i < content.length()) {
                if (content.charAt(i) == '"') {
                    int j = i + 1;
                    while (j < content.length()) {
                        char c = content.charAt(j);
                        if (c == '\\') {
                            j += 2;
                        } else if (c == '"') {
                            break;
                        } else {
                            j++;
                        }
                    }

                    String stringValue = content.substring(i + 1, j);

                    int afterQuote = j + 1;
                    while (afterQuote < content.length()
                            && Character.isWhitespace(content.charAt(afterQuote))) {
                        afterQuote++;
                    }
                    boolean isKey = afterQuote < content.length()
                            && content.charAt(afterQuote) == ':';

                    if (isKey) {
                        currentKey = stringValue;
                        result.append(content, i, j + 1);
                    } else if (JsonKeyExemption.isExempt(currentKey)) {
                        // 键名豁免：原样拷贝（连转义序列也不动），不做任何规则替换（#561）
                        result.append(content, i, j + 1);
                    } else {
                        String masked = stringValue;
                        for (CompiledRule compiledRule : applicableRules) {
                            try {
                                masked = applyCompiledRule(masked, compiledRule);
                            } catch (Exception e) {
                                log.error("JSON字符串脱敏失败: ruleId={}, error={}",
                                        compiledRule.getRule().getRuleId(), e.getMessage(), e);
                            }
                        }
                        result.append('"').append(masked).append('"');
                    }
                    i = j + 1;
                } else {
                    int nextQuote = content.indexOf('"', i);
                    if (nextQuote == -1) {
                        result.append(content, i, content.length());
                        break;
                    }
                    result.append(content, i, nextQuote);
                    i = nextQuote;
                }
            }

            return result.toString();
        })
        .subscribeOn(Schedulers.boundedElastic())
        .onErrorMap(throwable -> new SanitizationException("JSON脱敏处理失败",
                throwable, ErrorCode.SANITIZATION_FAILED.code()));
    }
    
    /**
     * 内存中处理内容
     */
    private Mono<String> processContentInMemory(final String content,
                                                  final List<SanitizationRule> rules,
                                                  final String contentType) {
        return Mono.fromCallable(() -> {
            List<CompiledRule> applicableRules = getApplicableRules(rules, contentType);
            
            String sanitizedContent = content;
            for (CompiledRule compiledRule : applicableRules) {
                try {
                    sanitizedContent = applyCompiledRule(sanitizedContent, compiledRule);
                } catch (Exception e) {
                    log.error("应用脱敏规则失败: ruleId={}, error={}", 
                             compiledRule.getRule().getRuleId(), e.getMessage(), e);
                }
            }
            
            return sanitizedContent;
        })
        .subscribeOn(Schedulers.boundedElastic())
        .onErrorMap(throwable -> new SanitizationException("脱敏处理失败",
                throwable, ErrorCode.SANITIZATION_FAILED.code()));
    }
    
    /**
     * 超过 {@link #LARGE_CONTENT_THRESHOLD} 的大内容：改走<b>单遍全文</b>链式脱敏（issue #1291）.
     *
     * <p>旧实现按 8KB 分块逐块匹配，跨块边界的匹配（敏感词被切在两块之间）会漏掉。
     * 单遍全文与 {@link #processContentInMemory} 的链式替换语义完全一致、零行为差异；
     * 不采用「块间重叠窗口 + 合并」：无界正则（{@code *}、{@code +}、{@code {n,m}}）的
     * 可匹配长度无从界定窗口宽度，且区间收集会改变多规则链式替换语义。</p>
     *
     * <p>「不静默」：超过阈值时记 info 日志（含实际大小与阈值）并累计
     * {@link #largeContentCount}，供观测与测试断言。</p>
     */
    private Mono<String> processLargeContentSinglePass(final String content,
                                                       final List<SanitizationRule> rules,
                                                       final String contentType) {
        return Mono.fromCallable(() -> {
            List<CompiledRule> applicableRules = getApplicableRules(rules, contentType);
            
            if (applicableRules.isEmpty()) {
                return content;
            }
            
            largeContentCount.incrementAndGet();
            log.info("内容超过阈值，改走单遍全文脱敏: size={}, threshold={}",
                    content.length(), LARGE_CONTENT_THRESHOLD);
            
            String sanitizedContent = content;
            for (CompiledRule compiledRule : applicableRules) {
                try {
                    sanitizedContent = applyCompiledRule(sanitizedContent, compiledRule);
                } catch (RuntimeException e) {
                    // #1291：单遍全文路径只吞规则执行期的运行时异常（与分块路径行为一致），
                    // 不扩大到 Exception，保持质量守卫（#604）的收窄方向。
                    log.error("应用脱敏规则失败: ruleId={}, error={}",
                            compiledRule.rule.getRuleId(), e.getMessage(), e);
                }
            }
            return sanitizedContent;
        })
        .subscribeOn(Schedulers.boundedElastic())
        .onErrorMap(throwable -> new SanitizationException("脱敏处理失败",
                throwable, ErrorCode.SANITIZATION_FAILED.code()));
    }
    
    /**
     * 大内容单遍脱敏的触发次数（issue #1291 观测口径）.
     *
     * @return 累计次数
     */
    public long getLargeContentCount() {
        return largeContentCount.get();
    }
    
    /**
     * 获取适用的编译规则列表
     */
    private List<CompiledRule> getApplicableRules(final List<SanitizationRule> rules, final String contentType) {
        String cacheKey = contentType + ":" + rules.stream()
                .map(SanitizationRule::getRuleId)
                .sorted()
                .collect(Collectors.joining(","));
        
        return rulesByContentType.computeIfAbsent(cacheKey, k -> {
            return rules.stream()
                    .filter(SanitizationRule::isEnabled)
                    .filter(rule -> rule.isApplicableToContentType(contentType))
                    .sorted(Comparator.comparingInt(SanitizationRule::getPriority))
                    .map(this::getOrCompileRule)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
        });
    }
    
    /**
     * 获取或编译规则
     */
    private CompiledRule getOrCompileRule(final SanitizationRule rule) {
        return compiledRules.computeIfAbsent(rule.getRuleId(), k -> {
            if (isRegexType(rule)) {
                final String reason = SafeRegexValidator.validateUserPattern(rule.getPattern());
                if (reason != null) {
                    log.warn("跳过不安全的正则规则: ruleId={}, reason={}{}",
                            rule.getRuleId(), reason,
                            SafeRegexValidator.formatPatternForLog(rule.getPattern()));
                    return null;
                }
            }
            try {
                String pattern = buildPattern(rule);
                Pattern compiledPattern = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
                return new CompiledRule(rule, compiledPattern);
            } catch (PatternSyntaxException e) {
                log.error("编译正则表达式失败: ruleId={}, pattern={}, error={}", 
                         rule.getRuleId(), rule.getPattern(), e.getMessage());
                return null;
            }
        });
    }
    
    /**
     * 应用编译后的规则
     */
    private String applyCompiledRule(final String content, final CompiledRule compiledRule) {
        java.util.regex.Matcher matcher = compiledRule.getPattern().matcher(content);
        if (!matcher.find()) {
            return content;
        }
        
        // 记录匹配统计
        incrementMatchCount(compiledRule.getRule().getRuleId());
        
        // 根据策略进行替换
        return switch (compiledRule.getRule().getStrategy()) {
            case MASK -> applyMaskStrategy(content, matcher, compiledRule.getRule());
            case REPLACE -> applyReplaceStrategy(content, matcher, compiledRule.getRule());
            case REMOVE -> applyRemoveStrategy(content, matcher);
            case HASH -> applyHashStrategy(content, matcher);
        };
    }
    
    /**
     * 应用掩码策略
     */
    private String applyMaskStrategy(final String content,
                                      final java.util.regex.Matcher matcher,
                                      final SanitizationRule rule) {
        String maskChar = rule.getReplacementChar() != null ? rule.getReplacementChar() : DEFAULT_MASK_CHAR;
        
        StringBuffer result = new StringBuffer();
        matcher.reset();
        
        while (matcher.find()) {
            String matched = matcher.group();
            String masked = maskChar.repeat(matched.length());
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(masked));
        }
        matcher.appendTail(result);
        
        return result.toString();
    }
    
    /**
     * 应用替换策略
     */
    private String applyReplaceStrategy(final String content,
                                         final java.util.regex.Matcher matcher,
                                         final SanitizationRule rule) {
        String replacement = rule.getReplacementText() != null ? rule.getReplacementText() : "[REDACTED]";
        return matcher.replaceAll(java.util.regex.Matcher.quoteReplacement(replacement));
    }
    
    /**
     * 应用删除策略
     */
    private String applyRemoveStrategy(final String content, final java.util.regex.Matcher matcher) {
        return matcher.replaceAll("");
    }
    
    /**
     * 应用哈希策略
     */
    private String applyHashStrategy(final String content, final java.util.regex.Matcher matcher) {
        StringBuffer result = new StringBuffer();
        matcher.reset();
        
        while (matcher.find()) {
            String matched = matcher.group();
            String hashed = generateHash(matched);
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(hashed));
        }
        matcher.appendTail(result);
        
        return result.toString();
    }
    
    /**
     * 生成哈希值
     */
    private String generateHash(final String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance(DEFAULT_HASH_ALGORITHM);
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = String.format("%02x", b);
                hexString.append(hex);
            }
            
            // 返回前8位作为简短哈希
            return "[HASH:" + hexString.substring(0, 8).toUpperCase() + "]";
        } catch (NoSuchAlgorithmException e) {
            log.error("哈希算法不可用: {}", DEFAULT_HASH_ALGORITHM, e);
            return "[HASH:ERROR]";
        }
    }
    
    /**
     * 根据规则类型构建正则表达式模式
     */
    private String buildPattern(final SanitizationRule rule) {
        return switch (rule.getType()) {
            case SENSITIVE_WORD -> SensitiveWordPatterns.compile(rule.getPattern());
            case PII_PATTERN, CUSTOM_REGEX -> rule.getPattern();
        };
    }

    private static boolean isRegexType(final SanitizationRule rule) {
        return rule.getType() == RuleType.PII_PATTERN || rule.getType() == RuleType.CUSTOM_REGEX;
    }
    
    /**
     * 增加匹配计数
     */
    private void incrementMatchCount(final String ruleId) {
        ruleMatchCounts.merge(ruleId, 1L, Long::sum);
    }
    
    @Override
    public Mono<Boolean> validateRule(final SanitizationRule rule) {
        return Mono.fromCallable(() -> {
            if (rule == null) {
                return false;
            }
            
            if (rule.getRuleId() == null || rule.getRuleId().trim().isEmpty()) {
                return false;
            }
            
            if (rule.getPattern() == null || rule.getPattern().trim().isEmpty()) {
                return false;
            }
            
            if (rule.getStrategy() == null) {
                return false;
            }
            
            if (isRegexType(rule)) {
                final String reason = SafeRegexValidator.validateUserPattern(rule.getPattern());
                if (reason != null) {
                    log.warn("规则验证失败，正则不安全: ruleId={}, reason={}", rule.getRuleId(), reason);
                    return false;
                }
            }
            
            try {
                String pattern = buildPattern(rule);
                Pattern.compile(pattern);
                return true;
            } catch (PatternSyntaxException e) {
                log.warn("规则验证失败，正则表达式语法错误: ruleId={}, pattern={}, error={}", 
                        rule.getRuleId(), rule.getPattern(), e.getMessage());
                return false;
            }
        });
    }
    
    @Override
    public Mono<Void> compileRules(final List<SanitizationRule> rules) {
        return Flux.fromIterable(rules)
                .parallel()
                .runOn(Schedulers.parallel())
                .flatMap(rule -> Mono.justOrEmpty(compileRule(rule)))
                .sequential()
                .collectList()
                .doOnNext(compiledRulesList -> {
                    log.info("脱敏规则编译完成，成功编译 {} 个规则", compiledRulesList.size());
                    // 清除内容类型缓存，强制重新计算
                    rulesByContentType.clear();
                })
                .then();
    }
    
    /**
     * 编译单个规则
     */
    private CompiledRule compileRule(final SanitizationRule rule) {
        if (isRegexType(rule)) {
            final String reason = SafeRegexValidator.validateUserPattern(rule.getPattern());
            if (reason != null) {
                log.warn("跳过不安全的正则规则: ruleId={}, reason={}{}",
                        rule.getRuleId(), reason,
                        SafeRegexValidator.formatPatternForLog(rule.getPattern()));
                return null;
            }
        }
        try {
            String pattern = buildPattern(rule);
            Pattern compiledPattern = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
            CompiledRule compiledRule = new CompiledRule(rule, compiledPattern);
            compiledRules.put(rule.getRuleId(), compiledRule);
            return compiledRule;
        } catch (PatternSyntaxException e) {
            log.error("编译规则失败: ruleId={}, pattern={}, error={}", 
                     rule.getRuleId(), rule.getPattern(), e.getMessage());
            return null;
        }
    }
    
    @Override
    public Mono<Long> getRuleMatchCount(final String ruleId) {
        return Mono.fromCallable(() -> ruleMatchCounts.getOrDefault(ruleId, 0L));
    }
    
    /**
     * 批量处理多个内容
     */
    public Flux<String> applySanitizationRulesBatch(
            final List<String> contents,
            final List<SanitizationRule> rules,
            final String contentType) {
        return Flux.fromIterable(contents)
                .parallel()
                .runOn(Schedulers.parallel())
                .flatMap(content -> applySanitizationRules(content, rules, contentType))
                .sequential();
    }
    
    /**
     * 清除所有缓存
     */
    public void clearAllCaches() {
        compiledRules.clear();
        rulesByContentType.clear();
        ruleMatchCounts.clear();
        log.info("已清除所有脱敏规则缓存");
    }
    
    /**
     * 获取缓存统计信息
     */
    public CacheStatistics getCacheStatistics() {
        return new CacheStatistics(
                compiledRules.size(),
                rulesByContentType.size(),
                ruleMatchCounts.values().stream().mapToLong(Long::longValue).sum()
        );
    }
    
    /**
     * 编译后的规则包装类
     */
    private static class CompiledRule {
        private final SanitizationRule rule;
        private final Pattern pattern;
        
        CompiledRule(final SanitizationRule rule, final Pattern pattern) {
            this.rule = rule;
            this.pattern = pattern;
        }
        
        public SanitizationRule getRule() {
            return rule;
        }
        
        public Pattern getPattern() {
            return pattern;
        }
    }
    
    /**
     * 缓存统计信息
     */
    public static final class CacheStatistics {
        private final int compiledRulesCount;
        private final int contentTypeCacheCount;
        private final long totalMatches;
        
        public CacheStatistics(final int compiledRulesCount, final int contentTypeCacheCount, final long totalMatches) {
            this.compiledRulesCount = compiledRulesCount;
            this.contentTypeCacheCount = contentTypeCacheCount;
            this.totalMatches = totalMatches;
        }
        
        public int getCompiledRulesCount() {
        return compiledRulesCount;
    }
        public int getContentTypeCacheCount() {
        return contentTypeCacheCount;
    }
        public long getTotalMatches() {
        return totalMatches;
    }
        
        @Override
        public String toString() {
            return String.format("CacheStatistics{compiledRules=%d, contentTypeCache=%d, totalMatches=%d}", 
                    compiledRulesCount, contentTypeCacheCount, totalMatches);
        }
    }
}