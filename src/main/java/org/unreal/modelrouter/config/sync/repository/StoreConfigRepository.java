package org.unreal.modelrouter.config.sync.repository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * 服务配置仓库（基于 StoreManager）
 *
 * 负责服务配置的数据访问，封装 StoreManager 的底层操作。
 * 提供强类型的 ServiceConfiguration 访问接口。
 *
 * @author JAiRouter Team
 * @since v2.2.6
 */
@Component("storeConfigRepository")
public class StoreConfigRepository {

    private static final Logger logger = LoggerFactory.getLogger(StoreConfigRepository.class);
    private static final String CONFIG_KEY = "model-router-config";

    private final StoreManager storeManager;

    /**
     * issue #1373: 按 configKey 的细粒度锁池。
     *
     * <p>「读当前配置 → 改 → saveConfig」三步若不整体互斥，并发调用会以最后写入者的快照
     * 覆盖先完成者的修改（丢失更新）。锁按 configKey 池化：同一 key 的读-改-写互相串行，
     * 不同 key 互不阻塞，不用全局 {@code synchronized} 拖慢无关配置键的吞吐。</p>
     */
    private final ConcurrentHashMap<String, Object> configLocks = new ConcurrentHashMap<>();

    public StoreConfigRepository(final StoreManager storeManager) {
        this.storeManager = storeManager;
    }

    /**
     * 获取所有服务配置
     *
     * @return 服务配置 Map，key 为 serviceType
     */
    public Map<String, ServiceConfiguration> findAll() {
        try {
            Map<String, Object> config = storeManager.getConfig(CONFIG_KEY);
            if (config == null || !config.containsKey("services")) {
                return Map.of();
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> services = (Map<String, Object>) config.get("services");
            return ServiceConfiguration.fromServicesMap(services);

        } catch (Exception e) {
            logger.error("获取所有服务配置失败：error={}", e.getMessage(), e);
            return Map.of();
        }
    }

    /**
     * 获取指定服务配置
     *
     * @param serviceType 服务类型
     * @return 服务配置，不存在返回 Optional.empty()
     */
    public Optional<ServiceConfiguration> findById(final String serviceType) {
        try {
            Map<String, Object> config = storeManager.getConfig(CONFIG_KEY);
            if (config == null || !config.containsKey("services")) {
                return Optional.empty();
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> services = (Map<String, Object>) config.get("services");
            @SuppressWarnings("unchecked")
            Map<String, Object> serviceMap = (Map<String, Object>) services.get(serviceType);

            return Optional.ofNullable(serviceMap != null ? ServiceConfiguration.fromMap(serviceMap) : null);

        } catch (Exception e) {
            logger.error("获取服务配置失败：serviceType={}, error={}", serviceType, e.getMessage(), e);
            return Optional.empty();
        }
    }

    /**
     * 保存服务配置
     *
     * @param serviceType 服务类型
     * @param config 服务配置
     */
    public void save(final String serviceType, final ServiceConfiguration config) {
        logger.info("保存服务配置：serviceType={}", serviceType);

        try {
            mutateCurrentConfig(currentConfig -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> services = (Map<String, Object>) currentConfig.get("services");

                // 保存配置
                services.put(serviceType, config.toMap());

                // 添加版本元数据
                addMetadata(currentConfig, "save", "保存服务配置：" + serviceType, serviceType);
                return currentConfig;
            });
            logger.info("服务配置保存成功：serviceType={}", serviceType);

        } catch (Exception e) {
            logger.error("保存服务配置失败：serviceType={}, error={}", serviceType, e.getMessage(), e);
            throw new RuntimeException("保存服务配置失败：" + e.getMessage(), e);
        }
    }

    /**
     * 删除服务配置
     *
     * @param serviceType 服务类型
     */
    public void delete(final String serviceType) {
        logger.info("删除服务配置：serviceType={}", serviceType);

        try {
            final boolean deleted = mutateCurrentConfig(currentConfig -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> services = (Map<String, Object>) currentConfig.get("services");

                if (!services.containsKey(serviceType)) {
                    logger.warn("删除不存在的服配置：serviceType={}", serviceType);
                    return null;
                }

                services.remove(serviceType);

                // 添加版本元数据
                addMetadata(currentConfig, "delete", "删除服务配置：" + serviceType, serviceType);
                return currentConfig;
            });
            if (deleted) {
                logger.info("服务配置删除成功：serviceType={}", serviceType);
            }

        } catch (Exception e) {
            logger.error("删除服务配置失败：serviceType={}, error={}", serviceType, e.getMessage(), e);
            throw new RuntimeException("删除服务配置失败：" + e.getMessage(), e);
        }
    }

    /**
     * 检查服务是否存在
     *
     * @param serviceType 服务类型
     * @return 是否存在
     */
    public boolean exists(final String serviceType) {
        return findById(serviceType).isPresent();
    }

    /**
     * 获取配置并转换为 Map
     *
     * @return 配置 Map
     */
    public Map<String, Object> getConfigAsMap() {
        return storeManager.getConfig(CONFIG_KEY);
    }

