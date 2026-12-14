package org.unreal.modelrouter.router.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.persistence.jpa.repository.CacheCrossTenantAuditRepository;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 语义缓存命中审计清理的分片行为（#1857）。
 */
class SemanticCacheAuditServiceTest {

    private CacheCrossTenantAuditRepository repository;
    private SemanticCacheAuditService service;

    @BeforeEach
    void setUp() {
        repository = mock(CacheCrossTenantAuditRepository.class);
        service = new SemanticCacheAuditService(repository);
    }

    @Test
    @DisplayName("过期审计记录按批分片：满批继续、残批即停（#1857）")
    void cleanupExpiredBatchesAndStopsOnShortBatch() {
        final List<Long> fullBatch = new ArrayList<>();
        for (long i = 0; i < 1000; i++) {
            fullBatch.add(i);
        }
        when(repository.findIdsByCreatedAtBefore(any(), any()))
                .thenReturn(fullBatch, List.of(1000L, 1001L));

        assertThat(service.cleanupExpired()).isEqualTo(1002);
        verify(repository, times(2)).deleteAllByIdInBatch(any());
        verify(repository, times(2)).findIdsByCreatedAtBefore(any(), any());
    }

    @Test
    @DisplayName("无过期记录时不触发删除（#1857）")
    void cleanupExpiredNoRows() {
        when(repository.findIdsByCreatedAtBefore(any(), any())).thenReturn(List.of());

        assertThat(service.cleanupExpired()).isZero();
        verify(repository, times(0)).deleteAllByIdInBatch(any());
    }
}
