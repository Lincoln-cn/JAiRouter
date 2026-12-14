package org.unreal.modelrouter.pii;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import org.unreal.modelrouter.persistence.jpa.entity.PiiTokenVaultEntity;
import org.unreal.modelrouter.persistence.jpa.repository.PiiTokenVaultRepository;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 可逆脱敏：把 PII 换成占位符发往上游，回包时再换回来（#987）。
 *
 * <p><b>与 {@code SanitizationService} 的分工</b>：那个是单向的（换了就没了），
 * 只能用于日志与落库；本类是双向的，用同一个占位符把原文留在 vault 里，
 * 让「数据不出域但能调外部模型」成立。</p>
 *
 * <p><b>安全边界</b>：</p>
 * <ul>
 *   <li>占位符只做精确替换 —— 模型把 {@code [PII_1]} 改写成别的样子时，
 *       响应里就原样保留那段文字，<b>绝不猜测还原</b>（宁可让用户看到占位符，
 *       也不把错误的值还原成真实个人信息）。</li>
 *   <li>原文只以密文存在库里，密钥与调用历史共用同一套
 *       {@link RecordContentCipher}（AES-256-GCM）。</li>
 *   <li>映射带 TTL，过期即不可还原；清理任务见
 *       {@code PiiTokenVaultCleanupScheduler}。</li>
 *   <li>scope 隔离：不同请求的占位符编号互不可见，避免跨请求串号。</li>
 * </ul>
 */
@Service
public class ReversiblePiiService {

    private static final Logger log = LoggerFactory.getLogger(ReversiblePiiService.class);
    /** 清理单批行数（#1857）. */
    private static final int CLEANUP_BATCH_SIZE = 1000;
    /** 单轮清理上限，避免一次调度无限期占用连接（#1857）. */
    private static final int CLEANUP_MAX_ROWS_PER_RUN = 200_000;

    /** 内置规则：身份证（18 位，末位可为 X）。 */
    private static final String ID_CARD = "[1-9]\\d{5}(?:18|19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx]";
    /** 内置规则：中国大陆手机号。 */
    private static final String MOBILE = "(?<!\\d)1[3-9]\\d{9}(?!\\d)";
    /** 内置规则：16–19 位银行卡号（两侧不能是数字，减少误伤长订单号以外的串）。 */
    private static final String BANK_CARD = "(?<!\\d)\\d{16,19}(?!\\d)";
    /** 内置规则：邮箱。 */
    private static final String EMAIL = "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}";

    private final PiiTokenVaultRepository repository;

    private final RecordContentCipher cipher;

    private final PiiProperties properties;

    /** 字段级策略需要解析 JSON；未注入时退化为全文本匹配。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private tools.jackson.databind.ObjectMapper objectMapper;

    /** 编译后的规则，按名字排序保证同一段文本每次得到相同的编号顺序。 */
    private final List<CompiledRule> rules;

    /** 失败审计（#1395）。用 setter 注入，避免所有既有构造点与测试被迫改签名。 */
    private PiiAuditService piiAuditService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPiiAuditService(PiiAuditService piiAuditService) {
        this.piiAuditService = piiAuditService;
    }

    public ReversiblePiiService(PiiTokenVaultRepository repository,
                                RecordContentCipher cipher,
                                PiiProperties properties) {
        this.repository = repository;
        this.cipher = cipher;
        this.properties = properties;
        this.rules = compileRules(properties);
    }

    /**
     * 开关是否打开。关闭时调用方应完全跳过本服务（连文本都不解析）。
     */
    private void auditFailure(String scopeId, String operation, Throwable error) {
        if (piiAuditService == null) {
            return;
        }
        final String reason = error == null ? "unknown" : error.getClass().getSimpleName();
        piiAuditService.recordFailure(scopeId, operation, reason);
    }

    public boolean enabled() {
        return properties.isEnabled();
    }

    /**
     * 脱敏失败时是否拒绝本次请求（{@code jairouter.pii.reversible.fail-on-error}，默认 {@code true}）。
     *
     * <p>消费点据此决定失败语义：{@code true} = fail-closed，拒绝请求、绝不把明文发给上游（#1289）；
     * {@code false} = 恢复旧行为，记 warn 后按原文转发。</p>
     */
    public boolean failOnError() {
        return properties.isFailOnError();
    }

