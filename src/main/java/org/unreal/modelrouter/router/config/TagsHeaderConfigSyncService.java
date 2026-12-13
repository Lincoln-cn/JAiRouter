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
import org.unreal.modelrouter.router.model.TagsHeaderProperties;
import reactor.core.Disposable;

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
 * <p><b>为什么按 {@code updatedAt} 而不是版本号判断</b>：该 key 走的是
 * {@link org.unreal.modelrouter.persistence.store.StoreManager#saveConfig}，它更新
 * {@code is_latest} 行、不递增版本号；而记录里自带写入时间戳，比较一次 long 即可，
 * 也不需要依赖具体存储实现的版本语义。</p>
 *
 * @since 3.10.0
 */
@Component
public class TagsHeaderConfigSyncService {

    /** 配置变更事件的逻辑通道名。 */
    public static final String CHANNEL = "router.tags-header.changed";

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
     */
    @Scheduled(fixedDelayString = "${jairouter.routing.tags-header.sync-interval-ms:30000}",
            initialDelayString = "${jairouter.routing.tags-header.sync-interval-ms:30000}")
    public void poll() {
        pullFromStore();
    }

    /**
     * 从存储拉一次：与上次应用的 {@code updatedAt} 相同则跳过.
     */
    public synchronized void pullFromStore() {
        store.load().ifPresent(snapshot -> {
            if (snapshot.updatedAt() <= appliedUpdatedAt) {
                return;
            }
            properties.setEnabled(snapshot.enabled());
            properties.setAllowedPrefix(snapshot.allowedPrefix());
            appliedUpdatedAt = snapshot.updatedAt();
            log.info("标签头配置已同步：enabled={}, allowedPrefix='{}', updatedBy={}",
                    snapshot.enabled(), snapshot.allowedPrefix(), snapshot.updatedBy());
        });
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
