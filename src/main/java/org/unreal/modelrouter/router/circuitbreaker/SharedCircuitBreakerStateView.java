package org.unreal.modelrouter.router.circuitbreaker;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 跨副本熔断打开视图（#1462）.
 *
 * <p>熔断器本身是进程内的（{@link LockFreeCircuitBreaker} 的状态与失败计数都在本副本内存里），
 * 一个副本把实例打成 {@code OPEN} 时，其他副本仍在继续打这个实例 —— 这正是 #1462 描述的
 * 「放大故障」形态。本类只做一件事：记住「哪些实例被某个副本打开了、什么时候解除」，
 * 作为 {@link CircuitBreakerManager#canExecute} 在本地判定之外的第二道否决。</p>
 *
 * <p>拆成独立类是为了让判定逻辑能脱离 Spring 与 Redis 单测：远端快照的合并、过期清理、
 * 本地与远端信号的优先级都在纯内存里完成，网络 IO 留在管理器里 fail-open 处理。</p>
 *
 * <p><b>不做失败计数共享</b>：计数跨副本同步的写放大与延迟收益不匹配，且崩溃点的差异
 * 由各副本的本地计数天然覆盖；共享「打开/解除」信号足以阻止故障放大。</p>
 *
 * <p>线程安全：内部两张表都是 {@link ConcurrentHashMap}，读写不做全局加锁；
 * 单次判断可能看到新旧混合的视图，但每个条目都带自己的解除时刻，误判窗口不超过一次对账周期。</p>
 *
 * @since 3.9.4
 */
final class SharedCircuitBreakerStateView {

    /** 本副本打开的实例：熔断器键 → 解除时刻（epoch 毫秒）。 */
    private final Map<String, Long> localOpenUntil = new ConcurrentHashMap<>();

    /** 其他副本打开的实例：熔断器键 → 解除时刻（epoch 毫秒）。 */
    private final Map<String, Long> remoteOpenUntil = new ConcurrentHashMap<>();

    /** 标记本副本的熔断器已打开；键为空或时刻非法时忽略。 */
    void markLocalOpen(final String breakerKey, final long openUntilMillis) {
        if (breakerKey == null || breakerKey.isEmpty() || openUntilMillis <= 0L) {
            return;
        }
        localOpenUntil.put(breakerKey, openUntilMillis);
    }

    /** 本副本的该熔断器已恢复（重置或自然解除），不再对外发布。 */
    void clearLocal(final String breakerKey) {
        if (breakerKey != null) {
            localOpenUntil.remove(breakerKey);
        }
    }

    /**
     * 取出本副本仍未过期的打开条目（用于发布到共享存储），顺带清掉本地已过期的。
     */
    Map<String, Long> collectPublishable(final long now) {
        final Map<String, Long> result = new HashMap<>();
        localOpenUntil.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue() <= now);
        localOpenUntil.forEach(result::put);
        return result;
    }

    /** 管理端重置某个熔断器时清掉远端视图里的对应条目（#1577：重置后应立即恢复，而不是等对账）。 */
    void clearRemote(final String breakerKey) {
        if (breakerKey != null) {
            remoteOpenUntil.remove(breakerKey);
        }
    }

    /** 用一次远端快照替换远端视图；值缺失或已过期的条目直接丢弃。 */
    void updateRemote(final Map<String, Long> remoteSnapshot, final long now) {
        remoteOpenUntil.clear();
        if (remoteSnapshot == null || remoteSnapshot.isEmpty()) {
            return;
        }
        remoteSnapshot.forEach((key, openUntil) -> {
            if (key != null && !key.isEmpty() && openUntil != null && openUntil > now) {
                remoteOpenUntil.put(key, openUntil);
            }
        });
    }

    /** 该熔断器在任一副本视图里是否仍处于打开态。 */
    boolean isOpen(final String breakerKey, final long now) {
        if (breakerKey == null || breakerKey.isEmpty()) {
            return false;
        }
        if (isStillOpen(localOpenUntil, breakerKey, now)) {
            return true;
        }
        return isStillOpen(remoteOpenUntil, breakerKey, now);
    }

    /** 远端视图里是否仍有打开条目（供「是否需要再对账」之类判断，暂未使用）。 */
    boolean hasRemoteOpen(final long now) {
        remoteOpenUntil.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue() <= now);
        return !remoteOpenUntil.isEmpty();
    }

    /** 清空全部视图（清空全部熔断器时调用）。 */
    void clearAll() {
        localOpenUntil.clear();
        remoteOpenUntil.clear();
    }

    private static boolean isStillOpen(final Map<String, Long> view,
                                       final String breakerKey, final long now) {
        final Long openUntil = view.get(breakerKey);
        if (openUntil == null) {
            return false;
        }
        if (openUntil > now) {
            return true;
        }
        view.remove(breakerKey, openUntil);
        return false;
    }
}
