package org.unreal.modelrouter.router.config;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.cluster.ClusterEventBus;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.router.model.TagsHeaderProperties;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;

import java.util.Objects;

/**
 * 标签头准入配置的跨副本同步（issue #1776）。
 *
 * <p><b>要解决的问题</b>：配置写进共享库后只有写入副本改内存，其它副本继续用旧值——
 * 管理面显示新配置、选路走旧配置，表现为「改了不生效，重启才生效」。</p>
 *
 * <p><b>怎么解决</b>：写入方落库成功后广播一条集群事件，订阅方收到后立即重读；
 * 事件丢失、或 Redis 未启用（{@link ClusterEventBus} 退化为空实现）时，
 * {@code sync-interval-ms} 轮询兜底（默认 30 秒），不会漏更新。</p>
 *
 * <p><b>为什么不能只按 {@code updatedAt} 判断</b>：该 key 走的是
 * {@link org.unreal.modelrouter.persistence.store.StoreManager#saveConfig}，它更新
 * {@code is_latest} 行、不递增版本号，记录里只有一个写入方生成的墙钟时间戳。
 * 副本时钟有快慢（issue #1806）：写入方时钟落后的副本会生成比本副本水位更小的
 * {@code updatedAt}，只比较时间戳会让这条更新永远被跳过。因此判定改为
 * 「内容变了就应用」，{@code updatedAt} 只在内容相同时用来跳过重复日志。</p>
 *
 * @since 3.10.0
 */
@Component
public class TagsHeaderConfigSyncService {

    /** 配置变更事件的逻辑通道名。 */
    public static final String CHANNEL = "router.tags-header.changed";

    /** 兜底轮询间隔的下限（毫秒，#1824）：防止配置成 0 或极小值让轮询空转刷库. */
    public static final long MIN_POLL_INTERVAL_MS = 1_000L;

    private static final Logger log = LoggerFactory.getLogger(TagsHeaderConfigSyncService.class);

    private final TagsHeaderConfigStore store;
    private final TagsHeaderProperties properties;
    private final ClusterEventBus clusterEventBus;

    /** 本副本已应用的更新时间；{@code -1} 表示尚未从存储读到任何记录。 */
    private volatile long appliedUpdatedAt = -1L;

    private volatile Disposable subscription;

    public TagsHeaderConfigSyncService(final TagsHeaderConfigStore store,
                                       final TagsHeaderProperties properties,
                                       final ClusterEventBus clusterEventBus) {
        this.store = store;
        this.properties = properties;
        this.clusterEventBus = clusterEventBus;
    }

    /**
     * 订阅其它副本的变更事件；事件总线未启用时得到空流，不产生副作用.
     */
    @PostConstruct
    public void subscribeClusterEvents() {
        subscription = clusterEventBus.subscribe(CHANNEL)
                .publishOn(Schedulers.boundedElastic())
                .subscribe(event -> {
                    log.info("收到其它副本的标签头配置变更（来源 {}），立即重读", event.sourceInstance());
                    pullFromStore();
                }, error -> log.warn("标签头配置事件订阅异常，退化为轮询：{}", error.getMessage()));
    }

    @PreDestroy
    public void unsubscribeClusterEvents() {
        final Disposable current = subscription;
        if (current != null && !current.isDisposed()) {
            current.dispose();
        }
    }

    /**
     * 启动完成后用持久化值覆盖 yml 默认值.
     *
     * <p>放在 {@link ApplicationReadyEvent} 而不是 {@code @PostConstruct}：此时数据库与
     * store 已就绪；装配顺序不满足时，轮询兜底会在下一个周期补齐。</p>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void applyOnStartup() {
        pullFromStore();
    }

    /**
     * 兜底轮询：没有事件加速（或事件丢失）时，在 {@code sync-interval-ms} 内收敛到最新.
     *
     * <p>间隔经 {@link #effectivePollIntervalMs(long)} 钳到下限（#1824）：配置成 0 或更小的
     * 值不会让轮询线程空转。</p>
     */
    @Scheduled(
            fixedDelayString = "#{T(org.unreal.modelrouter.router.config.TagsHeaderConfigSyncService)"
                    + ".effectivePollIntervalMs(${jairouter.routing.tags-header.sync-interval-ms:30000})}",
            initialDelayString = "#{T(org.unreal.modelrouter.router.config.TagsHeaderConfigSyncService)"
                    + ".effectivePollIntervalMs(${jairouter.routing.tags-header.sync-interval-ms:30000})}",
            scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void poll() {
        pullFromStore();
    }

    /**
     * 把配置的轮询间隔钳到下限（供 {@code @Scheduled} 的 SpEL 与单测共用）.
     */
    public static long effectivePollIntervalMs(final long configured) {
        return Math.max(MIN_POLL_INTERVAL_MS, configured);
    }

    /**
     * 从存储拉一次：内容变了就应用，内容相同且时间戳没有前进则跳过.
     *
     * <p>「内容变了就应用」是对 #1806 的处置：{@code updatedAt} 是写入方的墙钟，
     * 副本间时钟有快慢，只比时间戳会让时钟落后副本写入的更新永远被跳过。</p>
     */
    public synchronized void pullFromStore() {
        store.load().ifPresent(snapshot -> {
            final boolean sameContent = snapshot.enabled() == properties.isEnabled()
                    && Objects.equals(normalizePrefix(snapshot.allowedPrefix()),
                            normalizePrefix(properties.getAllowedPrefix()));
            if (sameContent && snapshot.updatedAt() <= appliedUpdatedAt) {
                return;
            }
            properties.setEnabled(snapshot.enabled());
            properties.setAllowedPrefix(snapshot.allowedPrefix());
            appliedUpdatedAt = snapshot.updatedAt();
            log.info("标签头配置已同步：enabled={}, allowedPrefix='{}', updatedBy={}",
                    snapshot.enabled(), snapshot.allowedPrefix(), snapshot.updatedBy());
        });
    }

    private static String normalizePrefix(final String prefix) {
        return prefix == null ? "" : prefix;
    }

    /**
     * 本副本已应用的更新时间（毫秒）；{@code -1} 表示尚未从存储读到记录.
     */
    public long getAppliedUpdatedAt() {
        return appliedUpdatedAt;
    }

    /**
     * 写操作落库后广播给其它副本；事件总线未启用时是空操作.
     */
    public void publishChanged() {
        clusterEventBus.publish(CHANNEL, "{}");
    }
}
