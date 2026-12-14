package org.unreal.modelrouter.router.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 调用方标签头准入配置的持久化（issue #1776）。
 *
 * <p>管理员在控制台改的 {@code jairouter.routing.tags-header} 原先只写在本副本内存里：
 * 重启回退到 yml，多副本各记各的。这里把它存进 {@link StoreManager} 的独立 key，
 * 启动时覆盖 yml 默认值、写操作后广播给其它副本。</p>
 *
 * <p><b>为什么用独立 key 而不是写回 {@code application.yml}</b>：运行时改配置文件会让
 * 「配置来源」变成两个（文件 + 数据库），且容器内文件系统通常只读；独立 key 与
 * {@code pool_definitions}、{@code security.api-keys} 同属「运行时配置面」。</p>
 *
 * @since 3.10.0
 */
@Component
public class TagsHeaderConfigStore {

    /** 存储 key。 */
    public static final String STORE_KEY = "router.tags-header";

    private static final Logger log = LoggerFactory.getLogger(TagsHeaderConfigStore.class);

    private final StoreManager storeManager;

    public TagsHeaderConfigStore(final StoreManager storeManager) {
        this.storeManager = storeManager;
    }

    /**
     * 持久化的标签头配置快照。
     *
     * @param enabled       是否接受调用方标签头参与选路
     * @param allowedPrefix 调用方可用的键前缀；空串表示不隔离
     * @param updatedAt     最近一次写入时间（epoch 毫秒），供跨副本判断是否需要重读
     * @param updatedBy     最近一次写入的操作者（用户名；未知时为 {@code null}）
     */
    public record Snapshot(boolean enabled, String allowedPrefix, long updatedAt, String updatedBy) {
    }

    /** 持久化配置的读取来源（#1824）：区分「从没配过」与「读不出来」. */
    public enum Source {
        /** 存储里有合法记录 */
        PERSISTED,
        /** 存储里没有记录，仍用 yml 默认值 */
        DEFAULT,
        /** 存储里有记录但读取/解析失败（结构不完整、字段取值非法） */
        UNREADABLE
    }

    /** 读取结果：快照（不存在或不可读时为空）与来源. */
    public record LoadOutcome(Optional<Snapshot> snapshot, Source source) {
        static LoadOutcome absent() {
            return new LoadOutcome(Optional.empty(), Source.DEFAULT);
        }

        static LoadOutcome unreadable() {
            return new LoadOutcome(Optional.empty(), Source.UNREADABLE);
        }
    }

    /**
     * 读取持久化配置；没有记录或读取/解析失败时返回空（需要区分来源时用 {@link #loadOutcome()}）。
     */
    public Optional<Snapshot> load() {
        return loadOutcome().snapshot();
    }

    /**
     * 读取持久化配置并返回来源（#1824）.
     *
     * <p>与控制台 GET 的 {@code source} 字段对应：存储无记录 = {@link Source#DEFAULT}；
     * 读取异常、结构不完整或字段取值非法 = {@link Source#UNREADABLE}（打 warn，且不回退
     * 成「从未配置」——那样运维会以为配置丢了而不是读坏了）。</p>
     */
    public LoadOutcome loadOutcome() {
        final Map<String, Object> raw;
        try {
            raw = storeManager.getConfig(STORE_KEY);
        } catch (RuntimeException e) {
            log.warn("读取标签头配置失败，按不可读处理（不回退 yml 默认值）：{}", e.getMessage());
            return LoadOutcome.unreadable();
        }
        if (raw == null || raw.isEmpty()) {
            return LoadOutcome.absent();
        }
        final Boolean enabled = asBoolean(raw.get("enabled"));
        final Object prefix = raw.get("allowedPrefix");
        if (enabled == null || !(prefix instanceof String prefixText)) {
            log.warn("标签头配置结构不完整或取值非法（enabled={}，allowedPrefix={}），按不可读处理",
                    raw.get("enabled"), prefix);
            return LoadOutcome.unreadable();
        }
        final Object by = raw.get("updatedBy");
        final Snapshot snapshot = new Snapshot(enabled, prefixText,
                asLong(raw.get("updatedAt")), by == null ? null : String.valueOf(by));
        return new LoadOutcome(Optional.of(snapshot), Source.PERSISTED);
    }

    /**
     * 写入持久化配置。写失败时抛 {@link RuntimeException}，由调用方决定是否回滚内存值。
     *
     * @return 写入后的快照（含本次生成的 {@code updatedAt}）
     */
    public Snapshot save(final boolean enabled, final String allowedPrefix, final String updatedBy) {
        final long now = System.currentTimeMillis();
        final Map<String, Object> config = new LinkedHashMap<>();
        config.put("enabled", enabled);
        config.put("allowedPrefix", allowedPrefix == null ? "" : allowedPrefix);
        config.put("updatedAt", now);
        config.put("updatedBy", updatedBy == null ? "unknown" : updatedBy);
        storeManager.saveConfig(STORE_KEY, config);
        return new Snapshot(enabled, (String) config.get("allowedPrefix"), now,
                (String) config.get("updatedBy"));
    }

    private static Boolean asBoolean(final Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            final String trimmed = s.trim();
            if ("true".equalsIgnoreCase(trimmed)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static long asLong(final Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                log.warn("标签头配置 updatedAt 不是数字（'{}'），按 0 处理", s);
                return 0L;
            }
        }
        if (value != null) {
            log.warn("标签头配置 updatedAt 类型非法（{}），按 0 处理", value);
        }
        return 0L;
    }
}
