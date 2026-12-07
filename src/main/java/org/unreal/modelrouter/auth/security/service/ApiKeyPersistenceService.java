package org.unreal.modelrouter.auth.security.service;

import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.model.UsageStatistics;
import org.unreal.modelrouter.auth.security.util.ApiKeyHashUtil;
import org.unreal.modelrouter.auth.security.util.ApiKeyPermissionRules;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * API Key 持久化服务
 * 负责 API Key 的存储、加载和版本管理
 *
 * @since v2.14.2
 */
@Slf4j
@Service
public class ApiKeyPersistenceService {

    private static final String API_KEYS_STORE_KEY = "security.api-keys";
    public static final String STORE_API_KEYS = "apiKeys";

    /**
     * 管理面已删除的 keyId 墓碑（P0：YAML 合并时不得把已被删除的 Key 加回来）。
     *
     * <p>只影响启动期 {@link #loadAndMergeWithYaml} 的 YAML 播种判断，不参与运行时鉴权；
     * 存储文档里缺这个键时视为空集合（旧文档无需迁移）。</p>
     */
    private static final String STORE_DELETED_KEY_IDS = "deletedKeyIds";

    private final StoreManager storeManager;
    private final ObjectMapper objectMapper;

    // API Key 配置管理器（用于版本管理）
    @Autowired(required = false)
    private ApiKeyConfigManager apiKeyConfigManager;

    public ApiKeyPersistenceService(final StoreManager storeManager,
                                     final ObjectMapper objectMapper) {
        this.storeManager = storeManager;
        this.objectMapper = objectMapper;
    }

    /**
     * 保存 API Key 数据到存储
     *
     * @param apiKeyCache API Key 缓存（keyHash -> ApiKey）
     */
    public void saveApiKeysToStore(final Map<String, ApiKey> apiKeyCache) {
        try {
            List<ApiKey> apiKeys = new ArrayList<>(apiKeyCache.values());
            Map<String, Object> config = new HashMap<>();
            config.put(STORE_API_KEYS, apiKeys);
            carryDeletedKeyIds(config);
            storeManager.saveConfig(API_KEYS_STORE_KEY, config);
            log.debug("保存了 {} 个API Key到存储", apiKeys.size());
        } catch (Exception e) {
            log.error("保存API Key数据失败", e);
        }
    }

    /**
     * 保存 API Key 数据到存储，失败时**抛出**而不是只记日志（issue #1245）.
     *
     * <p>写路径（创建 / 更新 / 删除 / 启用 / 禁用 / 重置配额）必须用本方法：
     * {@link #saveApiKeysToStore(Map)} 把异常吞掉，于是内存已改、存储没改，接口照样返回成功 ——
     * 其它副本永远读不到这次变更，重启后已删的 Key 还会复活。启动期的初始化 / 合并路径仍用
     * 吞异常版本（那条路径失败不该阻断启动）。</p>
     *
     * @param apiKeyCache API Key 缓存（keyHash -> ApiKey）
     * @throws IllegalStateException 存储写入失败
     */
    public void saveApiKeysToStoreOrThrow(final Map<String, ApiKey> apiKeyCache) {
        try {
            List<ApiKey> apiKeys = new ArrayList<>(apiKeyCache.values());
            Map<String, Object> config = new HashMap<>();
            config.put(STORE_API_KEYS, apiKeys);
            carryDeletedKeyIds(config);
            storeManager.saveConfig(API_KEYS_STORE_KEY, config);
            log.debug("保存了 {} 个API Key到存储", apiKeys.size());
        } catch (RuntimeException e) {
            log.error("保存API Key数据失败，本次改动未落库", e);
            throw new IllegalStateException("保存 API Key 到存储失败：" + e.getMessage(), e);
        }
    }

