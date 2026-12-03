package org.unreal.modelrouter.persistence.jpa;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.unreal.modelrouter.persistence.jpa.entity.ConfigEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ConfigRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code saveConfigVersion} 并发竞态的守护（#1377）.
 *
 * <p><b>缺陷史</b>：{@code saveConfigVersion} 把「{@code markAllAsNotLatest} → 插入新
 * {@code is_latest} 行」两步写放在 {@code @Transactional}（REQUIRED）里且<b>无任何 per-key 锁</b>
 * —— 对比 {@code saveConfig} 有 {@code saveLocks} 串行化 check-then-act（#1249）。
 * 两个线程交错执行时：双方的 {@code markAllAsNotLatest} 都发生在任一插入之前（各自的
 * UPDATE 快照看不到对方未提交的 INSERT），随后各插入一行 {@code is_latest=true}
 * ⇒ 库里出现两行 latest；或高版本先完成、低版本后完成 ⇒ 低版本行接管 latest 标记，
 * 「最新行内容与版本号错位」。两种结果都破坏 V22 迁移（#1349）确立的不变量
 * 「{@code is_latest=true} 的行 = {@code MAX(version)} 的行」。</p>
 *
 * <p><b>本类的检出机制</b>：假仓库的 {@code markAllAsNotLatest} 挂一个
 * {@code CountDownLatch(2)} 门闩，强制「双方都到过 markAll 才放行」—— 这正是缺陷的
 * 确定性交错（修复前必双 latest）。修复后 per-key 锁使两线程串行，第二个线程根本进不到
 * 并发交错里（门闩限时 500ms 防止拖成假红）。假仓库同时模拟
 * {@code uk_config_data_key_version} 唯一约束（与 {@code JpaStoreManagerSaveRaceTest} 同款）。</p>
 *
 * <p><b>检测力自证</b>：把 {@code saveConfigVersion} 改回原状（去掉锁、去掉「大者胜」比较、
 * 无条件 markAll + isLatest(true)），V-RACE-001 必须变红（两行 is_latest），
 * V-RACE-002 必须变红（low 版本接管 latest）。</p>
 */
@DisplayName("JpaStoreManager saveConfigVersion 并发竞态")
class JpaStoreManagerSaveConfigVersionRaceTest {

    private static final String KEY = "api_keys";

    private ConfigRepository repository;
    private final List<ConfigEntity> rows = new ArrayList<>();
    private long nextId = 1;

    /**
     * 竞态门闩：非空时 {@code markAllAsNotLatest} 里 countDown 后限时等待，
     * 强制「双方的 markAll 都先于任一 insert」（缺陷的确定性交错）。
     */
    private volatile CountDownLatch markAllGate = null;

    @BeforeEach
    void setUp() {
        rows.clear();
        nextId = 1;
        repository = mock(ConfigRepository.class);

        when(repository.findFirstByConfigKeyAndIsLatestTrue(anyString()))
                .thenAnswer(inv -> rows.stream()
                        .filter(row -> KEY.equals(row.getConfigKey())
                                && Boolean.TRUE.equals(row.getIsLatest()))
                        .findFirst());

        doAnswer(inv -> {
            final CountDownLatch gate = markAllGate;
            if (gate != null) {
                gate.countDown();
                // 限时等待：修复后第二个线程进不到并发交错里，一方超时即继续，
                // 不把测试拖成假红。
                gate.await(500, TimeUnit.MILLISECONDS);
            }
            synchronized (rows) {
                rows.forEach(row -> row.setIsLatest(false));
            }
            return null;
        }).when(repository).markAllAsNotLatest(anyString());

        when(repository.save(any(ConfigEntity.class))).thenAnswer(inv -> {
            ConfigEntity entity = inv.getArgument(0);
            synchronized (rows) {
                if (entity.getId() == null) {
                    boolean duplicated = rows.stream().anyMatch(row ->
                            row.getConfigKey().equals(entity.getConfigKey())
                                    && row.getVersion().equals(entity.getVersion()));
                    if (duplicated) {
                        throw new DataIntegrityViolationException(
                                "uk_config_data_key_version: duplicate (" + entity.getConfigKey()
                                        + ", " + entity.getVersion() + ")");
                    }
                    entity.setId(nextId++);
                    rows.add(entity);
                }
                return entity;
            }
        });
    }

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

