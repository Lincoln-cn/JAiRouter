package org.unreal.modelrouter.common.scheduling;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.util.InstanceIdentity;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 定时任务的**跨副本排他锁**。
 *
 * <p>多副本部署下，{@code @Scheduled} 任务会在每个副本各执行一遍。对于删除过期数据这类
 * **幂等**任务，重复执行无害；但对于**副作用可被外部观测**的任务（发告警、出日报、
 * 落归档文件、发轮换通知），重复执行会产生重复告警与重复产物。本组件为后者提供排他。</p>
 *
 * <h2>设计取舍</h2>
 * <ul>
 *   <li><b>默认不主动释放锁，靠 TTL 过期；确实需要提前放锁时用 {@link #release}。</b>
 *       任务按固定周期触发，持锁到租约到期最多让下一个周期被跳过，这是无害的。
 *       而「执行完主动删锁」必须用 compare-and-delete，否则会误删其他副本刚取到的锁——
 *       {@link #release} 即按此实现（只删 value 仍是本副本标识的锁），因此可以放心在
 *       {@code finally} 里调用。调用方只需传入触发周期，租约由本组件按周期推导（见 {@code leaseOf}）。</li>
 *   <li><b>Redis 不可用时 fail-open（返回可执行）。</b>这些任务多为清理与巡检，若因 Redis 不可用
 *       而长期不执行，后果（数据无限增长、无人巡检）比重复执行更严重；且这正是当前单实例下的行为。
 *       降级时会告警，便于运维发现。</li>
 *   <li><b>未配置 Redis 时等价于单实例</b>——直接放行，行为与引入本组件前完全一致。</li>
 * </ul>
 *
 * <p>开关：{@code jairouter.scheduling.distributed-lock.enabled}（默认 {@code true}），
 * 置 {@code false} 可完全回退到「每个副本各跑一遍」的旧行为。</p>
 *
 * @author JAiRouter Team
 * @since 3.2.3
 */
@Slf4j
@Component
public class ScheduledTaskLock {

    /** 锁 key 前缀。 */
    private static final String KEY_PREFIX = "jairouter:sched:lock:";

    /** 取锁调用的阻塞上限，避免 Redis 抖动拖住调度线程。 */
    private static final Duration ACQUIRE_TIMEOUT = Duration.ofSeconds(2);

    /** 续租用的共享调度器（守护线程）：只在真正取到锁并返回租约时使用。 */
    private static final ScheduledExecutorService RENEWER = Executors.newScheduledThreadPool(2, r -> {
        Thread thread = new Thread(r, "sched-lock-renewer");
        thread.setDaemon(true);
        return thread;
    });

    private final ObjectProvider<ReactiveStringRedisTemplate> redisProvider;

    private final boolean enabled;

    /** 降级告警只打一次，避免每分钟刷屏。 */
    private final AtomicBoolean degradedWarned = new AtomicBoolean();

    public ScheduledTaskLock(final ObjectProvider<ReactiveStringRedisTemplate> redisProvider,
                             @Value("${jairouter.scheduling.distributed-lock.enabled:true}")
                             final boolean enabled) {
        this.redisProvider = redisProvider;
        this.enabled = enabled;
    }

    /**
     * 尝试取得该任务名的排他锁。
     *
     * @param taskName 任务名（同名的任务共用一把锁）
     * @param period   该任务的**触发周期**；实际租约取 {@code period} 的 90%
     * @return {@code true} 表示可以执行；{@code false} 表示其他副本正在执行，本次应跳过并直接 return
     */
    public boolean tryAcquire(final String taskName, final Duration period) {
        if (!enabled) {
            return true;
        }
        ReactiveStringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            warnDegradedOnce("未配置 Redis 客户端");
            return true;
        }
        Duration lease = leaseOf(period);
        try {
            boolean acquired = Boolean.TRUE.equals(
                    redis.opsForValue()
                            .setIfAbsent(KEY_PREFIX + taskName, InstanceIdentity.id(), lease)
                            .blockOptional(ACQUIRE_TIMEOUT)
                            .orElse(null));
            if (!acquired) {
                log.debug("定时任务 {} 由其他副本执行中，本副本跳过", taskName);
            }
            return acquired;
        } catch (Exception e) {
            // fail-open：宁可重复执行，也不要因 Redis 故障让清理/巡检长期停摆
            warnDegradedOnce("取锁异常（" + e.getClass().getSimpleName() + "）");
            return true;
        }
    }

    /**
     * 取得该任务名的排他锁，并返回可续租的租约句柄（#1872）。
     *
     * <p>与 {@link #tryAcquire} 的区别：租约句柄在持有期间由后台看门狗按租约的 1/3 周期续租
     * （Lua compare-and-expire，只有锁仍归本副本时才延长 TTL），因此执行时间超过
     * {@code period} 的长任务不会在执行途中失去排他性。调用方必须在任务结束时
     * {@link Lease#close() close()}（try-with-resources 或 Reactive 的 {@code doFinally}），
     * 否则看门狗会一直续租下去。</p>
     *
     * @param taskName 任务名（与 {@link #tryAcquire} 用同一个名字）
     * @param period   该任务的**触发周期**；初始租约取 {@code period} 的 90%
     * @return 取到锁时返回租约句柄；其他副本持有时返回 {@code null}（本次应跳过）；
     *         未配置 Redis / 开关关闭 / Redis 异常时为 fail-open 的空租约
     */
    public Lease acquire(final String taskName, final Duration period) {
        if (!enabled) {
            return Lease.NOOP;
        }
        ReactiveStringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            warnDegradedOnce("未配置 Redis 客户端");
            return Lease.NOOP;
        }
        Duration lease = leaseOf(period);
        String token = InstanceIdentity.id() + ":" + UUID.randomUUID();
        try {
            boolean acquired = Boolean.TRUE.equals(
                    redis.opsForValue()
                            .setIfAbsent(KEY_PREFIX + taskName, token, lease)
                            .blockOptional(ACQUIRE_TIMEOUT)
                            .orElse(null));
            if (!acquired) {
                log.debug("定时任务 {} 由其他副本执行中，本副本跳过", taskName);
                return null;
            }
            return new Lease(taskName, redis, lease, token);
        } catch (RuntimeException e) {
            // fail-open：宁可重复执行，也不要因 Redis 故障让清理/巡检长期停摆
            warnDegradedOnce("取锁异常（" + e.getClass().getSimpleName() + "）");
            return Lease.NOOP;
        }
    }

    /**
     * 由触发周期推导租约：取周期的 90%（至少 1 秒）。
     *
     * <p>不能等于周期——各副本的触发时刻几乎相同，若租约恰好等于周期，下一个周期取锁时会
     * 与本次租约到期赛跑；也不能太短，否则同一周期内其他副本会重新取到锁。</p>
     */
    private static Duration leaseOf(final Duration period) {
        Duration lease = period.multipliedBy(9).dividedBy(10);
        return lease.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : lease;
    }

    /**
     * 释放锁用的 compare-and-delete 脚本：只有锁仍归本副本（value 是本副本标识）才删除。
     *
     * <p>不能用无条件 {@code DEL}：租约可能在任务执行期间到期，此时别的副本已取到锁，
     * 无条件删除会把别人的锁误删掉。</p>
     */
    private static final String RELEASE_SCRIPT = String.join("\n",
            "if redis.call('GET', KEYS[1]) == ARGV[1] then",
            "    return redis.call('DEL', KEYS[1])",
            "else",
            "    return 0",
            "end");

    private static final RedisScript<Long> RELEASE = RedisScript.of(RELEASE_SCRIPT, Long.class);

    /**
     * 续租用的 compare-and-expire 脚本：只有锁仍归本副本（value 是本副本标识）才延长 TTL。
     * 不能无条件 PEXPIRE —— 锁可能已经过期并被其他副本取走。
     */
    private static final String RENEW_SCRIPT = String.join("\n",
            "if redis.call('GET', KEYS[1]) == ARGV[1] then",
            "    return redis.call('PEXPIRE', KEYS[1], ARGV[2])",
            "else",
            "    return 0",
            "end");

    private static final RedisScript<Long> RENEW = RedisScript.of(RENEW_SCRIPT, Long.class);

    /**
     * 释放本副本持有的排他锁（compare-and-delete）。
     *
     * <p>供任务在 {@code finally} 里调用，让同一个触发周期内其他副本可以立即接管，
     * 而不必等租约到期。<b>只在真正取到锁时才需要调用</b>；锁已不在本副本名下（租约过期后
     * 被他人取走）时本方法是无害的空操作。</p>
     *
     * <p>Redis 不可用或释放异常时 fail-open：锁会在租约到期后自动过期，不影响正确性，
     * 只告警一次。</p>
     *
     * @param taskName 任务名（与 {@link #tryAcquire} 用同一个名字）
     */
    public void release(final String taskName) {
        if (!enabled) {
            return;
        }
        ReactiveStringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            Long deleted = redis.execute(RELEASE,
                            List.of(KEY_PREFIX + taskName), List.of(InstanceIdentity.id()))
                    .next()
                    .blockOptional(ACQUIRE_TIMEOUT)
                    .orElse(null);
            if (!Long.valueOf(1L).equals(deleted)) {
                log.debug("定时任务 {} 的锁已不在本副本名下，无需释放", taskName);
            }
        } catch (RuntimeException e) {
            // fail-open：锁会在租约到期后自动过期，释放失败不影响正确性
            // （Reactive Redis 的失败全部是运行时异常，捕获 RuntimeException 即可，
            //  不用 catch(Exception) —— 那会触发 BareCatchCeilingTest 的裸捕获守卫）
            warnDegradedOnce("释放锁异常（" + e.getClass().getSimpleName() + "）");
        }
    }

    private void warnDegradedOnce(final String reason) {
        if (degradedWarned.compareAndSet(false, true)) {
            log.warn("定时任务排他锁已降级为单副本语义：{}。多副本部署下，"
                    + "带外部副作用的任务（告警/日报/归档/轮换通知）可能被每个副本各执行一次。"
                    + "详见 docs 的「多副本」说明。", reason);
        } else {
            log.debug("定时任务排他锁降级（已告警过）：{}", reason);
        }
    }

    /**
     * 定时任务排他锁的租约句柄（#1872）。
     *
     * <p>持有期间后台看门狗会周期性续租，任务结束时调用 {@link #close()} 停止续租并
     * compare-and-delete 释放锁。锁被其他副本接管（续租返回 0）时看门狗自行停止续租。</p>
     */
    public static class Lease implements AutoCloseable {

        /** 降级路径返回的空租约：不续租、不释放。 */
        private static final Lease NOOP = new Lease(null, null, null, null);

        private final String taskName;
        private final ReactiveStringRedisTemplate redis;
        private final Duration lease;
        /** 本次租约的唯一 token：续租/释放只认它，避免旧租约误删/误续同副本新取得的锁。 */
        private final String token;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile ScheduledFuture<?> renewal;

        private Lease(final String taskName, final ReactiveStringRedisTemplate redis,
                      final Duration lease, final String token) {
            this.taskName = taskName;
            this.redis = redis;
            this.lease = lease;
            this.token = token;
            if (redis != null) {
                long intervalMs = Math.max(100L, lease.toMillis() / 3);
                this.renewal = RENEWER.scheduleWithFixedDelay(
                        this::renew, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
            }
        }

        private void renew() {
            if (redis == null || closed.get()) {
                return;
            }
            try {
                Long renewed = redis.execute(RENEW,
                                List.of(KEY_PREFIX + taskName),
                                List.of(token, String.valueOf(lease.toMillis())))
                        .next()
                        .blockOptional(ACQUIRE_TIMEOUT)
                        .orElse(null);
                if (!Long.valueOf(1L).equals(renewed)) {
                    log.warn("定时任务 {} 的租约已到期或被其他副本接管，停止续租", taskName);
                    cancelRenewal();
                }
            } catch (RuntimeException e) {
                // 续租失败不终止任务：锁可能仍在，下一轮继续尝试
                log.debug("定时任务 {} 续租异常（下轮重试）: {}", taskName, e.toString());
            }
        }

        private void cancelRenewal() {
            ScheduledFuture<?> future = renewal;
            if (future != null) {
                future.cancel(false);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (redis == null) {
                return;
            }
            cancelRenewal();
            try {
                Long deleted = redis.execute(RELEASE,
                                List.of(KEY_PREFIX + taskName),
                                List.of(token))
                        .next()
                        .blockOptional(ACQUIRE_TIMEOUT)
                        .orElse(null);
                if (!Long.valueOf(1L).equals(deleted)) {
                    log.debug("定时任务 {} 的锁已不在本副本名下，无需释放", taskName);
                }
            } catch (RuntimeException e) {
                log.warn("定时任务 {} 释放锁异常，等待租约到期: {}", taskName, e.toString());
            }
        }
    }
}
