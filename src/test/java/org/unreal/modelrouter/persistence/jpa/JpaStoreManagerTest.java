package org.unreal.modelrouter.persistence.jpa;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.unreal.modelrouter.persistence.jpa.entity.ConfigEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ConfigRepository;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * {@link JpaStoreManager} 的 store 契约守护。
 *
 * <p><b>为什么需要这个类（缺陷史）</b>：{@code saveConfig} 曾经写成
 * {@code if (config == null || config.isEmpty()) return;} —— 空表静默不落库。
 * 而本仓的 store 契约是「把这张表原样落库」：{@code BaseStoreManager} /
 * {@code MemoryStoreManager} 与 {@code FileStoreManager.doSaveConfig} 都是照原样写的。
 * JpaStoreManager 是唯一的偏离者，于是「把集合删空」这个意图无处表达：
 * 上层普遍是 {@code loadAll() → removeIf() → saveAll()}，删掉最后一个条目时正好传空表，
 * 落库被跳过 ⇒ **旧值仍在库里、条目复活，而 REST 接口仍返回 200 成功**。
 *
 * <p>这条路径此前没有任何测试：{@code PoolPersistenceServiceTest} 等用的是 Mockito 的
 * {@code StoreManager} 桩，桩上没有那段早退，断言「saveConfig 被调用过」恒真 ⇒ 绿灯掩盖了缺陷。
 * 因此本类**直接驱动真实的 JpaStoreManager**（只把 JPA 仓库换成有状态的假实现），
 * 断言的是「库里最后留下了什么」，而不是「某个方法被调用过」。
 *
 * <p><b>检测力自证</b>：把 {@code saveConfig} 里补回 {@code config.isEmpty()} 早退，
 * EMPTY-001 / EMPTY-002 必须变红（EMP-001 给出 {@code save never called}）。
 */
@DisplayName("JpaStoreManager 存储契约守护")
class JpaStoreManagerTest {

    private static final String KEY = "pool_definitions";

    /**
     * 构造 {@link JpaStoreManager}（#1377 起构造需要事务管理器：{@code saveConfigVersion}
     * 用 REQUIRES_NEW 模板在 per-key 锁内提交）。这里给一个直通桩 —— 没有外层事务时
     * 模板只执行回调，与生产侧无事务调用方（{@code ApiKeyConfigManager} 等）行为一致。
     */
    private static JpaStoreManager newStoreManager(final ConfigRepository repository) {
        final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new JpaStoreManager(repository, txManager);
    }

    private ConfigRepository repository;
    private JpaStoreManager storeManager;

    /** 单键、单版本的有状态替身：只保留「最新一行」，语义与真实仓库一致。 */
    private final AtomicReference<ConfigEntity> latestRow = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        repository = mock(ConfigRepository.class);
        latestRow.set(null);

        when(repository.findFirstByConfigKeyAndIsLatestTrue(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(latestRow.get()));
        when(repository.findLatestForUpdate(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(latestRow.get()));
        when(repository.save(any(ConfigEntity.class))).thenAnswer(inv -> {
            ConfigEntity entity = inv.getArgument(0);
            latestRow.set(entity);
            return entity;
        });

        storeManager = newStoreManager(repository);
    }

    private Map<String, Object> onePool() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("auto-model", Map.of("poolName", "auto-model", "serviceType", "chat"));
        return m;
    }

    @Nested
    @DisplayName("空表的语义（缺陷回归守卫）")
    class EmptyMapTests {

        @Test
        @DisplayName("EMPTY-001: 空表必须落库，不得静默早退")
        void emptyMapIsPersisted() {
            storeManager.saveConfig(KEY, new HashMap<>());

            ArgumentCaptor<ConfigEntity> captor = ArgumentCaptor.forClass(ConfigEntity.class);
            verify(repository, description("空表也必须写库：早退会让「删除最后一个条目」静默丢失"))
                    .save(captor.capture());
            assertEquals("{}", captor.getValue().getConfigValue(),
                    "空表应序列化为 {} 落库（与 File/Memory 实现同口径）");
        }

        @Test
        @DisplayName("EMPTY-002: 空表覆盖旧值 —— 删空后读回必须是空，而不是旧值")
        void emptyMapOverwritesPreviousValue() {
            storeManager.saveConfig(KEY, onePool());
            assertFalse(storeManager.getConfig(KEY).isEmpty(), "前置：先有一行非空数据");

            // 上层「删掉最后一个条目」就是把集合清空后再 saveAll
            storeManager.saveConfig(KEY, new HashMap<>());

            Map<String, Object> after = storeManager.getConfig(KEY);
            assertNotNull(after, "删空后仍应能读到一行空表（而非 null 或旧值）");
            assertTrue(after.isEmpty(),
                    "删空后读回必须是空表；若仍是旧值，说明空表被静默丢弃 ⇒ 条目会复活");
        }

        @Test
        @DisplayName("EMPTY-003: null 配置不写库（与空表区分开）")
        void nullConfigIsNotPersisted() {
            storeManager.saveConfig(KEY, null);

            verify(repository, never()).save(any(ConfigEntity.class));
        }
    }

    @Nested
    @DisplayName("非空表的既有行为不变")
    class NonEmptyTests {