    /**
     * 把文本里的 PII 换成占位符，并把原文加密后写入 vault。
     *
     * @param scopeId 本次请求的隔离标识（同一次请求的 tokenize 与 detokenize 必须传同一个值）
     * @param text    待处理文本
     * @return 替换后的文本
     */
    /** 同步分词入口：调用方已在自己的线程池上（如 boundedElastic）时可直接使用，避免在事件循环线程上 block。 */
    public String tokenizeNow(String scopeId, String text) {
        if (!enabled() || text == null || text.isEmpty() || rules.isEmpty()) {
            return text;
        }
        final List<String> jsonPaths = properties.getJsonPaths();
        if (jsonPaths != null && !jsonPaths.isEmpty() && objectMapper != null) {
            final String byPath = doTokenizeByPaths(scopeId, text, jsonPaths);
            if (byPath != null) {
                return byPath;
            }
        }
        return doTokenize(scopeId, text);
    }

    /** 同步还原入口，语义同 tokenizeNow。 */
    public String detokenizeNow(String scopeId, String text) {
        if (!enabled() || text == null || text.isEmpty()) {
            return text;
        }
        final List<PiiTokenVaultEntity> entries =
                repository.findByScopeIdAndExpiresAtAfter(scopeId, LocalDateTime.now());
        if (entries.isEmpty()) {
            return text;
        }
        String result = text;
        for (final PiiTokenVaultEntity entry : entries) {
            if (!result.contains(entry.getPlaceholder())) {
                continue;
            }
            result = result.replace(entry.getPlaceholder(), cipher.decrypt(entry.getCiphertext()));
        }
        return result;
    }

