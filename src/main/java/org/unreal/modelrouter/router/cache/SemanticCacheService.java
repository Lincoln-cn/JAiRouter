package org.unreal.modelrouter.router.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 语义响应缓存（近似请求复用，按 scope 隔离）.
 *
 * <p>与 {@link ResponseCacheService} 的分工：后者按<b>精确键</b>（租户 + 服务 + 模型 + 请求体
 * 的 SHA-256）命中，只复用「同一个请求」；本类在精确键之外提供一层<b>文本相似</b>命中，
 * 复用「措辞不同、意图相同」的请求。</p>
 *
 * <p><b>隔离由 scope 决定，不由模型名决定</b>（见 {@link SemanticCacheScope}）：L2 的桶是
 * {@code t|<apiKeyId>|<user>|<model>}，L3 是 {@code p|<model>}。早先的版本只按模型名分桶，
 * 导致不同 API Key 的相似提问互相命中 —— 那是真实的数据越权，本版已修。</p>
 *
 * <p><b>实现选择：SimHash 而非向量 embedding</b>。本仓已配置 embedding 模型，但走 embedding
 * 意味着每个请求多一次上游调用（延迟与成本翻倍），而语义缓存的收益本就来自「省掉一次上游调用」。
 * 因此这里用纯本地的 64 位 SimHash 指纹 + 汉明距离做近似判定：零外部调用、零额外依赖、结果可解释。
 * 代价是只能识别「词汇高度重叠」的近似，换述识别不到。</p>
 *
 * <p><b>失败语义 = 静默旁路</b>：本类的任何异常都不影响主链路（写入/查找失败按未命中处理）。</p>
 *
 * @author JAiRouter Team
 * @since 3.7.1
 */
@Service
public class SemanticCacheService {

    private static final Logger logger = LoggerFactory.getLogger(SemanticCacheService.class);

    /** 命中计数指标名。 */
    static final String METRIC_HITS = "jairouter.semantic.cache.hits";
    /** 未命中计数指标名。 */
    static final String METRIC_MISSES = "jairouter.semantic.cache.misses";
    /** 拒绝写入计数指标名。 */
    static final String METRIC_REJECTED = "jairouter.semantic.cache.rejected";

    /** SimHash 的位数。 */
    private static final int HASH_BITS = 64;

    /** 采样参数签名用的 JSON 解析器（Jackson {@code ObjectMapper} 线程安全，可静态复用）。 */
    private static final ObjectMapper SIGNATURE_MAPPER = new ObjectMapper();

    private final SemanticCacheProperties properties;

    /** 条目存储后端（issue #1002：内存 / Redis 互换，判定逻辑不变）。 */
    private final SemanticCacheStore store;

    private final AtomicInteger totalEntries = new AtomicInteger();

    private final Counter hits;
    private final Counter misses;
    private final Counter rejectedPii;

    /**
     * 构造器.
     *
     * @param properties    配置面
     * @param meterRegistry 指标注册表（可为 {@code null}）
     */
    public SemanticCacheService(
            final SemanticCacheProperties properties,
            @Autowired(required = false) final MeterRegistry meterRegistry) {
        this(properties, meterRegistry, new InMemorySemanticCacheStore(properties));
    }

    /**
     * 构造器（issue #1002：Spring 装配入口，指定存储后端）.
     *
     * @param properties    配置面
     * @param meterRegistry 指标注册表（可为 {@code null}）
     * @param store         条目存储后端
     * @since v3.8.0
     */
    @Autowired
    public SemanticCacheService(
            final SemanticCacheProperties properties,
            @Autowired(required = false) final MeterRegistry meterRegistry,
            final SemanticCacheStore store) {
        this.properties = properties;
        this.store = store;
        this.hits = counter(meterRegistry, METRIC_HITS, "语义缓存命中次数");
        this.misses = counter(meterRegistry, METRIC_MISSES, "语义缓存未命中次数");
        this.rejectedPii = counter(meterRegistry, METRIC_REJECTED, "因含敏感内容而拒绝写入的次数");
    }

    /**
     * 语义缓存（L2）是否启用.
     *
     * <p>组合语义：{@code jairouter.semantic-cache.enabled} 必须显式为 {@code true} 才启用
     * （默认 {@code false}；仅开启精确缓存 {@code jairouter.response-cache.enabled}
     * 不会连带开启语义缓存），且 {@code tenant-scope-enabled} 保持 {@code true}。</p>
     *
     * <p>{@code tenant-scope-enabled=false} 与整体关闭等价：它同时关掉 L2 与 L3 —— L3 的读写
     * （{@link #find}/{@link #put}）与 L2 共用这同一道门，没有独立的 L3 开关路径。这与
     * {@link SemanticCacheProperties} 类注释「关闭后只剩 L1 精确缓存」一致，故该组合保持此语义。</p>
     *
     * @return true 表示启用
     */
    public boolean isEnabled() {
        return properties.isEnabled() && properties.isTenantScopeEnabled();
    }