        @Test
        @DisplayName("SAVE-001: 首次写入创建 version=1 且 isLatest=true")
        void firstWriteCreatesVersionOne() {
            storeManager.saveConfig(KEY, onePool());

            ConfigEntity row = latestRow.get();
            assertNotNull(row);
            assertEquals(KEY, row.getConfigKey());
            assertEquals(1, row.getVersion());
            assertTrue(row.getIsLatest());
        }

        @Test
        @DisplayName("SAVE-002: 再次写入更新同一行，不新增版本")
        void secondWriteUpdatesInPlace() {
            storeManager.saveConfig(KEY, onePool());
            Map<String, Object> other = new LinkedHashMap<>();
            other.put("embed-pool", Map.of("poolName", "embed-pool", "serviceType", "embedding"));
            storeManager.saveConfig(KEY, other);

            assertEquals(1, latestRow.get().getVersion(), "应原地更新最新行，而不是创建新版本");
            verify(repository, times(2)).save(any(ConfigEntity.class));
        }

        @Test
        @DisplayName("SAVE-003: 非空表读回内容与写入一致（序列化往返）")
        void roundTrip() {
            storeManager.saveConfig(KEY, onePool());

            Map<String, Object> back = storeManager.getConfig(KEY);
            assertEquals(1, back.size());
            assertTrue(back.containsKey("auto-model"));
        }
    }

    @Nested
    @DisplayName("原子读-改-写（issue #1657）")
    class AtomicUpdateTests {

        @Test
        @DisplayName("UPDATE-001: mutator 基于存储当前内容，保留其它条目的新增")
        void mutatorStartsFromCurrentStore() {
            storeManager.saveConfig(KEY, onePool());
            // 模拟另一副本先提交了它的新增
            Map<String, Object> external = new LinkedHashMap<>(onePool());
            external.put("external-pool", Map.of("poolName", "external-pool", "serviceType", "chat"));
            storeManager.saveConfig(KEY, external);

            storeManager.updateConfig(KEY, current -> {
                Map<String, Object> next = new LinkedHashMap<>(current);
                next.put("mine", "x");
                return next;
            });

            Map<String, Object> after = storeManager.getConfig(KEY);
            assertTrue(after.containsKey("external-pool"),
                    "另一副本的新增不能被调用方旧快照覆盖（#1657 的核心断言）");
            assertTrue(after.containsKey("mine"));
            assertEquals(3, after.size());
        }

        @Test
        @DisplayName("UPDATE-002: 不存在的 key 由 updateConfig 创建 version=1 且 isLatest")
        void createsWhenAbsent() {
            storeManager.updateConfig(KEY, current -> {
                current.put("k", "v");
                return current;
            });

            ConfigEntity row = latestRow.get();
            assertNotNull(row);
            assertEquals(1, row.getVersion());
            assertTrue(row.getIsLatest());
            assertEquals("v", storeManager.getConfig(KEY).get("k"));
        }

        @Test
        @DisplayName("UPDATE-003: mutator 返回 null 视为空表（可表达「清空该键」）")
        void nullResultMeansEmpty() {
            storeManager.saveConfig(KEY, onePool());
            storeManager.updateConfig(KEY, current -> null);

            assertTrue(storeManager.getConfig(KEY).isEmpty());
        }
    }

    @Nested
    @DisplayName("版本保存的空表语义（issue #1376）")
    class VersionTests {

        @Test
        @DisplayName("EMPTY-004: 显式清空（空 Map）必须产生新版本行，版本号推进")
        void emptyMapVersionIsPersistedAndAdvances() {
            storeManager.saveConfigVersion(KEY, onePool(), 1);
            storeManager.saveConfigVersion(KEY, new HashMap<>(), 2);

            ArgumentCaptor<ConfigEntity> captor = ArgumentCaptor.forClass(ConfigEntity.class);
            verify(repository, times(2))
                    .save(captor.capture());
            ConfigEntity last = captor.getValue();
            assertEquals(2, last.getVersion(), "版本号必须推进到 2（显式清空必须产生版本行：早退会让清空不产生版本号、其它副本收不到）");
            assertEquals("{}", last.getConfigValue(), "空 Map 应序列化为 {} 落库");
            assertTrue(last.getIsLatest());
        }

        @Test
        @DisplayName("EMPTY-005: 下游按版本号读回空配置（而非 null 或旧值）")
        void emptyMapVersionIsReadableAsEmpty() {
            storeManager.saveConfigVersion(KEY, onePool(), 1);
            storeManager.saveConfigVersion(KEY, new HashMap<>(), 2);
            when(repository.findByConfigKeyAndVersion(KEY, 2))
                    .thenAnswer(inv -> Optional.ofNullable(latestRow.get()));

            Map<String, Object> back = storeManager.getConfigByVersion(KEY, 2);
            assertNotNull(back, "清空版本必须可读（空 Map 而非 null）");
            assertTrue(back.isEmpty(), "读回必须是空配置，而不是旧值");
        }

        @Test
        @DisplayName("EMPTY-006: null 配置的版本不写库（与空 Map 区分开）")
        void nullVersionIsNotPersisted() {
            storeManager.saveConfigVersion(KEY, null, 3);

            verify(repository, never()).save(any(ConfigEntity.class));
        }
    }
}
