package org.unreal.modelrouter.persistence.jpa.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.persistence.jpa.entity.PiiTokenVaultEntity;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity;
import org.unreal.modelrouter.persistence.jpa.entity.TraceArchiveEntity;
import org.unreal.modelrouter.persistence.jpa.entity.UiPageViewEntity;

/**
 * 清理类批量删除在「没有外层事务」时也必须能执行（#1499）。
 *
 * <p>四处清理都由定时任务驱动，调用方不带事务上下文；{@code @Modifying} 查询缺少事务时
 * Hibernate 会抛 {@code TransactionRequiredException: No active transaction for update or delete query}。
 * 本测试刻意把测试方法排除在事务之外（{@code NOT_SUPPORTED}），只在准备数据时显式开事务，
 * 以此复现定时任务的真实调用条件。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("清理类批量删除的事务边界（#1499）")
class CleanupQueryTransactionIntegrationTest {

    @Autowired
    private SecurityAuditEventRepository securityAuditEventRepository;

    @Autowired
    private UiPageViewRepository uiPageViewRepository;

    @Autowired
    private PiiTokenVaultRepository piiTokenVaultRepository;

    @Autowired
    private TraceArchiveRepository traceArchiveRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void cleanUp() {
        runInTransaction(() -> {
            securityAuditEventRepository.deleteAll();
            uiPageViewRepository.deleteAll();
            piiTokenVaultRepository.deleteAll();
            traceArchiveRepository.deleteAll();
        });
    }

    @Test
    @DisplayName("安全审计事件过期清理：无外层事务也能删除，且只删过期记录")
    void securityAuditEventCleanup_withoutOuterTransaction() {
        LocalDateTime cutoff = LocalDateTime.now().minusHours(1);
        runInTransaction(() -> {
            securityAuditEventRepository.save(SecurityAuditEventEntity.builder()
                    .eventId("expired-1")
                    .eventType(AuditEventType.values()[0])
                    .timestamp(cutoff.minusMinutes(5))
                    .success(true)
                    .build());
            securityAuditEventRepository.save(SecurityAuditEventEntity.builder()
                    .eventId("fresh-1")
                    .eventType(AuditEventType.values()[0])
                    .timestamp(cutoff.plusMinutes(5))
                    .success(true)
                    .build());
        });

        int deleted = securityAuditEventRepository.deleteByTimestampBefore(cutoff);

        assertThat(deleted).isEqualTo(1);
        assertThat(securityAuditEventRepository.findAll())
                .extracting(SecurityAuditEventEntity::getEventId)
                .containsExactly("fresh-1");
    }

    @Test
    @DisplayName("页面访问过期清理：无外层事务也能删除")
    void uiPageViewCleanup_withoutOuterTransaction() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(1);
        runInTransaction(() -> {
            uiPageViewRepository.save(UiPageViewEntity.builder()
                    .userId("u1").path("/old").viewedAt(cutoff.minusHours(1)).build());
            uiPageViewRepository.save(UiPageViewEntity.builder()
                    .userId("u1").path("/new").viewedAt(cutoff.plusHours(1)).build());
        });

        List<Long> ids = uiPageViewRepository.findIdsByViewedAtBefore(cutoff, PageRequest.of(0, 100));
        uiPageViewRepository.deleteAllByIdInBatch(ids);
        int deleted = ids.size();

        assertThat(deleted).isEqualTo(1);
        assertThat(uiPageViewRepository.findAll())
                .extracting(UiPageViewEntity::getPath)
                .containsExactly("/new");
    }

    @Test
    @DisplayName("PII 占位符过期清理：无外层事务也能删除")
    void piiTokenVaultCleanup_withoutOuterTransaction() {
        LocalDateTime now = LocalDateTime.now();
        runInTransaction(() -> {
            piiTokenVaultRepository.save(PiiTokenVaultEntity.builder()
                    .scopeId("s1").placeholder("p-old").ciphertext("c-old")
                    .createdAt(now.minusDays(2)).expiresAt(now.minusDays(1)).build());
            piiTokenVaultRepository.save(PiiTokenVaultEntity.builder()
                    .scopeId("s1").placeholder("p-new").ciphertext("c-new")
                    .createdAt(now).expiresAt(now.plusDays(1)).build());
        });

        List<Long> ids = piiTokenVaultRepository.findIdsByExpiresAtBefore(now, PageRequest.of(0, 100));
        piiTokenVaultRepository.deleteAllByIdInBatch(ids);
        int deleted = ids.size();

        assertThat(deleted).isEqualTo(1);
        assertThat(piiTokenVaultRepository.findAll())
                .extracting(PiiTokenVaultEntity::getPlaceholder)
                .containsExactly("p-new");
    }

    @Test
    @DisplayName("链路归档过期清理：无外层事务也能删除")
    void traceArchiveCleanup_withoutOuterTransaction() {
        Instant cutoff = Instant.now().minusSeconds(60);
        runInTransaction(() -> {
            traceArchiveRepository.save(TraceArchiveEntity.builder()
                    .traceId("old-trace").createdAt(cutoff.minusSeconds(60))
                    .errorCount(0).spansJson("[]").build());
            traceArchiveRepository.save(TraceArchiveEntity.builder()
                    .traceId("new-trace").createdAt(cutoff.plusSeconds(60))
                    .errorCount(0).spansJson("[]").build());
        });

        List<String> ids = traceArchiveRepository.findIdsByCreatedAtBefore(cutoff, PageRequest.of(0, 100));
        traceArchiveRepository.deleteAllByIdInBatch(ids);
        int deleted = ids.size();

        assertThat(deleted).isEqualTo(1);
        assertThat(traceArchiveRepository.findAll())
                .extracting(TraceArchiveEntity::getTraceId)
                .containsExactly("new-trace");
    }

    private void runInTransaction(Runnable action) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> action.run());
    }
}