    /**
     * 只把单个 API Key 的最新状态写回存储（#715）.
     *
     * <p>此前每次 Token 用量更新都走 {@link #saveApiKeysToStore(Map)}：把内存缓存里的<b>全部</b>
     * Key 序列化后整份覆盖存储。多副本下各副本的内存快照互不相同，整份覆盖会把别的副本刚写入的
     * Key 状态一起回滚。本方法先读回存储里的最新文档、按 {@code keyHash} 替换目标条目后保存，
     * 其余条目沿用存储里的版本，从而把「一次用量更新覆盖全部 Key」收敛成「只覆盖自己这一条」。</p>
     *
     * <p>仍属文档级最后写入者胜出：同一 Key 在两个副本同时更新时依旧可能互相覆盖，
     * 跨副本原子计数需要 Redis/DB 侧 {@code INCR}（长期项，风险已由
     * {@code MultiReplicaSharedStateGate} 的配额开关清单暴露）。</p>
     *
     * @param apiKeyCache API Key 缓存（keyHash -> ApiKey）
     * @param keyHash     要落盘的那个 Key 的哈希
     */
    public void saveSingleApiKey(final Map<String, ApiKey> apiKeyCache, final String keyHash) {
        final ApiKey current = apiKeyCache.get(keyHash);
        if (current == null) {
            log.warn("保存单个API Key失败：缓存中不存在 keyHash={}", keyHash);
            return;
        }
        try {
            final List<Object> merged = new ArrayList<>();
            ApiKey storedEntry = null;
            final Map<String, Object> stored = storeManager.getConfig(API_KEYS_STORE_KEY);
            final Object storedKeys = stored == null ? null : stored.get(STORE_API_KEYS);
            if (storedKeys instanceof List<?> list) {
                for (final Object item : list) {
                    final ApiKey existing = item instanceof ApiKey apiKey
                            ? apiKey
                            : objectMapper.convertValue(item, ApiKey.class);
                    if (existing == null) {
                        continue;
                    }
                    if (keyHash.equals(existing.getKeyHash())) {
                        storedEntry = existing;
                    } else {
                        merged.add(existing);
                    }
                }
            }
            if (storedEntry == null) {
                // #1257：存储里已经没有这条 Key（兄弟副本删除生效了），这里必须**不写回** ——
                // 否则等于用本副本的旧快照把被删的 Key 复活。
                log.debug("跳过用量写回：存储中已不存在该 Key，keyHash={}", keyHash);
                return;
            }
            // #1257：配置字段（enabled / description / permissions / expiresAt …）一律以存储为准，
            // 本副本缓存只是读快照；只把「用量」这一项合并进去。
            if (current.getUsage() != null) {
                storedEntry.setUsage(current.getUsage());
            }
            merged.add(storedEntry);
            final Map<String, Object> config = new HashMap<>();
            config.put(STORE_API_KEYS, merged);
            carryDeletedKeyIds(config);
            storeManager.saveConfig(API_KEYS_STORE_KEY, config);
            log.debug("保存单个API Key到存储: keyId={}, 文档内共 {} 条", current.getKeyId(), merged.size());
        } catch (RuntimeException e) {
            // #715：只吞运行时异常（序列化/存储实现的失败都属于这一类），保持既有 fail-open 语义；
            // 裸 catch(Exception) 会被 BareCatchCeilingTest 拦住（#604 在逐目录收窄）
            log.error("保存单个API Key失败: keyHash={}", keyHash, e);
        }
    }

    /**
     * 只把指定的若干条 API Key 的**当前状态**写回存储：目标条目整条以本副本为准，其余条目沿用存储版本（#1262）。
     *
     * <p>与 {@link #saveApiKeysToStoreOrThrow(Map)} 的差别就是影响面：那个用本副本缓存整份覆盖存储，
     * 会把兄弟副本在同一窗口内做的**任何**变更（包括与本次操作无关的禁用 / 删除）一起回滚。
     * 管理面创建 / 更新与批量导入都只应影响自己动过的那几条，所以走这里。</p>
     *
     * <p>与 {@link #saveSingleApiKey(Map, String)} 的差别是「谁是权威」：那个是热路径的用量写回，
     * 配置字段一律以存储为准；本方法是「这条 Key 我改完了」，本地即权威 —— 但只覆盖被点名的条目。</p>
     *
     * <p>一次读 + 一次写，不做 N 次往返，因此批量导入 / 轮换同样适用。</p>
     *
     * @param apiKeyCache 本副本的 Key 快照（{@code keyHash -> ApiKey}）
     * @param keyHashes   本次操作影响的 Key 哈希集合；其中本地已不存在的会被视为删除
     * @throws IllegalStateException 存储写入失败（管理面必须让接口报错，不能改了内存就报成功）
     */
    public void upsertApiKeys(final Map<String, ApiKey> apiKeyCache, final Collection<String> keyHashes) {
        if (keyHashes == null || keyHashes.isEmpty()) {
            return;
        }
        try {
            final Set<String> targets = new HashSet<>(keyHashes);
            // #1657：在存储层行锁内「读当前文档 → 只改被点名的条目 → 写回」，
            // 不再用本副本快照整份覆盖，跨副本的并发增删不会互相抹掉。
            storeManager.updateConfig(API_KEYS_STORE_KEY, stored -> {
                final Set<String> written = new HashSet<>();
                final List<Object> merged = new ArrayList<>();
                for (final ApiKey existing : readStoredKeys(stored)) {
                    final String hash = existing.getKeyHash();
                    if (hash != null && targets.contains(hash)) {
                        final ApiKey local = apiKeyCache.get(hash);
                        if (local != null) {
                            merged.add(local);
                            written.add(hash);
                        }
                        // 本地已没有这条 ⇒ 本次操作把它删了，读取侧不再保留
                    } else {
                        merged.add(existing);
                    }
                }
                for (final String hash : targets) {
                    if (written.contains(hash)) {
                        continue;
                    }
                    final ApiKey local = apiKeyCache.get(hash);
                    if (local != null) {
                        merged.add(local);   // 新增
                    }
                }
                final Map<String, Object> config = new HashMap<>();
                config.put(STORE_API_KEYS, merged);
                return config;
            });
            log.debug("按 keyHash 写回 {} 条 API Key（存储文档已原子合并）", keyHashes.size());
        } catch (RuntimeException e) {
            log.error("按 keyHash 写回 API Key 失败，本次改动未落库", e);
            throw new IllegalStateException("保存 API Key 到存储失败：" + e.getMessage(), e);
        }
    }