    /**
     * 查找一个足够相似的缓存条目.
     *
     * @param scope 缓存 scope（见 {@link SemanticCacheScope}）
     * @param text  用于比对的请求文本
     * @return 命中的缓存值；未启用、文本过短、无相似条目时返回 {@link Optional#empty()}
     */
    public Optional<Object> find(final String scope, final String text) {
        if (!isEnabled() || scope == null || scope.isBlank()) {
            return Optional.empty();
        }
        final String normalized = normalize(text);
        if (normalized.length() < Math.max(1, properties.getMinTextLength())) {
            return Optional.empty();
        }
        try {
            final long fingerprint = simHash(normalized);
            final int tokens = tokenCount(normalized);
            final long paramsSignature = paramsSignature(text);
            for (final SemanticCacheEntry entry : store.candidates(scope)) {
                if (isSimilar(entry, fingerprint, tokens, paramsSignature)) {
                    // issue #1708：Redis 后端的候选集只有元数据，命中后才取一次正文；
                    // 正文已过期/丢失时跳过该候选（不能当作命中返回 null）。
                    final Object response = store.loadResponse(scope, entry).orElse(null);
                    if (response != null) {
                        countHit();
                        return Optional.of(response);
                    }
                }
            }
            countMiss();
            return Optional.empty();
        } catch (RuntimeException ex) {
            logger.warn("语义缓存查找失败，按未命中处理: {}", ex.toString());
            return Optional.empty();
        }
    }

    /**
     * 写入一个缓存条目.
     *
     * @param scope    scope
     * @param text     请求文本
     * @param response 待复用的响应值
     */
    public void put(final String scope, final String text, final Object response) {
        if (!isEnabled() || scope == null || scope.isBlank() || response == null) {
            return;
        }
        final String normalized = normalize(text);
        if (normalized.length() < Math.max(1, properties.getMinTextLength())) {
            return;
        }
        try {
            final SemanticCacheEntry entry = new SemanticCacheEntry(simHash(normalized), tokenCount(normalized),
                    response, System.currentTimeMillis() + ttlMillis(), paramsSignature(text));
            store.put(scope, entry);
        } catch (RuntimeException ex) {
            logger.warn("语义缓存写入失败，忽略本条: {}", ex.toString());
        }
    }

    /**
     * 记录一次「因含敏感内容而拒绝写入」.
     *
     * <p>单独暴露计数而不在 {@link #put} 里判断，是因为敏感判定需要响应正文 —— 那在调用方手里。</p>
     */
    public void countRejectedForPii() {
        if (rejectedPii != null) {
            rejectedPii.increment();
        }
    }

    /**
     * 按 scope 清除（L2 支持按租户清，L3 只支持全清）.
     *
     * @param scope scope；传 {@code null} 表示全清
     * @return 清除的条目数
     */
    public int evict(final String scope) {
        return store.evict(scope);
    }

    /**
     * 按租户清除全部 L2 条目.
     *
     * @param apiKeyId 租户标识
     * @return 清除的条目数
     */
    public int evictTenant(final String apiKeyId) {
        return store.evictTenant(apiKeyId);
    }

    /**
     * 清空全部条目.
     */
    public void clear() {
        store.evict(null);
    }

    /**
     * 当前条目总数（供测试与运维观测）.
     *
     * @return 条目数
     */
    public int size() {
        return store.size();
    }

    private Counter counter(final MeterRegistry registry, final String name, final String description) {
        return registry == null ? null : Counter.builder(name).description(description).register(registry);
    }

    /**
     * 判断条目是否可作为近似命中（issue #1350）.
     *
     * <p>三道门，全部通过才算相似：</p>
     * <ol>
     *   <li><b>采样参数签名</b>：{@code max_tokens}、{@code temperature} 这类字段对 SimHash 几乎没有
     *       影响，却决定响应内容 —— 必须完全相同才允许复用（issue #1350）。issue #1372 起这道门收紧为
     *       「签名必须完全相等」：{@code paramsSignature = 0} 表示条目未记录签名（#1350 之前的旧条目，
     *       或非 JSON 纯文本写入），它无法证明与本次请求同采样参数，更无法证明同响应形态（流式
     *       {@code CachedStreamingResponse} / 非流式 JSON）—— 跨形态命中会把完整非流式 JSON 当 SSE
     *       回放、或把 SSE 值当 JSON 返回。因此缺签名的条目遇上带签名的请求（JSON 请求体，即生产
     *       读路径的全部流量）一律不复用，等 TTL 自然淘汰。只有双方都未记录签名（纯文本对纯文本）
     *       时才退回按后两道门判定，保持 #1350 对纯文本文本的既定语义。</li>
     *   <li><b>SimHash 汉明距离</b>：不超过 {@code maxHammingDistance}。</li>
     *   <li><b>token 数差</b>：不超过较大者的 20%。</li>
     * </ol>
     *
     * @param entry           候选条目
     * @param fingerprint     本次请求的 SimHash
     * @param tokens          本次请求的 token 数
     * @param paramsSignature 本次请求的采样参数签名
     * @return true 表示可复用该条目的响应
     */
    private boolean isSimilar(final SemanticCacheEntry entry, final long fingerprint, final int tokens,
                              final long paramsSignature) {
        // issue #1372: 签名必须完全相等。旧条目（paramsSignature = 0）缺签名门，无法判定
        // 流式/非流式响应形态，跨形态命中会把完整非流式 JSON 当 SSE 回放 —— 不复用，等 TTL 淘汰。
        if (entry.paramsSignature() != paramsSignature) {
            return false;
        }
        if (Long.bitCount(entry.fingerprint() ^ fingerprint) > properties.getMaxHammingDistance()) {
            return false;
        }
        final int other = entry.tokens();
        if (other == 0 || tokens == 0) {
            return other == tokens;
        }
        final int diff = Math.abs(other - tokens);
        return diff * 5 <= Math.max(other, tokens);
    }

