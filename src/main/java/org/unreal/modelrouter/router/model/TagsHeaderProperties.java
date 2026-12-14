package org.unreal.modelrouter.router.model;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 请求级标签路由（{@code X-JAiRouter-Tags}）的准入配置面.
 *
 * <p>该 header 让调用方在<b>自己可见的维度</b>上圈选实例（例如「只要 A100 的实例」）。
 * 它同时是一条路由输入：调用方可以借此把请求推到特定实例上。本配置把这条件收窄成
 * 「可开关 + 命名空间隔离」：</p>
 *
 * <ul>
 *   <li>{@link #enabled} = false 时整个 header 被忽略，路由只看规则与服务配置；</li>
 *   <li>{@link #allowedPrefix} 非空时，header 里的键必须带该前缀才生效，
 *       前缀在匹配前被剥掉 —— 客户端写 {@code x-region=us-west} 即匹配实例标签
 *       {@code region: us-west}。</li>
 * </ul>
 *
 * <p><b>为什么要有命名空间</b>：网关内部维度（{@code provider}、{@code model} 等）也会
 * 写进实例标签。不隔离时，调用方只要发一条 header 就能按内部维度挑实例；隔离后
 * 内部维度对客户端不可见，只对管理员配置的规则（{@code TARGET_TAGS}）可见。</p>
 *
 * <p>规则侧不受本配置影响：{@code TARGET_TAGS} 是管理员配置，前缀与总闸只作用于
 * 调用方自带的 header。</p>
 *
 * <p>本类同时是运行时配置的载体（issue #1776）：控制台改的 enabled / allowed-prefix
 * 会持久化到独立 key 并在副本间同步，启动时覆盖本文件的默认值。</p>
 *
 * @since 3.9.5
 */
@Component
@ConfigurationProperties(prefix = "jairouter.routing.tags-header")
public class TagsHeaderProperties {

    /** 是否接受调用方 {@code X-JAiRouter-Tags} 参与选路；默认开启（保持既有部署行为）。 */
    private volatile boolean enabled = true;

    /**
     * 调用方可用的键前缀；前缀在匹配前被剥掉。
     *
     * <p>默认 {@code x-}；置空（空串）表示不做命名空间隔离、接受任意键 —— 仅建议在
     * 完全信任调用方的内网环境使用。</p>
     */
    private volatile String allowedPrefix = "x-";

    /**
     * 多副本兜底轮询间隔（毫秒）；集群事件通道未启用、或事件丢失时靠它收敛。
     *
     * <p>不是持久化项：它是部署参数，运行时改控制台的配置不会覆盖它。</p>
     *
     * <p>下限 {@link #MIN_SYNC_INTERVAL_MS}（issue #1824）：配置成 0 或极小值会让轮询线程
     * 空转刷库，读写锁争用下把配置读取打成热点；绑定到更小的值会被钳到下限。</p>
     */
    private long syncIntervalMs = 30_000L;

    /** 兜底轮询间隔的下限（毫秒）。 */
    public static final long MIN_SYNC_INTERVAL_MS = 1_000L;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
    }

    public String getAllowedPrefix() {
        return allowedPrefix;
    }

    public void setAllowedPrefix(final String allowedPrefix) {
        this.allowedPrefix = allowedPrefix;
    }

    public long getSyncIntervalMs() {
        return syncIntervalMs;
    }

    public void setSyncIntervalMs(final long syncIntervalMs) {
        this.syncIntervalMs = Math.max(MIN_SYNC_INTERVAL_MS, syncIntervalMs);
    }
}
