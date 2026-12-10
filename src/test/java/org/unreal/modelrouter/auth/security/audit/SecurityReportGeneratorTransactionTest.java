package org.unreal.modelrouter.auth.security.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity.RiskLevel;
import org.unreal.modelrouter.persistence.jpa.repository.SecurityAuditEventRepository;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.Collection;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1642：{@link SecurityReportGenerator#cleanupExpiredLogs} 的返回类型是
 * {@code Mono}、执行在 {@code boundedElastic} 上，方法级 {@code @Transactional}
 * 与执行线程分离、实际不生效。
 *
 * <p>本测试钉住两点：① 方法上不再出现 {@code @Transactional}（防止后人加回）；
 * ② 删除失败以 {@code onError} 传播而不是被吞掉。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SecurityReportGenerator 清理事务口径（#1642）")
class SecurityReportGeneratorTransactionTest {

    @Mock
    private SecurityAuditEventRepository auditRepository;

    @Mock
    private AuditEntityMapper entityMapper;

    private SecurityReportGenerator generator;

    @BeforeEach
    void setUp() {
        generator = new SecurityReportGenerator(auditRepository, entityMapper);
    }

    @Test
    @DisplayName("方法级不得再挂 @Transactional：事务由仓库层单条 DELETE 保证")
    void cleanupExpiredLogs_hasNoMethodLevelTransactional() throws Exception {
        assertNull(SecurityReportGenerator.class
                        .getMethod("cleanupExpiredLogs", int.class)
                        .getAnnotation(Transactional.class),
                "cleanupExpiredLogs(int) 不应再标注 @Transactional（注解与 Mono 执行线程分离）");
        assertNull(SecurityReportGenerator.class
                        .getMethod("cleanupExpiredLogs", int.class, Collection.class)
                        .getAnnotation(Transactional.class),
                "cleanupExpiredLogs(int, Collection) 不应再标注 @Transactional（注解与 Mono 执行线程分离）");
    }

    @Test
    @DisplayName("删除失败：异常原样传播，不得静默返回成功")
    void cleanupExpiredLogs_propagatesRepositoryFailure() {
        when(auditRepository.findIdsByTimestampBeforeAndRiskLevelIn(any(), anyCollection(), any()))
                .thenThrow(new IllegalStateException("db unavailable"));

        StepVerifier.create(generator.cleanupExpiredLogs(30, java.util.List.of(RiskLevel.LOW)))
                .expectErrorMatches(error -> error instanceof IllegalStateException
                        && "db unavailable".equals(error.getMessage()))
                .verify(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("正常路径：返回删除条数并透传风险等级")
    void cleanupExpiredLogs_returnsDeletedCount() {
        when(auditRepository.findIdsByTimestampBeforeAndRiskLevelIn(any(), anyCollection(), any()))
                .thenReturn(java.util.List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L))
                .thenReturn(java.util.List.of());

        StepVerifier.create(generator.cleanupExpiredLogs(30, java.util.List.of(RiskLevel.LOW, RiskLevel.HIGH)))
                .expectNext(7L)
                .verifyComplete();

        verify(auditRepository).deleteAllByIdInBatch(java.util.List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L));
    }
}