    /**
     * 预取某个 scope 的全部有效占位符映射（issue #1347）。
     *
     * <p>流式路径在流开始时（响应流构造之前）调用一次本方法取得 {@code placeholder -> 明文} 映射，
     * 之后每个分片的还原只做内存字符串替换，不再访问数据库 —— 否则每个分片一次同步 JPA 查询
     * 会打满连接池并阻塞 Netty 事件循环线程。</p>
     *
     * <p>本方法是同步阻塞的（内部走 JPA），<strong>必须</strong>在 boundedElastic 等自有线程池上调用
     * （如 {@code Mono.fromCallable(() -> loadScopeEntries(scopeId)).subscribeOn(Schedulers.boundedElastic())}），
     * 不要在事件循环线程上直接调用。</p>
     *
     * @param scopeId 作用域标识；为 {@code null} 或未启用可逆脱敏时返回空映射
     * @return 占位符到明文的映射；无有效条目时为空映射（调用方按原样输出即可，不会泄漏占位符）
     */
    public java.util.Map<String, String> loadScopeEntries(final String scopeId) {
        if (!enabled() || scopeId == null) {
            return java.util.Collections.emptyMap();
        }
        final List<PiiTokenVaultEntity> entries =
                repository.findByScopeIdAndExpiresAtAfter(scopeId, LocalDateTime.now());
        if (entries == null || entries.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        final java.util.Map<String, String> restored = new java.util.HashMap<>();
        for (final PiiTokenVaultEntity entry : entries) {
            restored.put(entry.getPlaceholder(), cipher.decrypt(entry.getCiphertext()));
        }
        return restored;
    }

    /** 统计文本里还剩多少个本服务的占位符，供审计计算「还原了几处」。 */
    public int countPlaceholders(String text) {
        if (text == null || text.isEmpty() || !enabled()) {
            return 0;
        }
        final String marker = "[" + properties.getPlaceholderPrefix() + "_";
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(marker, idx)) >= 0) {
            count++;
            idx += marker.length();
        }
        return count;
    }

    public Mono<String> tokenize(String scopeId, String text) {
        if (!enabled() || text == null || text.isEmpty() || rules.isEmpty()) {
            return Mono.justOrEmpty(text);
        }
        return Mono.fromCallable(() -> doTokenize(scopeId, text))
                .doOnError(e -> {
                    log.warn("可逆脱敏失败，本次请求按未脱敏处理: {}", e.toString());
                    auditFailure(scopeId, "TOKENIZE", e);
                });
    }

    /**
     * 把响应里的占位符换回原文。
     *
     * <p>只做精确的字符串替换：模型没改写占位符就能还原，改写了就原样保留。</p>
     */
    public Mono<String> detokenize(String scopeId, String text) {
        if (!enabled() || text == null || text.isEmpty()) {
            return Mono.justOrEmpty(text);
        }
        return Mono.fromCallable(() -> {
                    final List<PiiTokenVaultEntity> entries =
                            repository.findByScopeIdAndExpiresAtAfter(scopeId, LocalDateTime.now());
                    if (entries.isEmpty()) {
                        return text;
                    }
                    String result = text;
                    for (final PiiTokenVaultEntity entry : entries) {
                        if (!result.contains(entry.getPlaceholder())) {
                            continue;
                        }
                        result = result.replace(entry.getPlaceholder(), cipher.decrypt(entry.getCiphertext()));
                    }
                    return result;
                })
                .onErrorResume(e -> {
                    log.warn("还原脱敏内容失败，按占位符原样返回: {}", e.toString());
                    auditFailure(scopeId, "DETOKENIZE", e);
                    return Mono.just(text);
                });
    }

    /**
     * 删除过期映射，返回删除条数。
     */
    public int cleanupExpired() {
        final LocalDateTime now = LocalDateTime.now();
        int total = 0;
        while (total < CLEANUP_MAX_ROWS_PER_RUN) {
            final List<Long> ids = repository.findIdsByExpiresAtBefore(
                    now, PageRequest.of(0, CLEANUP_BATCH_SIZE));
            if (ids.isEmpty()) {
                break;
            }
            repository.deleteAllByIdInBatch(ids);
            total += ids.size();
            if (ids.size() < CLEANUP_BATCH_SIZE) {
                break;
            }
        }
        if (total >= CLEANUP_MAX_ROWS_PER_RUN) {
            log.warn("过期可逆脱敏映射清理达到单轮上限 {} 条，剩余留到下一轮", CLEANUP_MAX_ROWS_PER_RUN);
        }
        return total;
    }

    /**
     * 按 JSON 路径做脱敏：只有命中配置路径的字符串值参与匹配。
     *
     * <p>路径语法只支持两种：{@code $.a.b} 与 {@code $.a[*].b}。解析失败或路径全未命中时返回
     * {@code null}，由调用方回退到全文本匹配 —— 宁可多脱敏，不可漏脱敏。</p>
     */
    @SuppressWarnings("unchecked")
    private String doTokenizeByPaths(String scopeId, String text, List<String> jsonPaths) {
        try {
            final Object root = objectMapper.readValue(text, Object.class);
            if (!(root instanceof java.util.Map)) {
                return null;
            }
            final int[] counter = {0};
            final List<PiiTokenVaultEntity> pending = new ArrayList<>();
            final LocalDateTime now = LocalDateTime.now();
            for (final String path : jsonPaths) {
                if (path == null || path.isBlank()) {
                    continue;
                }
                final String trimmed = path.trim();
                final String body = trimmed.startsWith("$.") ? trimmed.substring(2) : trimmed;
                walkJsonPath(root, body.split("\\."), 0, scopeId, counter, pending, now);
            }
            if (pending.isEmpty()) {
                // 路径全未命中：交给调用方回退到全文本匹配，宁可多脱敏也不漏
                return null;
            }
            repository.saveAll(pending);
            return objectMapper.writeValueAsString(root);
        } catch (RuntimeException e) {
            log.warn("按字段路径脱敏失败，回退到全文本匹配: {}", e.toString());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void walkJsonPath(Object node, String[] segments, int index, String scopeId,
                              int[] counter, List<PiiTokenVaultEntity> pending, LocalDateTime now) {
        if (node == null || index >= segments.length) {
            return;
        }
        final String segment = segments[index];
        final boolean last = index == segments.length - 1;
        final boolean arraySegment = segment.endsWith("[*]");
        final String key = arraySegment ? segment.substring(0, segment.length() - 3) : segment;
        if (!(node instanceof java.util.Map<?, ?> map)) {
            return;
        }
        final Object child = map.get(key);
        if (child == null) {
            return;
        }
        if (arraySegment) {
            if (!(child instanceof List<?> list)) {
                return;
            }
            for (final Object element : list) {
                if (last) {
                    if (element instanceof String value) {
                        final String replaced = applyRules(value, scopeId, counter, pending, now);
                        if (!replaced.equals(value)) {
                            ((List<Object>) list).set(list.indexOf(element), replaced);
                        }
                    }
                } else {
                    walkJsonPath(element, segments, index + 1, scopeId, counter, pending, now);
                }
            }
            return;
        }
        if (last) {
            if (child instanceof String value) {
                ((java.util.Map<Object, Object>) map).put(key,
                        applyRules(value, scopeId, counter, pending, now));
            }
            return;
        }
        walkJsonPath(child, segments, index + 1, scopeId, counter, pending, now);
    }

    /** 对一段文本应用全部规则，编号与待落库条目由调用方持有。 */
    private String applyRules(String text, String scopeId, int[] counter,
                              List<PiiTokenVaultEntity> pending, LocalDateTime now) {
        String working = text;
        for (final CompiledRule rule : rules) {
            final Matcher matcher = rule.pattern.matcher(working);
            final StringBuilder replaced = new StringBuilder();
            boolean changed = false;
            while (matcher.find()) {
                final String matched = matcher.group();
                counter[0]++;
                final String placeholder = "[" + properties.getPlaceholderPrefix() + "_" + counter[0] + "]";
                matcher.appendReplacement(replaced, Matcher.quoteReplacement(placeholder));
                changed = true;
                pending.add(PiiTokenVaultEntity.builder()
                        .scopeId(scopeId)
                        .placeholder(placeholder)
                        .ciphertext(cipher.encrypt(matched))
                        .ruleName(rule.name)
                        .createdAt(now)
                        .expiresAt(now.plus(properties.getTtl()))
                        .build());
            }
            if (changed) {
                matcher.appendTail(replaced);
                working = replaced.toString();
            }
        }
        return working;
    }

    private String doTokenize(String scopeId, String text) {
        String working = text;
        int counter = 0;
        final LocalDateTime now = LocalDateTime.now();
        final List<PiiTokenVaultEntity> pending = new ArrayList<>();

        for (final CompiledRule rule : rules) {
            final Matcher matcher = rule.pattern.matcher(working);
            final StringBuilder replaced = new StringBuilder();
            boolean changed = false;
            while (matcher.find()) {
                final String matched = matcher.group();
                counter++;
                final String placeholder = "[" + properties.getPlaceholderPrefix() + "_" + counter + "]";
                matcher.appendReplacement(replaced, Matcher.quoteReplacement(placeholder));
                changed = true;
                pending.add(PiiTokenVaultEntity.builder()
                        .scopeId(scopeId)
                        .placeholder(placeholder)
                        .ciphertext(cipher.encrypt(matched))
                        .ruleName(rule.name)
                        .createdAt(now)
                        .expiresAt(now.plus(properties.getTtl()))
                        .build());
            }
            if (changed) {
                matcher.appendTail(replaced);
                working = replaced.toString();
            }
        }

        if (!pending.isEmpty()) {
            repository.saveAll(pending);
        }
        return working;
    }

    private static List<CompiledRule> compileRules(PiiProperties properties) {
        final List<CompiledRule> compiled = new ArrayList<>();
        if (properties.isBuiltinRulesEnabled()) {
            addRule(compiled, "id-card", ID_CARD);
            addRule(compiled, "mobile", MOBILE);
            addRule(compiled, "bank-card", BANK_CARD);
            addRule(compiled, "email", EMAIL);
        }
        for (final PiiProperties.Rule rule : properties.getRules()) {
            if (rule.getName() == null || rule.getPattern() == null) {
                continue;
            }
            addRule(compiled, rule.getName(), rule.getPattern());
        }
        compiled.sort(Comparator.comparing(r -> r.name));
        return compiled;
    }

    private static void addRule(List<CompiledRule> target, String name, String regex) {
        try {
            target.add(new CompiledRule(name, Pattern.compile(regex)));
        } catch (RuntimeException e) {
            log.warn("可逆脱敏规则 {} 的正则非法，已跳过: {}", name, e.toString());
        }
    }

    /** 名字 + 预编译正则。 */
    private record CompiledRule(String name, Pattern pattern) {
    }

    /**
     * 供测试与排障用的规则视图。
     */
    public List<String> ruleNames() {
        return rules.stream().map(CompiledRule::name).toList();
    }
}
