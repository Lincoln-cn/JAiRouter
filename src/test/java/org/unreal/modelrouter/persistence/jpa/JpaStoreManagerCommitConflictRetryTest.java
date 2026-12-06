package org.unreal.modelrouter.persistence.jpa;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.unreal.modelrouter.persistence.jpa.entity.ConfigEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ConfigRepository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code saveConfig} 的提交点冲突重试（#1453）。
 *
 * <p>缺陷史：旧实现把 {@code saveConfig} 标成 {@code @Transactional}(REQUIRED)，而
 * {@code upsertOnce} 里的 {@code save} 要到代理层提交才 flush —— 唯一约束
 * {@code uk_config_data_key_version} 的冲突发生在方法返回之后，方法内的 catch 永远捕不到，
 * {@code MAX_SAVE_ATTEMPTS} 是死代码，跨副本并发时冲突直接抛给调用方。</p>
 *
 * <p>修复后写入走 {@code REQUIRES_NEW} 事务模板，提交点落在重试循环内。这里用事务管理器
 * 在第一次 commit 时抛 {@link DataIntegrityViolationException} 模拟真实时机，
 * 断言重试会再提交一次、调用方不感知冲突。</p>
 */
@DisplayName("JpaStoreManager saveConfig 提交点冲突重试")
class JpaStoreManagerCommitConflictRetryTest {

    private static Map<String, Object> payload() {
        return Map.of("marker", "retry");
    }

    @Test
    @DisplayName("首次提交撞唯一约束、重试提交成功后调用方不感知")
    void commitConflictIsRetried() {
        ConfigRepository repository = mock(ConfigRepository.class);
        // 第一次查询：对方尚未提交，查不到 → 走插入分支；第二次：对方已提交，走更新分支
        when(repository.findFirstByConfigKeyAndIsLatestTrue(eq("pools")))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(ConfigEntity.builder()
                        .id(7L)
                        .configKey("pools")
                        .configValue("{\"marker\":\"peer\"}")
                        .version(1)
                        .isLatest(true)
                        .build()));
        when(repository.save(any(ConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        final AtomicInteger commits = new AtomicInteger();
        doAnswer(invocation -> {
            if (commits.incrementAndGet() == 1) {
                throw new DataIntegrityViolationException(
                        "uk_config_data_key_version: duplicate (pools, 1)");
            }
            return null;
        }).when(txManager).commit(any(TransactionStatus.class));

        JpaStoreManager storeManager = new JpaStoreManager(repository, txManager);

        assertDoesNotThrow(() -> storeManager.saveConfig("pools", payload()),
                "提交点冲突必须被重试逻辑捕获，不能抛给调用方");
        assertEquals(2, commits.get(), "第一次提交冲突后必须再提交一次");
        verify(repository, times(2)).findFirstByConfigKeyAndIsLatestTrue("pools");
    }

    @Test
    @DisplayName("连续冲突达到上限时如实抛出，不无限重试")
    void repeatedCommitConflictsFailFast() {
        ConfigRepository repository = mock(ConfigRepository.class);
        when(repository.findFirstByConfigKeyAndIsLatestTrue(eq("pools"))).thenReturn(Optional.empty());
        when(repository.save(any(ConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        doAnswer(invocation -> {
            throw new DataIntegrityViolationException("uk_config_data_key_version: duplicate");
        }).when(txManager).commit(any(TransactionStatus.class));

        JpaStoreManager storeManager = new JpaStoreManager(repository, txManager);

        boolean failed = false;
        try {
            storeManager.saveConfig("pools", payload());
        } catch (DataIntegrityViolationException expected) {
            failed = true;
        }
        assertEquals(true, failed, "重试次数用尽后必须如实抛出");
        verify(repository, times(3)).findFirstByConfigKeyAndIsLatestTrue("pools");
    }
    @Test
    @DisplayName("提交阶段抛死锁/锁超时也会重试（#1583）")
    void pessimisticLockFailureIsRetried() {
        ConfigRepository repository = mock(ConfigRepository.class);
        when(repository.findFirstByConfigKeyAndIsLatestTrue(eq("pools"))).thenReturn(Optional.empty());
        when(repository.save(any(ConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        final AtomicInteger commits = new AtomicInteger();
        doAnswer(invocation -> {
            if (commits.incrementAndGet() == 1) {
                throw new DeadlockLoserDataAccessException("deadlock detected (40P01)", null);
            }
            return null;
        }).when(txManager).commit(any(TransactionStatus.class));

        JpaStoreManager storeManager = new JpaStoreManager(repository, txManager);

        assertDoesNotThrow(() -> storeManager.saveConfig("pools", payload()),
                "死锁应被当作并发冲突重试，而不是直接 500");
        assertEquals(2, commits.get(), "第一次提交死锁后必须再提交一次");
    }

    @Test
    @DisplayName("版本行与当前配置行在同一次事务里提交（#1582）")
    void saveConfigWithVersionCommitsOnce() {
        ConfigRepository repository = mock(ConfigRepository.class);
        when(repository.findAllVersionsByConfigKey(eq("app"))).thenReturn(List.of(1, 2));
        when(repository.findFirstByConfigKeyAndIsLatestTrue(eq("app"))).thenReturn(Optional.empty());
        when(repository.save(any(ConfigEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        final AtomicInteger commits = new AtomicInteger();
        doAnswer(invocation -> {
            commits.incrementAndGet();
            return null;
        }).when(txManager).commit(any(TransactionStatus.class));

        JpaStoreManager storeManager = new JpaStoreManager(repository, txManager);

        final int version = storeManager.saveConfigWithVersion("app", payload());

        assertEquals(3, version, "版本号应为现有最大值 + 1");
        assertEquals(1, commits.get(), "版本写入与当前配置写入必须共用一次提交");
        verify(repository, times(1)).markAllAsNotLatest("app");
    }
}
