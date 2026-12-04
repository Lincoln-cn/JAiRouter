package org.unreal.modelrouter.router.adapter.metrics;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 上游响应格式错误的「实例摘除」检测器（issue #1436）。
 *
 * <p>issue #1435（PR #1439）让「上游返回 200 但响应体不可解析」不再计入实例熔断失败，
 * 代价是这类故障不再触发熔断 —— 如果某个实例持续返回格式错误的响应（例如被 WAF 拦截页替换、
 * 或该实例的后端被替换成别的服务），它会被永久选中、每次都失败，而健康实例在旁边空转。</p>
 *
 * <p>本检测器补上这条通道，但**刻意不复用熔断器**，因为两者的判据不同：</p>
 * <ul>
 *   <li>熔断器回答「这个实例还活着吗」，按失败次数累计；</li>
 *   <li>本检测器回答「这个实例的响应格式是不是只它有问题」，必须做**全局对比**。</li>
 * </ul>
 *
 * <p>为什么必须全局对比：如果所有实例都返回格式错误的响应（最常见的原因是网关侧配置写错，
 * 例如误把一个 HTML 错误页当成上游响应），逐个摘除会把全部实例摘光，把「配置问题」放大成
 * 「全站 503」。所以只有当某个实例的格式错误次数**显著高于其他实例**时才摘除它，
 * 判据为 {@code count(self) >= threshold && count(self) >= ratio * count(second) + minExcess}。</p>
 *
 * <p>另外两类场景只告警不摘除：</p>
 * <ul>
 *   <li>窗口内只有它一个实例有格式错误（{@code distinct < 2}）—— 单实例部署时无法区分
 *       「该实例坏了」与「全局配置错了」，摘掉它就是摘掉全部能力；</li>
 *   <li>没有实例显著突出（各实例次数接近）—— 典型的就是全局配置错。</li>
 * </ul>
 *
 * <p>摘除是**软**的：只影响 {@link org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager#canExecute}
 * 的可用性判定，时长结束后自动恢复；期间若再次命中会续期。</p>
 *
 * @since v3.8.7
 */
@Component
public class UpstreamFormatAnomalyDetector {

    private static final Logger log = LoggerFactory.getLogger(UpstreamFormatAnomalyDetector.class);

    /** 按 adapterType 分组的窗口计数（key = adapterType）。 */
    private final Map<String, Group> groups = new ConcurrentHashMap<>();

    /** 已被摘除的实例（key = instanceId，value = 到期时间戳）。 */
    private final Map<String, Long> suspendedUntil = new ConcurrentHashMap<>();

    /** 告警限频（key = adapterType，value = 上次告警时间戳）。 */
    private final Map<String, Long> lastWarnAt = new ConcurrentHashMap<>();

    private volatile boolean enabled = true;
    private volatile int threshold = 20;
    private volatile long windowMillis = 60_000L;
    private volatile long isolationMillis = 300_000L;
    private volatile int ratioFactor = 2;
    private volatile int minExcess = 3;
    private volatile long warnIntervalMillis = 60_000L;

    /**
     * 是否启用格式错误摘除。
     *
     * @param enabled 默认 {@code true}
     */
    @Value("${jairouter.router.upstream-format-detection.enabled:true}")
    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 窗口内触发摘除的最小格式错误次数。
     *
     * @param threshold 默认 20
     */
    @Value("${jairouter.router.upstream-format-detection.threshold:20}")
    public void setThreshold(final int threshold) {
        this.threshold = threshold;
    }

    /**
     * 计数窗口长度（秒）。
     *
     * @param seconds 默认 60
     */
    @Value("${jairouter.router.upstream-format-detection.window-seconds:60}")
    public void setWindowSeconds(final long seconds) {
        this.windowMillis = Math.max(1L, seconds) * 1000L;
    }

    /**
     * 摘除时长（秒）。
     *
     * @param seconds 默认 300
     */
    @Value("${jairouter.router.upstream-format-detection.isolation-seconds:300}")
    public void setIsolationSeconds(final long seconds) {
        this.isolationMillis = Math.max(1L, seconds) * 1000L;
    }

    /**
     * 显著高于次高实例的倍数。
     *
     * @param factor 默认 2
     */
    @Value("${jairouter.router.upstream-format-detection.ratio:2}")
    public void setRatioFactor(final int factor) {
        this.ratioFactor = Math.max(1, factor);
    }

    /**
     * 显著高于次高实例的绝对差值。
     *
     * @param excess 默认 3
     */
    @Value("${jairouter.router.upstream-format-detection.min-excess:3}")
    public void setMinExcess(final int excess) {
        this.minExcess = Math.max(0, excess);
    }

    /**
     * 记录一次上游响应格式错误。
     *
     * <p>调用方是 {@link AdapterMetricsRecorder} 的 {@code UPSTREAM_FORMAT_ERROR} 分支，
     * 即指标 {@code jairouter_upstream_format_errors_total} 的同一个打点位置。</p>
     *
     * @param adapterType 适配器类型
     * @param instanceId  实例 ID
     */
    public void recordFormatError(final String adapterType, final String instanceId) {
        if (!enabled || adapterType == null || instanceId == null) {
            return;
        }
        final Group group = groups.computeIfAbsent(adapterType, key -> new Group());
        group.increment(instanceId, windowMillis);
        evaluate(adapterType, group);
    }

    /**
     * 判断某个实例当前是否因格式错误被摘除。
     *
     * @param instanceId 实例 ID
     * @return 是否处于摘除期
     */
    public boolean isSuspended(final String instanceId) {
        if (!enabled || instanceId == null) {
            return false;
        }
        final Long until = suspendedUntil.get(instanceId);
        if (until == null) {
            return false;
        }
        if (System.currentTimeMillis() >= until) {
            suspendedUntil.remove(instanceId, until);
            return false;
        }
        return true;
    }

    /**
     * 清空全部计数与摘除状态（仅测试与运维重置使用）。
     */
    public void reset() {
        groups.clear();
        suspendedUntil.clear();
        lastWarnAt.clear();
    }

    /**
     * 全局对比：只有某个实例显著高于其他实例时才摘除。
     *
     * <p>每记录一次就评估一次（而不是只在「该实例达到阈值」时评估）—— 否则先达到阈值的实例
     * 在对手计数还很低时会被判成「只有它一个」，而对手随后补齐也再也不会触发评估。</p>
     *
     * @param adapterType 适配器类型
     * @param group       该适配器下的计数分组
     */
    private void evaluate(final String adapterType, final Group group) {
        int distinct = 0;
        int max = 0;
        int second = 0;
        for (final Map.Entry<String, AtomicInteger> entry : group.counts.entrySet()) {
            final int value = entry.getValue().get();
            if (value <= 0) {
                continue;
            }
            distinct++;
            if (value > max) {
                second = max;
                max = value;
            } else if (value > second) {
                second = value;
            }
        }
        if (max < threshold) {
            return;
        }
        if (distinct < 2) {
            warnAtMostOnce(adapterType,
                    "上游响应格式错误集中，但窗口内只有 {} 一个实例有此类错误（adapter={}, 次数={}），"
                            + "无法区分实例故障与全局配置问题，本次不摘除",
                    firstKeyOf(group, max), adapterType, max);
            return;
        }
        for (final Map.Entry<String, AtomicInteger> entry : group.counts.entrySet()) {
            final int self = entry.getValue().get();
            if (self < threshold) {
                continue;
            }
            // 并列最高时 other 也是最高值 ⇒ 判据不成立 ⇒ 不摘除（典型全局配置错）
            final int other = self == max ? second : max;
            if (self >= ratioFactor * other + minExcess) {
                final String instanceId = entry.getKey();
                final long until = System.currentTimeMillis() + isolationMillis;
                final Long previous = suspendedUntil.get(instanceId);
                if (previous == null || previous < until) {
                    suspendedUntil.put(instanceId, until);
                    log.warn("上游响应格式错误显著集中于单个实例，摘除 {} 秒：adapter={}, instance={}, "
                                    + "窗口内 {} 次，其他实例最高 {} 次（阈值 {}，判据 >= {} * 次高 + {}）",
                            isolationMillis / 1000, adapterType, instanceId, self, other,
                            threshold, ratioFactor, minExcess);
                }
            } else {
                warnAtMostOnce(adapterType,
                        "上游响应格式错误较多但各实例接近（adapter={}, instance={}, 次数={}, 次高={}），"
                                + "疑似全局配置问题，本次不摘除",
                        adapterType, entry.getKey(), self, other);
            }
        }
    }

    /**
     * 取并列最高计数中的第一个实例 ID（仅用于日志措辞）。
     *
     * @param group 分组
     * @param max   最高计数
     * @return 实例 ID 或 {@code "?"}
     */
    private static String firstKeyOf(final Group group, final int max) {
        for (final Map.Entry<String, AtomicInteger> entry : group.counts.entrySet()) {
            if (entry.getValue().get() == max) {
                return entry.getKey();
            }
        }
        return "?";
    }

    /**
     * 同一适配器最多每 {@code warnIntervalMillis} 告警一次，避免每笔请求刷日志。
     *
     * @param adapterType 适配器类型
     * @param message     日志模板
     * @param args        模板参数
     */
    private void warnAtMostOnce(final String adapterType, final String message, final Object... args) {
        final long now = System.currentTimeMillis();
        final Long last = lastWarnAt.get(adapterType);
        if (last != null && now - last < warnIntervalMillis) {
            return;
        }
        lastWarnAt.put(adapterType, now);
        log.warn(message, args);
    }

    /**
     * 单个适配器下的窗口计数。
     */
    private static final class Group {

        private final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();

        private volatile long windowStart = System.currentTimeMillis();

        /**
         * 累加一次并返回窗口内累计次数（跨窗口时先清零）。
         *
         * @param instanceId   实例 ID
         * @param windowMillis 窗口长度
         * @return 窗口内累计次数
         */
        int increment(final String instanceId, final long windowMillis) {
            final long now = System.currentTimeMillis();
            if (now - windowStart >= windowMillis) {
                synchronized (this) {
                    if (now - windowStart >= windowMillis) {
                        counts.clear();
                        windowStart = now;
                    }
                }
            }
            return counts.computeIfAbsent(instanceId, key -> new AtomicInteger()).incrementAndGet();
        }

        /**
         * 读取某个实例的当前窗口计数。
         *
         * @param instanceId 实例 ID
         * @return 计数（不存在为 0）
         */
        int value(final String instanceId) {
            final AtomicInteger counter = counts.get(instanceId);
            return counter == null ? 0 : counter.get();
        }
    }
}
