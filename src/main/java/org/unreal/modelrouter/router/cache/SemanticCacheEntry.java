package org.unreal.modelrouter.router.cache;

/**
 * 语义缓存条目（issue #1002：从 {@link SemanticCacheService} 的内部 record 提升为公共类型，
 * 供 {@link SemanticCacheStore} 的内存 / Redis 两种实现共用）。
 *
 * @param fingerprint     请求文本整体的 SimHash 指纹
 * @param tokens          归一化文本的 token 数（相似度判定的第二维）
 * @param response        待复用的响应值（String 或 {@link CachedStreamingResponse}）
 * @param expireAt        过期时间戳（epoch ms）
 * @param paramsSignature 采样参数签名（issue #1350）：只有签名相同才允许按相似度命中。
 *                        SimHash 对「长请求里改一个 {@code max_tokens}」几乎无感，
 *                        不设这道门会把不同采样参数的请求判成等价。{@code 0} 表示未记录签名
 *                        （issue #1350 之前的旧条目，或非 JSON 纯文本写入）；issue #1372 起
 *                        这类条目不再被带签名的 JSON 请求命中 —— 缺签名就无法判定流式/非流式
 *                        响应形态，跨形态命中会把完整非流式 JSON 当 SSE 回放，随 TTL 自然淘汰
 * @since v3.8.0
 */
public record SemanticCacheEntry(long fingerprint, int tokens, Object response, long expireAt,
                                 long paramsSignature) {

    /**
     * 兼容构造器：不记录参数签名（{@code paramsSignature = 0}）.
     *
     * <p>保留它是为了既有调用方与测试能继续按四参数构造条目；新写入的条目一律走五参数版本。
     * 注意 issue #1372 之后，该构造器产出的条目（签名 = 0）不会被带签名的 JSON 请求命中，
     * 只在双方都无签名（纯文本）时参与相似度判定。</p>
     *
     * @param fingerprint SimHash 指纹
     * @param tokens      token 数
     * @param response    响应值
     * @param expireAt    过期时间戳
     */
    public SemanticCacheEntry(final long fingerprint, final int tokens, final Object response, final long expireAt) {
        this(fingerprint, tokens, response, expireAt, 0L);
    }
}