    /**
     * {@link #upsertApiKeys(Map, Collection)} 的单条入口（#1262）。
     *
     * @param apiKeyCache 本副本的 Key 快照
     * @param keyHash     本次操作影响的 Key 哈希
     * @throws IllegalStateException 存储写入失败
     */
    public void upsertSingleApiKey(final Map<String, ApiKey> apiKeyCache, final String keyHash) {
        upsertApiKeys(apiKeyCache, List.of(keyHash));
    }

    /**
     * 只从存储里移除指定的若干条 API Key，其余条目沿用存储版本（#1262）。
     *
     * <p>删除同样走存储层行锁内的「读-改-写」（#1657），避免删除与其它副本的
     * 新增/用量回写互相覆盖。</p>
     *
     * @param keyHashes 要删除的 Key 哈希集合
     * @throws IllegalStateException 存储写入失败
     */
    public void removeApiKeys(final Collection<String> keyHashes) {
        removeApiKeys(keyHashes, null);
    }

    /**
     * 只从存储里移除指定的若干条 API Key，并把对应 keyId 记为墓碑（P0：防止重启时 YAML 合并复活）.
     *
     * @param keyHashes 要删除的 Key 哈希集合
     * @param keyIds    与 {@code keyHashes} 对应的 keyId；为 {@code null} 时不写墓碑（内部轮换/迁移场景）
     * @throws IllegalStateException 存储写入失败
     */
    public void removeApiKeys(final Collection<String> keyHashes, final Collection<String> keyIds) {
        if (keyHashes == null || keyHashes.isEmpty()) {
            return;
        }
        try {
            final Set<String> targets = new HashSet<>(keyHashes);
            final int[] removed = {0};
            storeManager.updateConfig(API_KEYS_STORE_KEY, stored -> {
                final List<Object> kept = new ArrayList<>();
                final List<String> deletedKeyIds = new ArrayList<>(readDeletedKeyIds(stored));
                for (final ApiKey existing : readStoredKeys(stored)) {
                    if (existing.getKeyHash() != null && targets.contains(existing.getKeyHash())) {
                        removed[0]++;
                        if (existing.getKeyId() != null && !deletedKeyIds.contains(existing.getKeyId())) {
                            deletedKeyIds.add(existing.getKeyId());
                        }
                        continue;
                    }
                    kept.add(existing);
                }
                if (keyIds != null) {
                    for (final String keyId : keyIds) {
                        if (keyId != null && !keyId.isBlank() && !deletedKeyIds.contains(keyId)) {
                            deletedKeyIds.add(keyId);
                        }
                    }
                }
                final Map<String, Object> config = new HashMap<>();
                config.put(STORE_API_KEYS, kept);
                if (!deletedKeyIds.isEmpty()) {
                    config.put(STORE_DELETED_KEY_IDS, deletedKeyIds);
                }
                return config;
            });
            if (removed[0] == 0) {
                log.debug("按 keyHash 删除 API Key：存储里本就没有这些条目");
            } else {
                log.debug("按 keyHash 删除 {} 条 API Key，墓碑随之写入", removed[0]);
            }
        } catch (RuntimeException e) {
            log.error("按 keyHash 删除 API Key 失败", e);
            throw new IllegalStateException("删除 API Key 存储条目失败：" + e.getMessage(), e);
        }
    }

