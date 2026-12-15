package org.unreal.modelrouter.config.core;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * v2.9.9: 响应缓存配置属性.
 *
 * <p>配置 LLM 完整响应缓存（Response Cache）的各项参数。
 * 默认全部关闭/保守值，缓存为纯增量 opt-in 能力，不改变任何默认行为。
 *
 * @author JAiRouter Team
 * @since 2.9.9
 */
@Data
@ConfigurationProperties(prefix = "jairouter.response-cache")
public final class ResponseCacheProperties {

    /**
     * 是否启用响应缓存（默认关闭，opt-in）
     */
    private volatile boolean enabled = false;

    /**
     * 缓存条目有效期（默认 1h，对齐 liteLLM 默认）
     */
    private volatile Duration ttl = Duration.ofHours(1);

    /**
     * 缓存最大条目数（默认 10000）
     */
    private int maxSize = 10000;

    /**
     * 仅缓存确定性请求（chat: 显式 temperature==0 且 n==1/null；默认 true）.
     *
     * <p>#723: 未显式指定 temperature 视为随机采样（协议缺省 1.0），不缓存。
     */
    private volatile boolean onlyDeterministic = true;

    /**
     * 跳过流式请求（默认 true；P0 仅支持非流式缓存）
     */
    private volatile boolean skipStreaming = true;

    /**
     * 租户内 user 隔离粒度（#1730，默认 {@code optional}）：
     * <ul>
     *   <li>{@code optional} —— 键含「租户键 + 请求体 {@code user}（存在时）」，
     *       即既往行为：同 Key 下带 {@code user} 的请求互相隔离，不带的共享</li>
     *   <li>{@code strict} —— 必须带 {@code user} 才缓存，缺失直接不缓存（更严格）</li>
     *   <li>{@code off} —— 忽略 {@code user}，同 Key 下全部共享（更宽松）</li>
     * </ul>
     *
     * <p>注意这是<b>新增开关</b>，默认值与改动前逐字节一致 —— 改了它才会改变命中面。
     * 非法值按 {@code optional} 处理（缓存处于请求热路径，不因写错配置报错）。</p>
     *
     * <p>键名用 {@code user-isolation} 而不是 {@code scope}，是为避免与本仓语义缓存里的
     * {@code scope}（L1/L2/L3 匹配层级，见 {@code SemanticCacheScope}）混淆 —— 两者含义无关。</p>
     */
    private volatile String userIsolation = "optional";
}
