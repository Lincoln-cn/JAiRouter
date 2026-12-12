package org.unreal.modelrouter.router.cache;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 语义缓存的 Redis 共享后端（issue #1002，读取形态按 issue #1708 拆分）。
 *
 * <p>多副本部署时开启 {@code jairouter.semantic-cache.redis.enabled}，L2/L3 的候选集存入
 * Redis，命中率不再按副本数摊薄。判定（SimHash 相似度）仍在 {@link SemanticCacheService}
 * 的内存中进行。</p>
 *
 * <p><b>键面（#1708 起）</b>：{@code jairouter:semantic-cache:<scope>}（hash，field=条目 UUID，
 * value=元数据 JSON：指纹/token 数/过期时刻/参数签名/响应形态）+
 * {@code jairouter:semantic-cache:body:<scope>:<UUID>}（string，响应正文，经
 * {@link RecordContentCipher} 密文层，TTL 与条目一致）。候选读取只拉元数据（每条几十字节），
 * 命中后才按 {@link #loadResponse} 取一次正文 —— 旧实现每次查找都用 {@code HGETALL} 把所有
 * 正文拉回解码，成本随条目数与正文大小线性上升。</p>
 *
 * <p><b>兼容旧格式</b>：升级前写入的 hash value 是完整条目 JSON（含 {@code r} 字段），读取时
 * 仍按原样解码（正文随候选一起返回），随 TTL 自然淘汰；写入一律走新形态。</p>
 *
 * <p><b>禁用 KEYS</b>：按租户清除与全清走 {@code SCAN}（每批 {@code scanCount} 条）。</p>
 *
 * <p><b>线程模型</b>（照 {@code RedisSlidingWindowRateLimiter} 的既有模式）：接口是同步签名，
 * 内部以 {@code block(...)} 桥接 Reactive 模板，调用链须在
 * {@code Schedulers.boundedElastic()} 上。</p>
 *
 * <p><b>失败语义</b>：任何 Redis 异常都降级不阻断 —— 查找按未命中、写入按丢弃、清除按空操作，
 * 并打 warn 日志。</p>
 *
 * @since v3.8.0
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "jairouter.semantic-cache.redis.enabled", havingValue = "true")
public final class RedisSemanticCacheStore implements SemanticCacheStore {

    private static final String KEY_PREFIX = "jairouter:semantic-cache:";

    /** 响应正文键前缀（不含 scope）。 */
    private static final String BODY_PREFIX = KEY_PREFIX + "body:";

    private final ReactiveRedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;
    private final SemanticCacheProperties properties;
    private final RecordContentCipher cipher;