    /**
     * {@link #removeApiKeys(Collection)} 的单条入口（#1262）。
     *
     * @param keyHash 要删除的 Key 哈希
     * @throws IllegalStateException 存储写入失败
     */
    public void removeSingleApiKey(final String keyHash) {
        removeApiKeys(List.of(keyHash));
    }

    /**
     * {@link #removeSingleApiKey(String)} 的带 keyId 入口（P0：删除时写墓碑，重启后 YAML 不会把该 Key 加回）.
     *
     * @param keyHash 要删除的 Key 哈希
     * @param keyId   该 Key 的 keyId（用于墓碑）
     * @throws IllegalStateException 存储写入失败
     */
    public void removeSingleApiKey(final String keyHash, final String keyId) {
        removeApiKeys(List.of(keyHash), keyId == null ? null : List.of(keyId));
    }

    /** 读回存储里的全部 Key 条目；任何一条解析不出来就跳过（旧文档里可能有脏条目）。 */
    private List<ApiKey> readStoredKeys() {
        return readStoredKeys(storeManager.getConfig(API_KEYS_STORE_KEY));
    }

    /** 从给定文档解析 Key 条目；{@code stored} 为空时返回空表。 */
    private List<ApiKey> readStoredKeys(final Map<String, Object> stored) {
        final List<ApiKey> result = new ArrayList<>();
        final Object storedKeys = stored == null ? null : stored.get(STORE_API_KEYS);
        if (!(storedKeys instanceof List<?> list)) {
            return result;
        }
        for (final Object item : list) {
            final ApiKey existing = item instanceof ApiKey apiKey
                    ? apiKey
                    : objectMapper.convertValue(item, ApiKey.class);
            if (existing != null) {
                result.add(existing);
            }
        }
        return result;
    }

    /** 把给定的条目整份写成存储文档（保留已删除 keyId 墓碑）。 */
    private void writeStoredKeys(final List<Object> apiKeys) {
        final Map<String, Object> config = new HashMap<>();
        config.put(STORE_API_KEYS, apiKeys);
        carryDeletedKeyIds(config);
        storeManager.saveConfig(API_KEYS_STORE_KEY, config);
    }

    /**
     * 读取管理面已删除的 keyId 墓碑（旧文档没有该键时返回空集合）.
     *
     * @return 不可变的 keyId 列表
     */
    private List<String> readDeletedKeyIds() {
        return readDeletedKeyIds(storeManager.getConfig(API_KEYS_STORE_KEY));
    }

