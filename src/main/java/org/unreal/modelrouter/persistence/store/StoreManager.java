package org.unreal.modelrouter.persistence.store;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.function.UnaryOperator;

/**
 * 存储管理器接口
 * v1.5.1: 简化为只支持基本配置操作
 */
public interface StoreManager {

    /**
     * 保存配置。
     *
     * <p><b>契约：把 {@code config} 原样落库，包含空表。</b>「空表」是合法且必要的输入 ——
     * 上层普遍是 {@code loadAll() → removeIf() → saveAll()}，把集合删空时就传空表；
     * 若某个实现把空表当成「无内容、跳过」，删除最后一个条目就会静默不生效
     * （接口仍报成功、条目复活），见 {@code JpaStoreManager.saveConfig} 的历史注释与
     * {@code JpaStoreManagerTest} 的回归守卫。要表达「清除该键」请用 {@link #deleteConfig(String)}。</p>
     *
     * @param key 配置键
     * @param config 配置内容（空表表示「该键的集合已被清空」，不是「不保存」）
     */
    void saveConfig(String key, Map<String, Object> config);

    /**
     * 获取配置
     * @param key 配置键
     * @return 配置内容
     */
    Map<String, Object> getConfig(String key);

    /**
     * 原子「读-改-写」：在存储层锁内读取当前内容、应用 {@code mutator}、再写回。
     *
     * <p>供需要「基于存储当前内容做增量修改」的调用方使用（如 API Key 文档的
     * 单条增删，见 #1657）。实现必须保证同一 key 的 update 串行：JPA 实现用
     * {@code SELECT ... FOR UPDATE} 行锁，跨副本也互斥；文件/内存实现退化为
     * 本实现内的窄锁。</p>
     *
     * @param key     配置键
     * @param mutator 以当前内容（无内容时为可变空表）为入参，返回要落库的新内容；
     *                返回 {@code null} 视为空表
     */
    default void updateConfig(final String key, final UnaryOperator<Map<String, Object>> mutator) {
        final Map<String, Object> current = getConfig(key);
        saveConfig(key, mutator.apply(current == null ? new HashMap<>() : current));
    }

    /**
     * 删除配置
     * @param key 配置键
     */
    void deleteConfig(String key);

    /**
     * 获取所有配置键
     * @return 配置键列表
     */
    Iterable<String> getAllKeys();

    /**
     * 检查配置是否存在
     * @param key 配置键
     * @return 是否存在
     */
    boolean exists(String key);

    /**
     * 更新配置
     * @param key 配置键
     * @param config 配置内容
     */
    void updateConfig(String key, Map<String, Object> config);

    /**
     * 保存配置的特定版本
     * @param key 配置键
     * @param config 配置内容
     * @param version 版本号
     */
    default void saveConfigVersion(final String key, final Map<String, Object> config, final int version) {
        // 默认实现为空，子类可以覆盖
    }

    /**
     * 获取配置的所有版本号
     * @param key 配置键
     * @return 版本号列表
     */
    default List<Integer> getConfigVersions(final String key) {
        return new ArrayList<>();
    }

    /**
     * 获取指定版本的配置
     * @param key 配置键
     * @param version 版本号
     * @return 配置内容
     */
    default Map<String, Object> getConfigByVersion(final String key, final int version) {
        return null;
    }

    /**
     * 删除指定版本的配置
     * @param key 配置键
     * @param version 版本号
     */
    default void deleteConfigVersion(final String key, final int version) {
        // 默认实现为空
    }

    /**
     * 验证指定版本是否存在
     * @param key 配置键
     * @param version 版本号
     * @return 版本是否存在
     */
    default boolean versionExists(final String key, final int version) {
        return false;
    }

    /**
     * 获取指定版本的文件路径
     * @param key 配置键
     * @param version 版本号
     * @return 版本文件的实际路径
     */
    default String getVersionFilePath(final String key, final int version) {
        return null;
    }

    /**
     * 获取指定版本的创建时间
     * @param key 配置键
     * @param version 版本号
     * @return 版本创建时间
     */
    default LocalDateTime getVersionCreatedTime(final String key, final int version) {
        return null;
    }

    /**
     * 获取最新配置
     * @param configKey 配置键
     * @return 最新配置
     */
    Map<String, Object> getLatestConfig(String configKey);
}