    public RedisSemanticCacheStore(
            final ReactiveRedisTemplate<String, String> redisTemplate,
            final ObjectMapper objectMapper,
            final SemanticCacheProperties properties,
            @Autowired(required = false) final RecordContentCipher cipher) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.cipher = cipher != null ? cipher : new RecordContentCipher();
    }

    @Override
    public List<SemanticCacheEntry> candidates(final String scope) {
        try {
            final List<Map.Entry<Object, Object>> raw = redisTemplate.opsForHash()
                    .entries(buildKey(scope))
                    .collectList()
                    .block(timeout());
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            final long now = System.currentTimeMillis();
            final List<SemanticCacheEntry> result = new ArrayList<>(raw.size());
            for (final Map.Entry<Object, Object> item : raw) {
                final SemanticCacheEntry entry = decode(String.valueOf(item.getValue()), String.valueOf(item.getKey()));
                if (entry != null && entry.expireAt() > now) {
                    result.add(entry);
                }
            }
            result.sort(Comparator.comparingLong(SemanticCacheEntry::expireAt));
            return result;
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 候选拉取失败，按未命中处理: {}", ex.toString());
            return List.of();
        }
    }

    @Override
    public Optional<Object> loadResponse(final String scope, final SemanticCacheEntry candidate) {
        if (candidate.response() != null) {
            return Optional.of(candidate.response());
        }
        if (candidate.id() == null) {
            return Optional.empty();
        }
        try {
            final String raw = redisTemplate.opsForValue()
                    .get(bodyKey(scope, candidate.id()))
                    .block(timeout());
            return Optional.ofNullable(decodeBody(raw));
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 正文读取失败，按未命中处理: {}", ex.toString());
            return Optional.empty();
        }
    }

    @Override
    public void put(final String scope, final SemanticCacheEntry entry) {
        try {
            final String key = buildKey(scope);
            // #1625：顺带清理已过期 field，避免它们长期占据 hash 内存并污染 size()/容量判断。
            purgeExpired(key, scope);
            final String field = UUID.randomUUID().toString();
            // 先写正文再写元数据：顺序反过来时，若正文写失败，元数据会指向一个不存在的正文
            // （表现为一条只能等到 TTL 才消失的「半条」）；正文先落、元数据后落则最坏是
            // 正文成为孤儿，由同一 TTL 自然回收。
            if (entry.response() != null) {
                redisTemplate.opsForValue()
                        .set(bodyKey(scope, field), encodeBody(entry), ttlSeconds())
                        .block(timeout());
            }
            redisTemplate.opsForHash().put(key, field, encodeMeta(entry)).block(timeout());
            // 整键 TTL 只作兜底：仅当键还没有 TTL 时设置。每次写入都 expire 会把旧条目的
            // 存活期一并顺延，导致 hash 里的过期 field 迟迟不能随键淘汰。
            final Duration remaining = redisTemplate.getExpire(key).block(timeout());
            if (remaining == null || remaining.isNegative()) {
                redisTemplate.expire(key, ttlSeconds()).block(timeout());
            }
            evictOverCapacity(scope, key);
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 写入失败，丢弃本条: {}", ex.toString());
        }
    }

    /** 删除该 hash 中 expireAt 已过的 field（解码失败者一并删除），并清掉对应的正文键。 */
    private void purgeExpired(final String key, final String scope) {
        try {
            final List<Map.Entry<Object, Object>> raw = redisTemplate.opsForHash()
                    .entries(key).collectList().block(timeout());
            if (raw == null || raw.isEmpty()) {
                return;
            }
            final long now = System.currentTimeMillis();
            final List<Object> expired = new ArrayList<>();
            for (final Map.Entry<Object, Object> item : raw) {
                final SemanticCacheEntry entry = decode(String.valueOf(item.getValue()), String.valueOf(item.getKey()));
                if (entry == null || entry.expireAt() <= now) {
                    expired.add(item.getKey());
                }
            }
            if (!expired.isEmpty()) {
                for (final Object field : expired) {
                    deleteBody(scope, String.valueOf(field));
                }
                redisTemplate.opsForHash().remove(key, expired.toArray()).block(timeout());
            }
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 过期条目清理失败（不影响本次写入）: {}", ex.toString());
        }
    }

    @Override
    public int evict(final String scope) {
        try {
            if (scope == null) {
                int removed = 0;
                for (final String key : scanKeys(KEY_PREFIX + "*")) {
                    removed += countAndDelete(key);
                }
                // 正文键可能在元数据之外留存（写入失败造成的孤儿），全清一并扫掉。
                for (final String body : scanKeys(BODY_PREFIX + "*")) {
                    redisTemplate.delete(body).block(timeout());
                }
                return removed;
            }
            return countAndDelete(buildKey(scope));
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 清除失败，按空操作处理: {}", ex.toString());
            return 0;
        }
    }

    @Override
    public int evictTenant(final String apiKeyId) {
        try {
            int removed = 0;
            // SCAN 而非 KEYS（issue #1002 明确禁止 KEYS）
            final String pattern = KEY_PREFIX + SemanticCacheScope.TENANT_PREFIX + apiKeyId + "|*";
            for (final String key : scanKeys(pattern)) {
                removed += countAndDelete(key);
            }
            for (final String body : scanKeys(BODY_PREFIX + SemanticCacheScope.TENANT_PREFIX + apiKeyId + "|*")) {
                redisTemplate.delete(body).block(timeout());
            }
            return removed;
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 租户清除失败，按空操作处理: {}", ex.toString());
            return 0;
        }
    }

    @Override
    public int size() {
        try {
            int total = 0;
            for (final String key : scanKeys(KEY_PREFIX + "*")) {
                final Long len = redisTemplate.opsForHash().size(key).block(timeout());
                if (len != null) {
                    total += len.intValue(); // 显式窄化，避免复合赋值隐式截断（CodeQL 告警）
                }
            }
            return total;
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 计数失败: {}", ex.toString());
            return 0;
        }
    }

    private void evictOverCapacity(final String scope, final String key) {
        final int limit = Math.max(1, properties.getMaxEntriesPerModel());
        final List<Map.Entry<Object, Object>> raw = redisTemplate.opsForHash().entries(key)
                .collectList().block(timeout());
        if (raw == null || raw.size() <= limit) {
            return;
        }
        // 按条目自身 expireAt 升序淘汰最旧（expireAt=写入时刻+固定 TTL ⇒ 越小越旧；
        // 判据在条目自身、跨进程一致，不依赖任何进程内状态），相同时按 field 字典序稳定定序
        final List<Map.Entry<Object, Object>> sorted = new ArrayList<>(raw);
        sorted.sort((a, b) -> {
            final long ta = expireOf(a.getValue());
            final long tb = expireOf(b.getValue());
            final int byTime = Long.compare(ta, tb);
            return byTime != 0 ? byTime : String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey()));
        });
        int overflow = raw.size() - limit;
        final List<Object> fields = new ArrayList<>(overflow);
        for (int i = 0; i < overflow; i++) {
            fields.add(sorted.get(i).getKey());
        }
        redisTemplate.opsForHash().remove(key, fields.toArray()).block(timeout());
        for (final Object field : fields) {
            deleteBody(scope, String.valueOf(field));
        }
    }

    /** 解出条目的 expireAt 供淘汰排序；解不出按 0（最旧，优先淘汰）。 */
    private long expireOf(final Object encoded) {
        try {
            final SemanticCacheEntry entry = decode(String.valueOf(encoded), null);
            return entry == null ? 0L : entry.expireAt();
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    private int countAndDelete(final String key) {
        final Long len = redisTemplate.opsForHash().size(key).block(timeout());
        final List<Object> fields = redisTemplate.opsForHash().keys(key).collectList().block(timeout());
        if (fields != null) {
            final String scope = key.startsWith(KEY_PREFIX) ? key.substring(KEY_PREFIX.length()) : key;
            for (final Object field : fields) {
                deleteBody(scope, String.valueOf(field));
            }
        }
        redisTemplate.delete(key).block(timeout());
        return len == null ? 0 : Math.toIntExact(Math.min(len, Integer.MAX_VALUE));
    }

    private List<String> scanKeys(final String pattern) {
        // 禁用 KEYS：ReactiveRedisTemplate 的 scan（cursor 批量）
        final int count = Math.max(1, properties.getRedis().getScanCount());
        final boolean scanningBodies = pattern.startsWith(BODY_PREFIX);
        final List<String> keys = new ArrayList<>();
        redisTemplate.scan(
                        org.springframework.data.redis.core.ScanOptions.scanOptions()
                                .match(pattern).count(count).build())
                .doOnNext(key -> {
                    // 正文键不参与元数据遍历（全清/租户清除会单独按 BODY_PREFIX 扫）
                    if (scanningBodies || !key.startsWith(BODY_PREFIX)) {
                        keys.add(key);
                    }
                })
                .blockLast(timeout());
        return keys;
    }

    private void deleteBody(final String scope, final String field) {
        try {
            redisTemplate.delete(bodyKey(scope, field)).block(timeout());
        } catch (RuntimeException ex) {
            log.warn("语义缓存 Redis 正文删除失败（等待 TTL 回收）: {}", ex.toString());
        }
    }

    /** 元数据 JSON（不含响应正文）。 */
    private String encodeMeta(final SemanticCacheEntry entry) {
        final Map<String, Object> meta = new ConcurrentHashMap<>();
        meta.put("f", entry.fingerprint());
        meta.put("t", entry.tokens());
        meta.put("e", entry.expireAt());
        meta.put("ps", entry.paramsSignature());
        meta.put("rt", entry.response() instanceof CachedStreamingResponse ? "c" : "s");
        return objectMapper.writeValueAsString(meta);
    }

    private String encodeBody(final SemanticCacheEntry entry) {
        // 前缀区分流式（c）与普通字符串（s）：普通字符串可能以 "{" 开头，不能靠首字符猜。
        final String json = entry.response() instanceof CachedStreamingResponse
                ? "c" + objectMapper.writeValueAsString(entry.response())
                : "s" + String.valueOf(entry.response());
        try {
            return cipher.encrypt(json);
        } catch (RuntimeException ex) {
            // 密钥不可用时降级明文（decode 侧兼容两种形态），不丢条目
            log.warn("语义缓存密文层不可用，正文以明文写入: {}", ex.toString());
            return json;
        }
    }

    /**
     * 解码一个候选。新形态只有元数据（{@code response == null}，靠 {@code id} 取正文）；
     * 旧形态（升级前写入）含 {@code r}，正文随候选返回。
     *
     * @param raw   hash value
     * @param field hash field（条目标识）；为 {@code null} 时只用于淘汰排序，不需要正文
     */
    private SemanticCacheEntry decode(final String raw, final String field) {
        try {
            // 元数据是明文（#1708 起）；旧格式的完整条目可能是密文。先按明文解析，
            // 解析失败再尝试解密，避免把明文当密文解出乱码。
            JsonNode node;
            try {
                node = objectMapper.readTree(raw);
            } catch (RuntimeException notPlainJson) {
                node = objectMapper.readTree(cipher.decrypt(raw));
            }
            if (node.has("r")) {
                // 旧格式：完整条目
                final EntryDto dto = objectMapper.treeToValue(node, EntryDto.class);
                final Object response = "c".equals(dto.rt())
                        ? objectMapper.readValue(dto.r(), CachedStreamingResponse.class)
                        : dto.r();
                return new SemanticCacheEntry(dto.f(), dto.t(), response, dto.e(), dto.ps(), field);
            }
            final MetaDto meta = objectMapper.treeToValue(node, MetaDto.class);
            return new SemanticCacheEntry(meta.f(), meta.t(), null, meta.e(), meta.ps(), field);
        } catch (RuntimeException ex) {
            log.warn("语义缓存条目解码失败，跳过该条: {}", ex.toString());
            return null;
        }
    }

    private Object decodeBody(final String raw) {
        if (raw == null) {
            return null;
        }
        try {
            // 正文键是 #1708 起才有的形态，写入口已加密（失败时降级明文）。密文的
            // Base64 首字符可能恰好是 c/s，所以必须先尝试解密再判前缀，不能反过来。
            String json = raw;
            try {
                json = cipher.decrypt(raw);
            } catch (RuntimeException notCiphertext) {
                json = raw;
            }
            if (json.startsWith("c")) {
                return objectMapper.readValue(json.substring(1), CachedStreamingResponse.class);
            }
            if (json.startsWith("s")) {
                return json.substring(1);
            }
            // 旧版本正文没有前缀，按原名形态返回
            return json;
        } catch (RuntimeException ex) {
            log.warn("语义缓存正文解码失败，按未命中处理: {}", ex.toString());
            return null;
        }
    }

    private String buildKey(final String scope) {
        return KEY_PREFIX + scope;
    }

    private String bodyKey(final String scope, final String field) {
        return BODY_PREFIX + scope + ":" + field;
    }

    private Duration timeout() {
        final Duration configured = properties.getRedis().getTimeout();
        return configured == null || configured.isNegative() || configured.isZero()
                ? Duration.ofMillis(200) : configured;
    }

    private Duration ttlSeconds() {
        final Duration ttl = properties.getTtl();
        return ttl == null || ttl.isNegative() || ttl.isZero() ? Duration.ofMinutes(10) : ttl;
    }

    /** 元数据 JSON 的中间形状（f/t/e/ps=指纹/token 数/过期时刻/参数签名，rt=响应类型）。 */
    record MetaDto(long f, int t, long e, long ps, String rt) {
    }

    /** 旧格式条目 JSON 的中间形状（多一个 r=响应体）。 */
    record EntryDto(long f, int t, long e, long ps, String rt, String r) {
    }
}