    private long ttlMillis() {
        final Duration ttl = properties.getTtl();
        return ttl == null || ttl.isNegative() || ttl.isZero() ? Duration.ofMinutes(10).toMillis() : ttl.toMillis();
    }

    /**
     * 计算采样参数签名（issue #1350）.
     *
     * <p>语义缓存的相似度只看 {@code messages} 的措辞，而 {@code max_tokens}、{@code temperature}、
     * {@code tools}、{@code response_format}、{@code stream} 等字段几乎不改变 SimHash，却决定响应
     * 内容 —— 只把 {@code max_tokens} 从 100 改成 4000 的请求若被判等价，客户端会拿到被截断的旧响应。</p>
     *
     * <p>实现 = 解析请求体 JSON，剔除唯一允许变化的 {@code messages}，其余字段按 key 排序后做
     * SHA-256 取前 8 字节。非 JSON 文本（纯文本 prompt）返回 {@code 0} —— 它整体就是
     * {@code messages}，差异本就该由 SimHash 判定，不存在「参数没变但内容变了」的误判面。</p>
     *
     * @param text 原始请求文本（归一化前）
     * @return 64 位签名；空文本或非 JSON 文本返回 {@code 0}
     */
    long paramsSignature(final String text) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        try {
            final JsonNode root = SIGNATURE_MAPPER.readTree(text);
            if (root == null || !root.isObject()) {
                return 0L;
            }
            final TreeMap<String, String> fields = new TreeMap<>();
            root.fields().forEachRemaining(field -> {
                if (!"messages".equals(field.getKey())) {
                    fields.put(field.getKey(), field.getValue().toString());
                }
            });
            final StringBuilder canonical = new StringBuilder();
            fields.forEach((key, value) -> canonical.append(key).append('\t').append(value).append('\n'));
            return digest64(canonical.toString());
        } catch (JsonProcessingException | RuntimeException ex) {
            // 不是合法 JSON：与纯文本同等对待，交由 SimHash 单独判定
            return 0L;
        }
    }

    private long digest64(final String value) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest).getLong();
        } catch (NoSuchAlgorithmException ex) {
            return value.hashCode();
        }
    }

    private void countHit() {
        if (hits != null) {
            hits.increment();
        }
    }

    private void countMiss() {
        if (misses != null) {
            misses.increment();
        }
    }

    /**
     * 归一化：小写、把任意非字母数字字符折叠成单个空格、去首尾空白.
     *
     * @param text 原始文本
     * @return 归一化后的文本（可能为空串）
     */
    public static String normalize(final String text) {
        if (text == null) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(text.length());
        boolean lastSpace = true;
        for (int i = 0; i < text.length(); i++) {
            final char ch = text.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                sb.append(Character.toLowerCase(ch));
                lastSpace = false;
            } else if (!lastSpace) {
                sb.append(' ');
                lastSpace = true;
            }
        }
        return sb.toString().trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 计算 64 位 SimHash 指纹.
     *
     * @param normalized 归一化文本
     * @return 指纹
     */
    static long simHash(final String normalized) {
        if (normalized.isEmpty()) {
            return 0L;
        }
        final int[] weights = new int[HASH_BITS];
        final int gram = 3;
        for (int i = 0; i + gram <= normalized.length(); i++) {
            final long hash = hash64(normalized.substring(i, i + gram));
            for (int bit = 0; bit < HASH_BITS; bit++) {
                weights[bit] += ((hash >>> bit) & 1L) == 1L ? 1 : -1;
            }
        }
        long fingerprint = 0L;
        for (int bit = 0; bit < HASH_BITS; bit++) {
            if (weights[bit] > 0) {
                fingerprint |= 1L << bit;
            }
        }
        return fingerprint;
    }

    /**
     * 计算词（3-gram）数量.
     *
     * @param normalized 归一化文本
     * @return 3-gram 数量
     */
    static int tokenCount(final String normalized) {
        return normalized.isEmpty() ? 0 : Math.max(1, normalized.length() - 2);
    }

    private static long hash64(final String value) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            long hash = 0L;
            for (int i = 0; i < 8; i++) {
                hash = (hash << 8) | (bytes[i] & 0xFFL);
            }
            return hash;
        } catch (NoSuchAlgorithmException ex) {
            return value.hashCode();
        }
    }
}
