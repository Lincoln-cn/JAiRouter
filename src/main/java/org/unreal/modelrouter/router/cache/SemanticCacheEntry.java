package org.unreal.modelrouter.router.cache;

/**
 * 语义缓存条目（issue #1002：从 {@link SemanticCacheService} 的内部 record 提升为公共类型，
 * 供 {@link SemanticCacheStore} 的内存 / Redis 两种实现共用）。
 *
 * <p>issue #1708 起多了 {@code id}：Redis 后端只把元数据（指纹、token 数、过期时刻、
 * 参数签名、响应形态）放进候选集，响应正文单独存放、命中后再取 —— 否则每次查找都要把
 * 整个 scope 的响应体拉回来解码，成本随条目数与正文大小线性上升。内存后端与旧格式条目
 * 的 {@code id} 为 {@code null}，响应正文已在 {@code response} 里。</p>
 *
 * @param fingerprint     请求文本整体的 SimHash 指纹
 * @param tokens          归一化文本的 token 数（相似度判定的第二维）
 * @param response        待复用的响应值（String 或 {@link CachedStreamingResponse}）；
 *                        Redis 候选集里为 {@code null}（命中后由
 *                        {@link SemanticCacheStore#loadResponse} 按需取回）
 * @param expireAt        过期时间戳（epoch ms）
 * @param paramsSignature 采样参数签名（issue #1350）：只有签名相同才允许按相似度命中。
 *                        SimHash 对「长请求里改一个 {@code max_tokens}」几乎无感，
 *                        不设这道门会把不同采样参数的请求判成等价。{@code 0} 表示未记录签名
 *                        （issue #1350 之前的旧条目，或非 JSON 纯文本写入）；issue #1372 起
 *                        这类条目不再被带签名的 JSON 请求命中 —— 缺签名就无法判定流式/非流式
 *                        响应形态，跨形态命中会把完整非流式 JSON 当 SSE 回放，随 TTL 自然淘汰
 * @param id              Redis 后端的条目标识（field）；内存后端与旧格式为 {@code null}
 * @since v3.8.0
 */
public record SemanticCacheEntry(long fingerprint, int tokens, Object response, long expireAt,
                                 long paramsSignature, String id) {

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
        this(fingerprint, tokens, response, expireAt, 0L, null);
    }

    /**
     * 兼容构造器：五参数、无后端标识（内存后端与旧格式条目）.
     *
     * @param fingerprint     SimHash 指纹
     * @param tokens          token 数
     * @param response        响应值
     * @param expireAt        过期时间戳
     * @param paramsSignature 采样参数签名
     */
    public SemanticCacheEntry(final long fingerprint, final int tokens, final Object response, final long expireAt,
                              final long paramsSignature) {
        this(fingerprint, tokens, response, expireAt, paramsSignature, null);
    }

    /**
     * 换一个响应体、其余字段不变（Redis 后端命中后回填正文用）.
     *
     * @param newResponse 响应体
     * @return 新条目
     */
    public SemanticCacheEntry withResponse(final Object newResponse) {
        return new SemanticCacheEntry(fingerprint, tokens, newResponse, expireAt, paramsSignature, id);
    }
}