    /**
     * 从给定文档读取 keyId 墓碑（供原子更新在 mutator 内使用，避免二次读存储）.
     *
     * @param stored 存储文档
     * @return 不可变的 keyId 列表
     */
    private List<String> readDeletedKeyIds(final Map<String, Object> stored) {
        final Object raw = stored == null ? null : stored.get(STORE_DELETED_KEY_IDS);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        final List<String> result = new ArrayList<>();
        for (final Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    /**
     * 把墓碑并入即将写出的存储文档（空集合不写键，保持旧文档形状）.
     *
     * @param config 待写出的文档
     */
    private void carryDeletedKeyIds(final Map<String, Object> config) {
        final List<String> deleted = readDeletedKeyIds();
        if (!deleted.isEmpty()) {
            config.put(STORE_DELETED_KEY_IDS, deleted);
        }
    }

    /**
     * 检查是否有持久化的 API Key 配置
     *
     * @return 是否存在持久化配置
     */
    public boolean hasPersistedAccountConfig() {
        try {
            List<Integer> versions = storeManager.getConfigVersions(API_KEYS_STORE_KEY);
            if (!versions.isEmpty()) {
                return true;
            }
            return storeManager.exists(API_KEYS_STORE_KEY);
        } catch (Exception e) {
            log.warn("检查持久化ApiKey存在性时发生错误: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 从 YAML 配置初始化 API Key
     *
     * @param apiKeyCache    API Key 缓存
     * @param keyIdIndex     ID 索引
     * @param yamlApiKeys    YAML 配置中的 API Keys
     */
    public void initializeApiKeyFromYaml(final Map<String, ApiKey> apiKeyCache,
                                          final Map<String, String> keyIdIndex,
                                          final List<ApiKey> yamlApiKeys) {
        log.info("首次启动，将YAML API Key配置保存为版本1");

        try {
            Map<String, Object> defaultConfig = new HashMap<>();
            defaultConfig.put(STORE_API_KEYS, yamlApiKeys);

            // 保存配置版本
            if (apiKeyConfigManager != null) {
                apiKeyConfigManager.saveNewVersion(defaultConfig);
            } else {
                // 兼容旧实现：直接使用 storeManager
                List<Integer> versions = storeManager.getConfigVersions(API_KEYS_STORE_KEY);
                int version = versions.isEmpty() ? 1 : versions.stream().max(Integer::compareTo).orElse(0) + 1;
                storeManager.saveConfigVersion(API_KEYS_STORE_KEY, defaultConfig, version);
            }

            // 迁移并加载到缓存
            yamlApiKeys.forEach(item -> {
                // 对旧的明文 keyValue 进行哈希迁移
                if (item.getKeyValue() != null && !ApiKeyHashUtil.isHashedFormat(item.getKeyValue())) {
                    String keyHash = ApiKeyHashUtil.hashApiKey(item.getKeyValue());
                    item.setKeyHash(keyHash);
                    item.setKeyValue(null);  // 清除明文
                    item.setKeyPrefix("sk-");
                    log.info("迁移API Key {} 从明文存储到哈希存储", item.getKeyId());
                }

                if (item.getKeyHash() != null && !apiKeyCache.containsKey(item.getKeyHash())) {
                    apiKeyCache.put(item.getKeyHash(), item);
                    keyIdIndex.put(item.getKeyId(), item.getKeyHash());
                }
            });

            // 保存迁移后的配置
            saveApiKeysToStore(apiKeyCache);
            log.info("YAML API Key配置已保存为版本1，并完成哈希迁移");
        } catch (Exception e) {
            log.error("从YAML配置初始化API Key配置失败", e);
            throw new RuntimeException("Failed to initialize API keys from YAML config", e);
        }
    }

    /**
     * 加载最新的 API Key 配置
     *
     * @param apiKeyCache    API Key 缓存
     * @param keyIdIndex     ID 索引
     * @param yamlApiKeys    YAML 配置中的 API Keys（用于回退）
     */
    public void loadLatestApiKeyConfig(final Map<String, ApiKey> apiKeyCache,
                                         final Map<String, String> keyIdIndex,
                                         final List<ApiKey> yamlApiKeys) {
        log.info("发现持久化API Key配置，加载最新版本");

        try {
            int currentVersion = apiKeyConfigManager != null
                    ? apiKeyConfigManager.getCurrentVersion()
                    : storeManager.getConfigVersions(API_KEYS_STORE_KEY).stream().max(Integer::compareTo).orElse(0);

            Map<String, Object> versionConfig = apiKeyConfigManager != null
                    ? apiKeyConfigManager.getVersionConfig(currentVersion)
                    : storeManager.getConfigByVersion(API_KEYS_STORE_KEY, currentVersion);

            List<Map<String, Object>> keys = (List<Map<String, Object>>) versionConfig.get(STORE_API_KEYS);
            log.debug("从版本 {} 加载了 {} 个API Key配置", currentVersion, keys != null ? keys.size() : 0);

            // 如果持久化数据为空或无效，从 YAML 重新初始化
            if (keys == null || keys.isEmpty()) {
                log.warn("持久化API Key配置为空，从YAML重新初始化");
                initializeApiKeyFromYaml(apiKeyCache, keyIdIndex, yamlApiKeys);
                return;
            }

            keys.stream()
                    .map(item -> objectMapper.convertValue(item, ApiKey.class))
                    .forEach(item -> {
                        initializeApiKeyFields(item);

                        // 对旧的明文 keyValue 进行哈希迁移
                        if (item.getKeyValue() != null && !ApiKeyHashUtil.isHashedFormat(item.getKeyValue())) {
                            String keyHash = ApiKeyHashUtil.hashApiKey(item.getKeyValue());
                            item.setKeyHash(keyHash);
                            item.setKeyValue(null);
                            item.setKeyPrefix("sk-");
                            log.info("迁移API Key {} 从明文存储到哈希存储", item.getKeyId());
                        }

                        if (item.getKeyHash() != null && !apiKeyCache.containsKey(item.getKeyHash())) {
                            apiKeyCache.put(item.getKeyHash(), item);
                            keyIdIndex.put(item.getKeyId(), item.getKeyHash());
                        } else if (item.getKeyHash() == null && item.getKeyValue() == null) {
                            log.warn("API Key {} 没有有效的keyHash或keyValue，跳过", item.getKeyId());
                        }
                    });

            // 如果缓存仍然为空，说明数据无效，从YAML重新初始化
            if (apiKeyCache.isEmpty()) {
                log.warn("加载后的API Key缓存为空，从YAML重新初始化");
                initializeApiKeyFromYaml(apiKeyCache, keyIdIndex, yamlApiKeys);
                return;
            }

            // 保存迁移后的配置
            saveApiKeysToStore(apiKeyCache);
            log.info("已加载API Key配置版本 {}，共 {} 个密钥", currentVersion, apiKeyCache.size());
        } catch (Exception e) {
            log.error("加载持久化API Key配置失败", e);
            throw new RuntimeException("Failed to load persisted API key config", e);
        }
    }
    
    /**
     * 加载持久化配置并与 YAML 配置合并（YAML 优先）
     * v2.x 修复：解决 YAML 中定义的 API Key 无法生效的问题
     *
     * @param apiKeyCache    API Key 缓存
     * @param keyIdIndex     ID 索引
     * @param yamlApiKeys    YAML 配置中的 API Keys
     */
    public void loadAndMergeWithYaml(final Map<String, ApiKey> apiKeyCache,
                                      final Map<String, String> keyIdIndex,
                                      final List<ApiKey> yamlApiKeys) {
        log.info("合并持久化API Key配置与YAML配置（YAML优先）");
        
        try {
            // 1. 先加载持久化配置
            int currentVersion = apiKeyConfigManager != null
                    ? apiKeyConfigManager.getCurrentVersion()
                    : storeManager.getConfigVersions(API_KEYS_STORE_KEY).stream().max(Integer::compareTo).orElse(0);
            
            Map<String, Object> versionConfig = null;
            if (currentVersion > 0) {
                versionConfig = apiKeyConfigManager != null
                        ? apiKeyConfigManager.getVersionConfig(currentVersion)
                        : storeManager.getConfigByVersion(API_KEYS_STORE_KEY, currentVersion);
            }
            
            List<Map<String, Object>> persistedKeys = versionConfig != null 
                    ? (List<Map<String, Object>>) versionConfig.get(STORE_API_KEYS) 
                    : null;
            
            // 2. 加载持久化的 API Key 到缓存
            if (persistedKeys != null && !persistedKeys.isEmpty()) {
                persistedKeys.stream()
                        .map(item -> objectMapper.convertValue(item, ApiKey.class))
                        .forEach(item -> {
                            initializeApiKeyFields(item);

                            // 对旧的明文 keyValue 进行哈希迁移
                            if (item.getKeyValue() != null && !ApiKeyHashUtil.isHashedFormat(item.getKeyValue())) {
                                String keyHash = ApiKeyHashUtil.hashApiKey(item.getKeyValue());
                                item.setKeyHash(keyHash);
                                item.setKeyValue(null);
                                item.setKeyPrefix("sk-");
                                log.info("迁移API Key {} 从明文存储到哈希存储", item.getKeyId());
                            }

                            if (item.getKeyHash() != null && !apiKeyCache.containsKey(item.getKeyHash())) {
                                apiKeyCache.put(item.getKeyHash(), item);
                                keyIdIndex.put(item.getKeyId(), item.getKeyHash());
                            }
                        });
                log.debug("从持久化加载了 {} 个API Key", apiKeyCache.size());
            }
            
            // 3. 合并 YAML 配置（持久化为准：已存在同 keyId 时保留持久化，管理面删除过的 keyId 不再加回）
            final Set<String> deletedKeyIds = new HashSet<>(readDeletedKeyIds());
            int mergedCount = 0;
            for (ApiKey yamlKey : yamlApiKeys) {
                String keyId = yamlKey.getKeyId();

                // 处理明文 keyValue
                if (yamlKey.getKeyValue() != null && !ApiKeyHashUtil.isHashedFormat(yamlKey.getKeyValue())) {
                    String keyHash = ApiKeyHashUtil.hashApiKey(yamlKey.getKeyValue());
                    yamlKey.setKeyHash(keyHash);
                    yamlKey.setKeyValue(null);
                    yamlKey.setKeyPrefix("sk-");
                }

                // P0：持久化里已有同 keyId ⇒ 以管理面为准（启用/禁用/轮换/删除都不得被 YAML 回滚）
                if (keyId != null && keyIdIndex.containsKey(keyId)) {
                    log.debug("YAML 中的 API Key 已被持久化配置覆盖，跳过: keyId={}", keyId);
                    continue;
                }
                // P0：管理面删除过的 Key（墓碑）不得在重启时被 YAML 复活
                if (keyId != null && deletedKeyIds.contains(keyId)) {
                    log.info("YAML 中的 API Key 已在管理面删除，跳过: keyId={}", keyId);
                    continue;
                }

                // 添加 YAML 中的新配置（仅存储中不存在的 keyId）
                if (yamlKey.getKeyHash() != null) {
                    apiKeyCache.put(yamlKey.getKeyHash(), yamlKey);
                    keyIdIndex.put(keyId, yamlKey.getKeyHash());
                    mergedCount++;
                    log.info("合并YAML API Key: {} (keyId={})", yamlKey.getKeyHash().substring(0, 16) + "...", keyId);
                }
            }
            
            log.info("合并完成：持久化 {} 个，YAML 合并 {} 个，总计 {} 个API Key", 
                    persistedKeys != null ? persistedKeys.size() : 0, mergedCount, apiKeyCache.size());
            
            // 4. 保存合并后的配置
            if (mergedCount > 0) {
                saveApiKeysToStore(apiKeyCache);
                log.info("已保存合并后的API Key配置");
            }
        } catch (Exception e) {
            log.error("合并API Key配置失败，回退到YAML初始化: {}", e.getMessage());
            // 失败时回退到 YAML 初始化
            initializeApiKeyFromYaml(apiKeyCache, keyIdIndex, yamlApiKeys);
        }
    }

    /**
     * 获取下一个版本号
     *
     * @return 下一个版本号
     */
    public int getNextAccountVersion() {
        List<Integer> versions = storeManager.getConfigVersions(API_KEYS_STORE_KEY);
        return versions.isEmpty() ? 1 : versions.stream().max(Integer::compareTo).orElse(0) + 1;
    }

    /**
     * 获取当前版本号
     *
     * @return 当前版本号
     */
    public int getCurrentVersion() {
        return storeManager.getConfigVersions(API_KEYS_STORE_KEY).stream()
                .max(Integer::compareTo)
                .orElse(0);
    }

    /**
     * 获取所有版本列表
     *
     * @return 版本号列表
     */
    public List<Integer> getAllVersions() {
        return storeManager.getConfigVersions(API_KEYS_STORE_KEY);
    }

    /**
     * 加载指定版本的配置
     *
     * @param version 版本号
     * @return 配置数据
     */
    public Map<String, Object> getVersionConfig(final int version) {
        if (apiKeyConfigManager != null) {
            return apiKeyConfigManager.getVersionConfig(version);
        }
        return storeManager.getConfigByVersion(API_KEYS_STORE_KEY, version);
    }

    /**
     * 初始化使用统计
     *
     * @param apiKey ApiKey 实体
     */
    public void initializeUsageStatistics(final ApiKey apiKey) {
        if (apiKey.getUsage() == null) {
            apiKey.setUsage(UsageStatistics.builder()
                    .dailyUsage(new HashMap<>())
                    .dailyTokenUsage(new HashMap<>())
                    .failedRequests(0L)
                    .lastUsedAt(null)
                    .successfulRequests(0L)
                    .totalRequests(0L)
                    .build());
        } else {
            if (apiKey.getUsage().getDailyUsage() == null) {
                apiKey.getUsage().setDailyUsage(new HashMap<>());
            }
            if (apiKey.getUsage().getDailyTokenUsage() == null) {
                apiKey.getUsage().setDailyTokenUsage(new HashMap<>());
            }
        }
    }

    /**
     * 从共享存储刷新 API Key 缓存（跨副本最终一致，#162）。
     *
     * <p>与 {@link #loadLatestApiKeyConfig} 的关键差异：本方法按存储的最新内容<b>替换</b>缓存——
     * 既补入其它副本新建的 Key，也移除其它副本已删除的 Key；且<b>不回写</b>存储，避免用本副本
     * 的旧视图覆盖兄弟副本的变更（{@code loadLatestApiKeyConfig} 只增不减且末尾会全量回写，
     * 不能用作刷新）。</p>
     *
     * <p>为规避「清空再填充」造成的空窗——校验路径在空窗内会把有效 Key 判为不存在——实现为
     * 「先 putAll 新内容、再移除多余项」，任一时刻缓存都是旧值 ∪ 新值的超集。</p>
     *
     * <p>存储读不到配置、内容为空、或条目全部缺少 {@code keyHash} 时<b>不修改缓存</b>并返回
     * {@code -1}：宁可让已删除的 Key 多存活一轮，也不要把全部有效 Key 剔除导致服务不可用。</p>
     *
     * @param apiKeyCache 待刷新的缓存（keyHash → ApiKey）
     * @param keyIdIndex  待刷新的 ID 索引（keyId → keyHash）
     * @return 刷新后的条目数；未发生刷新时返回 {@code -1}
     */
    public int refreshApiKeyCache(final Map<String, ApiKey> apiKeyCache,
                                  final Map<String, String> keyIdIndex) {
        try {
            int currentVersion = apiKeyConfigManager != null
                    ? apiKeyConfigManager.getCurrentVersion()
                    : storeManager.getConfigVersions(API_KEYS_STORE_KEY).stream()
                        .max(Integer::compareTo).orElse(0);
            if (currentVersion <= 0) {
                log.debug("刷新 API Key 缓存：存储中暂无配置版本，保留现有缓存");
                return -1;
            }

            Map<String, Object> versionConfig = apiKeyConfigManager != null
                    ? apiKeyConfigManager.getVersionConfig(currentVersion)
                    : storeManager.getConfigByVersion(API_KEYS_STORE_KEY, currentVersion);
            if (versionConfig == null) {
                log.debug("刷新 API Key 缓存：版本 {} 内容为空，保留现有缓存", currentVersion);
                return -1;
            }

            Object raw = versionConfig.get(STORE_API_KEYS);
            if (!(raw instanceof List<?> items) || items.isEmpty()) {
                log.debug("刷新 API Key 缓存：版本 {} 无 API Key 条目，保留现有缓存", currentVersion);
                return -1;
            }

            Map<String, ApiKey> fresh = new HashMap<>();
            Map<String, String> freshIndex = new HashMap<>();
            for (Object item : items) {
                ApiKey apiKey = objectMapper.convertValue(item, ApiKey.class);
                initializeApiKeyFields(apiKey);
                if (apiKey.getKeyHash() == null || apiKey.getKeyId() == null) {
                    continue;
                }
                fresh.put(apiKey.getKeyHash(), apiKey);
                freshIndex.put(apiKey.getKeyId(), apiKey.getKeyHash());
            }
            if (fresh.isEmpty()) {
                log.warn("刷新 API Key 缓存：版本 {} 的条目均缺少 keyHash，保留现有缓存", currentVersion);
                return -1;
            }

            apiKeyCache.putAll(fresh);
            apiKeyCache.keySet().retainAll(fresh.keySet());
            keyIdIndex.putAll(freshIndex);
            keyIdIndex.keySet().retainAll(freshIndex.keySet());

            log.debug("API Key 缓存已按存储版本 {} 刷新，共 {} 个密钥", currentVersion, fresh.size());
            return fresh.size();
        } catch (Exception e) {
            log.warn("刷新 API Key 缓存失败，保留现有缓存: {}", e.getMessage());
            return -1;
        }
    }

    /**
     * 初始化 ApiKey 基本字段
     *
     * @param apiKey ApiKey 实体
     */
    public void initializeApiKeyFields(final ApiKey apiKey) {
        if (apiKey.getCreatedAt() == null) {
            apiKey.setCreatedAt(java.time.LocalDateTime.now());
        }
        if (apiKey.getUsage() == null) {
            initializeUsageStatistics(apiKey);
        }
        if (apiKey.getKeyPrefix() == null) {
            apiKey.setKeyPrefix("sk-");
        }
        // [P1] 存储里可能残留旧词表（read/write/delete/admin）；不归一化的话认证成功、
        // 但 authority 为空，/v1/** 一律 403（#authz P1-3）。此处在装载期统一收敛，
        // 与 YAML 装载 / 批量导入的口径一致。
        if (apiKey.getPermissions() != null && !apiKey.getPermissions().isEmpty()) {
            apiKey.setPermissions(ApiKeyPermissionRules.normalize(apiKey.getPermissions()));
        }
        if (apiKey.getDailyRequestLimit() <= 0L) {
            apiKey.setDailyRequestLimit(0L);
        }
        // TA3：小时 / 月限额的负值同样归一为 0（不限制），与每日限额口径一致
        if (apiKey.getHourlyRequestLimit() <= 0L) {
            apiKey.setHourlyRequestLimit(0L);
        }
        if (apiKey.getHourlyTokenLimit() <= 0L) {
            apiKey.setHourlyTokenLimit(0L);
        }
        if (apiKey.getMonthlyRequestLimit() <= 0L) {
            apiKey.setMonthlyRequestLimit(0L);
        }
        if (apiKey.getMonthlyTokenLimit() <= 0L) {
            apiKey.setMonthlyTokenLimit(0L);
        }
    }
}