    /**
     * 保存配置 Map
     *
     * @param config 配置 Map
     */
    public void saveConfigMap(final Map<String, Object> config) {
        storeManager.saveConfig(CONFIG_KEY, config);
    }

    /**
     * v2.8.8: 获取指定服务的限流配置原始 Map(canonical 格式,不经 DTO 转换)
     *
     * @param serviceType 服务类型
     * @return 限流配置 Map,不存在返回 Optional.empty()
     */
    @SuppressWarnings("unchecked")
    public Optional<Map<String, Object>> findRateLimitRaw(final String serviceType) {
        try {
            Map<String, Object> config = storeManager.getConfig(CONFIG_KEY);
            if (config == null || !(config.get("services") instanceof Map)) {
                return Optional.empty();
            }
            Map<String, Object> services = (Map<String, Object>) config.get("services");
            Object svc = services.get(serviceType);
            if (!(svc instanceof Map)) {
                return Optional.empty();
            }
            Object rateLimit = ((Map<String, Object>) svc).get("rateLimit");
            return rateLimit instanceof Map
                    ? Optional.of((Map<String, Object>) rateLimit)
                    : Optional.empty();
        } catch (Exception e) {
            logger.error("获取服务限流配置失败：serviceType={}, error={}", serviceType, e.getMessage(), e);
            return Optional.empty();
        }
    }

    /**
     * v2.8.8: 保存指定服务的限流配置原始 Map(canonical 格式,不经 DTO 转换;服务不存在则创建)
     *
     * @param serviceType 服务类型
     * @param rateLimitMap 限流配置 Map
     */
    @SuppressWarnings("unchecked")
    public void saveRateLimitRaw(final String serviceType, final Map<String, Object> rateLimitMap) {
        logger.info("保存服务限流配置：serviceType={}", serviceType);
        try {
            mutateCurrentConfig(currentConfig -> {
                Map<String, Object> services = (Map<String, Object>) currentConfig.get("services");
                Map<String, Object> svc = (Map<String, Object>) services.computeIfAbsent(
                        serviceType, k -> new HashMap<String, Object>());
                svc.put("rateLimit", rateLimitMap);

                addMetadata(currentConfig, "save", "保存服务限流配置：" + serviceType, serviceType);
                return currentConfig;
            });
            logger.info("服务限流配置保存成功：serviceType={}", serviceType);
        } catch (Exception e) {
            logger.error("保存服务限流配置失败：serviceType={}, error={}", serviceType, e.getMessage(), e);
            throw new RuntimeException("保存服务限流配置失败：" + e.getMessage(), e);
        }
    }

    // ==================== 辅助方法 ====================

    /**
     * issue #1373: 取某 configKey 的细粒度锁对象（同 key 恒返回同一对象，不同 key 互不阻塞）。
     *
     * <p>锁外的写者（不经 {@link #mutateCurrentConfig(UnaryOperator)} 的直接写入）仍会与锁内的
     * 写者交错 —— 所有「读-改-写」路径都必须经 {@link #mutateCurrentConfig(UnaryOperator)} 或
     * 显式持有本锁。</p>
     */
    public Object configLock(final String configKey) {
        return configLocks.computeIfAbsent(configKey, key -> new Object());
    }

    /**
     * issue #1373: 原子「读-改-写」入口：读当前配置 → mutator 修改 → 整体落库，三步在
     * {@link #configLock(String)} 锁内完成，并发调用不再互相覆盖丢更新。
     *
     * @param mutator 修改函数：入参为当前配置 Map（保证含 {@code services} 键），返回要落库的
     *                完整配置；返回 {@code null} 表示放弃本次写入（如「删除不存在的服务」不落库）
     * @return 是否落库（{@code mutator} 返回 {@code null} 时为 {@code false}）
     */
    public boolean mutateCurrentConfig(final UnaryOperator<Map<String, Object>> mutator) {
        synchronized (configLock(CONFIG_KEY)) {
            Map<String, Object> updated = mutator.apply(getCurrentConfig());
            if (updated == null) {
                return false;
            }
            storeManager.saveConfig(CONFIG_KEY, updated);
            return true;
        }
    }

    /**
     * 获取当前配置
     */
    private Map<String, Object> getCurrentConfig() {
        Map<String, Object> config = storeManager.getConfig(CONFIG_KEY);
        if (config == null) {
            config = new HashMap<>();
            config.put("services", new HashMap<String, Object>());
        }
        if (!config.containsKey("services")) {
            config.put("services", new HashMap<String, Object>());
        }
        return config;
    }

    /**
     * 添加版本元数据
     */
    private void addMetadata(final Map<String, Object> config, final String operation,
                             final String operationDetail, final String serviceType) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("operation", operation);
        metadata.put("operationDetail", operationDetail);
        metadata.put("serviceType", serviceType);
        metadata.put("timestamp", System.currentTimeMillis());
        config.put("_metadata", metadata);
    }
}
