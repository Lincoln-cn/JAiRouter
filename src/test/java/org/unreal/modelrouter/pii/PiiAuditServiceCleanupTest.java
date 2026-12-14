package org.unreal.modelrouter.pii;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.persistence.jpa.repository.PiiAccessAuditRepository;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 可逆脱敏审计清理的分片行为（#1857）。
 */
class PiiAuditServiceCleanupTest {

    private PiiAccessAuditRepository repository;
    private PiiAuditService service;

    @BeforeEach
    void setUp() {
        repository = mock(PiiAccessAuditRepository.class);
        service = new PiiAuditService(repository);
    }

    @Test
    @DisplayName("过期审计记录按批分片：满批继续、残批即停（#1857）")
    void cleanupBatchesAndStopsOnShortBatch() {
        final List<Long> fullBatch = new ArrayList<>();
        for (long i = 0; i < 1000; i++) {
            fullBatch.add(i);
        }
        when(repository.findIdsByCreatedAtBefore(any(), any()))
                .thenReturn(fullBatch, List.of(1000L));

        assertThat(service.cleanup(30)).isEqualTo(1001);
        verify(repository, times(2)).deleteAllByIdInBatch(any());
    }

    @Test
    @DisplayName("保留天数非正时跳过清理（#1857）")
    void cleanupSkipsNonPositiveRetention() {
        assertThat(service.cleanup(0)).isZero();
        verify(repository, never()).findIdsByCreatedAtBefore(any(), any());
    }
}