    private Map<String, Object> payload(final String marker, final int expectVersion) {
        return Map.of("marker", marker, "expectVersion", expectVersion);
    }

    private String describeRows() {
        StringBuilder sb = new StringBuilder();
        for (ConfigEntity row : rows) {
            sb.append(String.format("[id=%d version=%d isLatest=%s content=%s]",
                    row.getId(), row.getVersion(), row.getIsLatest(), row.getConfigValue()));
        }
        return sb.toString();
    }

    @Test
    @DisplayName("V-RACE-001 双线程交错只留一行 is_latest，且行内容与版本号一致")
    void concurrentSaveConfigVersionLeavesExactlyOneLatest() throws Exception {
        markAllGate = new CountDownLatch(2);
        JpaStoreManager storeManager = newStoreManager(repository);

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Runnable saveV5 = () -> {
            try {
                assertTrue(start.await(5, TimeUnit.SECONDS), "并发未能按时起跑");
                storeManager.saveConfigVersion(KEY, payload("a", 5), 5);
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        };
        Runnable saveV6 = () -> {
            try {
                assertTrue(start.await(5, TimeUnit.SECONDS), "并发未能按时起跑");
                storeManager.saveConfigVersion(KEY, payload("b", 6), 6);
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        };

        new Thread(saveV5, "save-version-5").start();
        new Thread(saveV6, "save-version-6").start();
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS), "并发保存未能按时完成");
        if (failure.get() != null) {
            fail("并发保存抛出异常：" + failure.get());
        }

        List<ConfigEntity> latestRows = rows.stream()
                .filter(row -> Boolean.TRUE.equals(row.getIsLatest()))
                .toList();
        assertEquals(1, latestRows.size(), "is_latest=true 的行必须恰好一行，实际：" + describeRows());

        // 内容与版本号不错位：每行的 payload.expectVersion 与行的 version 一致
        for (ConfigEntity row : rows) {
            assertTrue(row.getConfigValue().contains("\"expectVersion\":" + row.getVersion()),
                    "行内容与版本号错位：version=" + row.getVersion() + " content=" + row.getConfigValue());
        }

        // 不变量（V22/#1349）：latest 行必须是最大版本行
        ConfigEntity latest = latestRows.get(0);
        assertEquals(6, latest.getVersion(), "latest 必须指向最大版本行，实际：" + describeRows());
        assertTrue(latest.getConfigValue().contains("\"marker\":\"b\""),
                "latest 行内容应为高版本那份，实际：" + latest.getConfigValue());
    }

    @Test
    @DisplayName("V-RACE-002 高版本先完成、低版本后完成：低版本只作历史行，不抢 latest")
    void lateLowVersionDoesNotStealLatest() {
        markAllGate = null;
        JpaStoreManager storeManager = newStoreManager(repository);

        // 完成顺序倒挂：先写 v6，后写 v5（并发交错的收尾形态）
        storeManager.saveConfigVersion(KEY, payload("b", 6), 6);
        storeManager.saveConfigVersion(KEY, payload("a", 5), 5);

        assertEquals(2, rows.size(), "低版本应作为历史行保留，实际：" + describeRows());

        List<ConfigEntity> latestRows = rows.stream()
                .filter(row -> Boolean.TRUE.equals(row.getIsLatest()))
                .toList();
        assertEquals(1, latestRows.size(), "is_latest=true 的行必须恰好一行，实际：" + describeRows());
        ConfigEntity latest = latestRows.get(0);
        assertEquals(6, latest.getVersion(), "latest 必须指向最大版本行（大者胜），实际：" + describeRows());
        assertTrue(latest.getConfigValue().contains("\"marker\":\"b\""),
                "latest 行内容应为高版本那份，实际：" + latest.getConfigValue());

        // 低版本行仍在（历史可查），且内容与自身版本号一致
        ConfigEntity history = rows.stream()
                .filter(row -> Integer.valueOf(5).equals(row.getVersion()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("v5 历史行丢失：" + describeRows()));
        assertEquals(Boolean.FALSE, history.getIsLatest(), "v5 行不得带 latest 标记：" + describeRows());
        assertTrue(history.getConfigValue().contains("\"expectVersion\":5"),
                "v5 行内容与版本号错位：" + history.getConfigValue());
    }
}
