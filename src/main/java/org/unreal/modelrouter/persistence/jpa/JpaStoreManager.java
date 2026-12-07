package org.unreal.modelrouter.persistence.jpa;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.unreal.modelrouter.persistence.jpa.entity.ConfigEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ConfigRepository;
import org.unreal.modelrouter.persistence.store.StoreManager;
import org.unreal.modelrouter.common.util.JacksonHelper;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * JPA 存储管理器
 * v1.5.1: 完全替代 R2DBC 的 H2StoreManager
 */
@Slf4j
@Component
public class JpaStoreManager implements StoreManager {

    /** 跨副本并发首存时，撞唯一约束后的重试次数（#1249）。 */
    private static final int MAX_SAVE_ATTEMPTS = 3;


    private final ConfigRepository configRepository;

    /**
     * {@link #saveConfigVersion} 的写入事务（#1377）。
     *
     * <p>必须是 {@code REQUIRES_NEW}：「标记旧版本 + 插入新 is_latest 行」的提交点要落在
     * per-key 锁的 {@code synchronized} 块<b>内部</b>。若沿用 {@code @Transactional}（REQUIRED），
     * 事务提交发生在代理层（方法返回后），锁先于提交释放 —— 后到线程拿到锁后在自己的事务里
     * 执行 {@code markAllAsNotLatest} 时，前一个线程的插入行尚未提交、不在它的语句快照里，
     * 逃过置 false，库里留下两行 {@code is_latest=true}。</p>
     */
    private final TransactionTemplate transactionTemplate;

    public JpaStoreManager(final ConfigRepository configRepository,
                           final PlatformTransactionManager transactionManager) {
        this.configRepository = configRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 按配置键串行化「查 latest → 更新或新建」这段 check-then-act（#1249），
     * 以及 {@link #saveConfigVersion} 的「标记旧版本 + 插入新 is_latest 行」两步写（#1377）。
     *
     * <p>{@code saveConfig} 先查 {@code is_latest=true} 的行，查不到就以 {@code version=1} 建行；
     * 两个请求同时走到「查不到」分支时会各写一行，库表出现重复的 {@code (config_key, version)}，
     * 之后每次启动都在 {@link org.unreal.modelrouter.config.core.manager.VersionSyncService}
     * 里按单行查询而抛 {@code NonUniqueResultException}，进程起不来。
     * 加锁把「查 + 写」串起来，READ COMMITTED 下后到者能看到前者已提交的行、走更新分支。</p>
     *
     * <p>{@code saveConfig} 与 {@code saveConfigVersion} 的提交点都落在锁内（走 REQUIRES_NEW
     * 模板，见 #1377 / #1453）。锁只覆盖单 JVM；跨副本并发仍由数据库的
     * {@code uk_config_data_key_version} 唯一约束兜底，撞上时在提交点抛出让
     * {@link #saveConfig} 的重试循环捕获（对方通常已提交，重查一次就转更新分支）。</p>
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> saveLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public void saveConfig(final String key, final Map<String, Object> config) {
        // ⚠️ 这里**不得**对空表早退（曾经如此，是个缺陷）：
        // saveConfig 的契约是「把这张表原样落库」—— BaseStoreManager / MemoryStoreManager
        // 与 FileStoreManager.doSaveConfig 都是照原样写的（含空表），只有本类擅自早退，
        // 于是「把集合删空」这个意图无法表达：
        // 调用方普遍是 loadAll() → removeIf() → saveAll()，删掉最后一个条目时正好传空表，
        // 落库被跳过 ⇒ 旧值留在库里、条目复活，而接口仍返回 200 成功。
        // 实证：DELETE /api/config/pools/{仅剩的那个池} 后列表依旧；
        //       删除最后一个可配置 adapter 后当时"消失"，进程重启即复活。
        // 回归守护见 JpaStoreManagerTest（空表必须落库、且覆盖旧值）。
        if (config == null) {
            log.warn("saveConfig 收到 null 配置，已忽略: key={}", key);
            return;
        }
        final String configValue;
        try {
            configValue = JacksonHelper.getObjectMapper().writeValueAsString(config);
        } catch (JacksonException e) {
            log.error("Failed to serialize config for key: {}", key, e);
            throw new RuntimeException("Failed to save config", e);
        }

        final Object lock = saveLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            // 单 JVM 内上面这把锁就能把「查不到 → 建行」串起来。跨副本没有共享锁，
            // 两个进程仍可能同时走插入分支，由 uk_config_data_key_version 兜底（#1249）。
            // 撞上唯一约束时不该让调用方失败：对方通常已经提交，重查一次就该走更新分支。
            DataAccessException conflict = null;
            for (int attempt = 1; attempt <= MAX_SAVE_ATTEMPTS; attempt++) {
                try {
                    // #1453：写入必须走 REQUIRES_NEW 模板 —— 之前用 @Transactional(REQUIRED) 时
                    // upsertOnce 里的 INSERT 到代理层提交才 flush，唯一约束冲突发生在方法返回之后，
                    // 下面的 catch 永远捕不到（MAX_SAVE_ATTEMPTS 是死代码），冲突直接抛给调用方。
                    // 现在提交点落在 executeWithoutResult 之内，重试才有意义。
                    transactionTemplate.executeWithoutResult(status -> upsertOnce(key, configValue));
                    return;
                } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
                    // #1583：PostgreSQL 下并发写还可能是死锁（40P01）或拿不到行锁（55P03），
                    // 二者都继承 PessimisticLockingFailureException，重试一次通常就能过去。
                    conflict = e;
                    log.warn("保存配置遇到并发冲突，重试 {}/{}: key={}", attempt, MAX_SAVE_ATTEMPTS, key);
                }
            }
            // 连撞多次说明不是并发瞬时冲突（例如约束被别的东西占住），如实抛出而不是吞掉
            throw conflict;
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>实现要点（#1657）：{@code SELECT ... FOR UPDATE} 取最新行 → 应用 mutator →
     * 同事务写回。行锁保证跨副本的「读-改-写」互斥，不再用旧快照整份覆盖。
     * 行不存在时与 {@link #saveConfig} 一样靠唯一约束兜底（插入 version=1）。</p>
     */
    @Override
    public void updateConfig(final String key, final UnaryOperator<Map<String, Object>> mutator) {
        if (key == null || mutator == null) {
            return;
        }
        final Object lock = saveLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            transactionTemplate.executeWithoutResult(status -> {
                final Optional<ConfigEntity> existing = configRepository.findLatestForUpdate(key);
                final Map<String, Object> current = existing.map(this::deserializeConfig).orElse(null);
                final Map<String, Object> updated = mutator.apply(current == null ? new HashMap<>() : current);
                final Map<String, Object> target = updated == null ? new HashMap<>() : updated;
                final String configValue;
                try {
                    configValue = JacksonHelper.getObjectMapper().writeValueAsString(target);
                } catch (JacksonException e) {
                    throw new RuntimeException("Failed to serialize config for key: " + key, e);
                }
                if (existing.isPresent()) {
                    final ConfigEntity entity = existing.get();
                    entity.setConfigValue(configValue);
                    entity.setUpdatedAt(LocalDateTime.now());
                    configRepository.save(entity);
                    log.info("Atomically updated config for key: {} with version: {}", key, entity.getVersion());
                } else {
                    configRepository.save(ConfigEntity.builder()
                            .configKey(key)
                            .configValue(configValue)
                            .version(1)
                            .isLatest(true)
                            .build());
                    log.info("Atomically created config for key: {} with version: 1", key);
                }
            });
        }
    }

    /**
     * 单次「查到就更新、查不到就建 version=1」写入，供 {@link #saveConfig} 在冲突时重试。
     */
    private void upsertOnce(final String key, final String configValue) {
        final Optional<ConfigEntity> existingEntity =
                configRepository.findFirstByConfigKeyAndIsLatestTrue(key);
        if (existingEntity.isPresent()) {
            final ConfigEntity entity = existingEntity.get();
            entity.setConfigValue(configValue);
            entity.setUpdatedAt(LocalDateTime.now());
            configRepository.save(entity);
            log.info("Updated config for key: {} with version: {}", key, entity.getVersion());
        } else {
            final ConfigEntity entity = ConfigEntity.builder()
                    .configKey(key)
                    .configValue(configValue)
                    .version(1)
                    .isLatest(true)
                    .build();
            configRepository.save(entity);
            log.info("Created new config for key: {} with version: 1", key);
        }
    }

    @Override
    public Map<String, Object> getConfig(final String key) {
        return configRepository.findFirstByConfigKeyAndIsLatestTrue(key)
                .map(this::deserializeConfig)
                .orElse(null);
    }

    @Override
    @Transactional
    public void deleteConfig(final String key) {
        configRepository.deleteAllByConfigKey(key);
        log.info("Deleted all versions of config for key: {}", key);
    }

    @Override
    public Iterable<String> getAllKeys() {
        return configRepository.findAllLatestConfigKeys();
    }

    @Override
    public boolean exists(final String key) {
        return configRepository.existsByConfigKeyAndIsLatestTrue(key);
    }

    @Override
    public void updateConfig(final String key, final Map<String, Object> config) {
        // 更新操作与保存相同
        saveConfig(key, config);
    }

    /**
     * 保存配置版本快照（#1377）。
     *
     * <p>原实现把 {@code markAllAsNotLatest} 与「插入新 is_latest 行」放在
     * {@code @Transactional}（REQUIRED）里且无锁：并发交错下会留下两行
     * {@code is_latest=true}，或让小 version 的行抢走 latest 标记（「最新行内容与版本号错位」）。
     * 现在与 {@link #saveConfig} 共用 per-key 锁，锁内用 {@code REQUIRES_NEW} 事务提交，
     * 并按「大者胜」收敛完成顺序倒挂 —— 不变量「{@code is_latest=true} 的行 =
     * {@code MAX(version)} 的行」（V22 迁移 #1349 确立）在运行时同样成立。</p>
     *
     * <p>倒挂只可能来自并发：所有调用方的 {@code version} 都单调递增分配
     * （{@code ConfigVersionAllocator.allocate} 或 {@code max(versions)+1}），
     * 串行调用不会出现「保存更小 version」的场景。</p>
     */
    @Override
    public void saveConfigVersion(final String key, final Map<String, Object> config, final int version) {
        // issue #1376: 空 Map 是合法状态（显式清空），序列化为 {} 后照常保存版本；
        // 只有 null 才视为「无配置」跳过（与 saveConfig 的 EMPTY-003 口径一致）。
        // #1377: 下方的 per-key 锁与 REQUIRES_NEW 事务结构不得退回旧的无锁实现。
        if (config == null) {
            return;
        }

        // Serialize outside the lock to minimize critical section (matches saveConfig)
        final String configValue;
        try {
            configValue = JacksonHelper.getObjectMapper().writeValueAsString(config);
        } catch (JacksonException e) {
            log.error("Failed to serialize config for key: {} version: {}", key, version, e);
            throw new RuntimeException("Failed to save config version", e);
        }

        // #1377: 与 saveConfig 共用同一把 per-key 锁，把「撤销旧 is_latest + 插入新行」串行化——
        // 否则并发提交会产生两行 is_latest=true，或低版本行最终抢走 is_latest
        // （见本类 saveLocks 注释与并发测试 JpaStoreManagerSaveConfigVersionRaceTest）。
        // 提交点必须落在 synchronized 块内（saveConfigVersionInTransaction 走 REQUIRES_NEW），
        // 否则锁释放早于代理提交，另一线程的 markAllAsNotLatest 快照看不到未提交的插入行。
        final Object lock = saveLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            transactionTemplate.executeWithoutResult(status -> saveConfigVersionInTransaction(key, configValue, version));
        }
    }

    /**
     * 保存配置并创建新版本，两步在同一个 {@code REQUIRES_NEW} 事务里完成（#1582）。
     *
     * <p>原实现由 {@code ConfigPersistenceService} 先调 {@code saveConfigVersion}（自己的事务）、
     * 再调 {@code saveConfig}（又一个事务）—— 第二步失败时版本行已经提交，历史里留下
     * 「有版本、内容没写进去」的记录。这里把分配版本号、写版本行、写当前配置行放进同一个事务，
     * 失败即整体回滚。</p>
     *
     * @param key         配置键
     * @param configValue 配置内容
     * @return 新版本号
     */
    public int saveConfigWithVersion(final String key, final Map<String, Object> configValue) {
        if (configValue == null) {
            throw new IllegalArgumentException("配置内容不能为空");
        }
        final String configValueJson;
        try {
            configValueJson = JacksonHelper.getObjectMapper().writeValueAsString(configValue);
        } catch (JacksonException e) {
            log.error("Failed to serialize config for key: {}", key, e);
            throw new RuntimeException("Failed to save config version", e);
        }
        final Object lock = saveLocks.computeIfAbsent(key, k -> new Object());
        final int[] allocated = new int[1];
        synchronized (lock) {
            transactionTemplate.executeWithoutResult(status -> {
                final int version = nextVersion(key);
                saveConfigVersionInTransaction(key, configValueJson, version);
                upsertOnce(key, configValueJson);
                allocated[0] = version;
            });
        }
        return allocated[0];
    }

    private int nextVersion(final String key) {
        final List<Integer> versions = configRepository.findAllVersionsByConfigKey(key);
        return versions == null || versions.isEmpty()
                ? 1
                : versions.stream().filter(java.util.Objects::nonNull).max(Integer::compareTo).orElse(0) + 1;
    }

    /**
     * 单个事务内的版本快照写入（#1377）：先定 latest 归属，再插入。
     */
    private void saveConfigVersionInTransaction(final String key, final String configValue, final int version) {
        // 大者胜：并发倒挂（先完成高版本、后完成低版本）时，晚到的低版本只作历史行，
        // 不得接管 latest 标记；正常路径（递增分配）等价于无条件接管。
        final Optional<ConfigEntity> currentLatest = configRepository.findFirstByConfigKeyAndIsLatestTrue(key);
        final boolean becomesLatest = currentLatest.isEmpty()
                || currentLatest.get().getVersion() == null
                || version > currentLatest.get().getVersion();
        if (becomesLatest) {
            configRepository.markAllAsNotLatest(key);
        }

        ConfigEntity entity = ConfigEntity.builder()
                .configKey(key)
                .configValue(configValue)
                .version(version)
                .isLatest(becomesLatest)
                .build();

        configRepository.save(entity);
        log.info("Saved config version for key: {} with version: {} (marked as latest: {})", key, version, becomesLatest);
    }

    @Override
    public List<Integer> getConfigVersions(final String key) {
        return configRepository.findAllVersionsByConfigKey(key);
    }

    @Override
    public Map<String, Object> getConfigByVersion(final String key, final int version) {
        return configRepository.findByConfigKeyAndVersion(key, version)
                .map(this::deserializeConfig)
                .orElse(null);
    }

    @Override
    @Transactional
    public void deleteConfigVersion(final String key, final int version) {
        configRepository.deleteByConfigKeyAndVersion(key, version);
        log.info("Deleted config version for key: {}, version: {}", key, version);
    }

    @Override
    public boolean versionExists(final String key, final int version) {
        return configRepository.existsByConfigKeyAndVersion(key, version);
    }

    @Override
    public String getVersionFilePath(final String key, final int version) {
        // JPA 存储不基于文件，返回标识信息
        return "jpa://" + key + "/v" + version;
    }

    @Override
    public LocalDateTime getVersionCreatedTime(final String key, final int version) {
        return configRepository.findByConfigKeyAndVersion(key, version)
                .map(ConfigEntity::getCreatedAt)
                .orElse(null);
    }

    @Override
    public Map<String, Object> getLatestConfig(final String configKey) {
        return getConfig(configKey);
    }

    private Map<String, Object> deserializeConfig(final ConfigEntity entity) {
        try {
            return JacksonHelper.getObjectMapper().readValue(
                    entity.getConfigValue(),
                    new TypeReference<Map<String, Object>>() { }
            );
        } catch (JacksonException e) {
            log.error("Failed to deserialize config for key: {} version: {}", 
                    entity.getConfigKey(), entity.getVersion(), e);
            throw new RuntimeException("Failed to deserialize config", e);
        }
    }
}
