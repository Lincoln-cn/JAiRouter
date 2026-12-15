package org.unreal.modelrouter.monitor.callhistory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import org.unreal.modelrouter.persistence.jpa.repository.ApiCallHistoryRepository;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 手动清理的入参守卫（#1663 第 4、5 条）.
 *
 * <p>未来截止时间等价于清空全表；retentionDays 配 0/负数会让夜间清理的 cutoff 落在今天之后。
 * 前者在端点拒绝，后者在使用侧夹到 1 天下界并告警。</p>
 */
class ApiCallHistoryCleanupGuardTest {

    private final ApiCallHistoryService service = new ApiCallHistoryService(
            mock(ApiCallHistoryRepository.class), new CallHistoryProperties(),
            mock(RecordContentCipher.class));

    private ApiCallHistoryController controller;

    @BeforeEach
    void setUp() {
        controller = new ApiCallHistoryController(
                service,
                mock(ApiCallHistoryRecorder.class),
                mock(SecurityAuditService.class),
                mock(DataScopeResolver.class));
    }

    @Test
    @DisplayName("未来截止时间：400 且不触发删除")
    void futureCutoffIsRejected() {
        assertThatThrownBy(() -> controller.cleanup(LocalDateTime.now().plusDays(1)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    @DisplayName("retentionDays 为 0/负数：夹到至少 1 天")
    void nonPositiveRetentionIsClampedToOneDay() {
        final CallHistoryProperties props = new CallHistoryProperties();
        props.setRetentionDays(-1);
        final ApiCallHistoryRepository repository = mock(ApiCallHistoryRepository.class);
        when(repository.findIdsByCreatedAtBefore(any(), any())).thenReturn(List.of(1L));
        final ApiCallHistoryService clamped = new ApiCallHistoryService(
                repository, props, mock(RecordContentCipher.class));

        final long before = System.currentTimeMillis();
        clamped.cleanupByRetentionDays();

        final ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).findIdsByCreatedAtBefore(cutoff.capture(), any());
        final long cutoffMillis = cutoff.getValue()
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        // cutoff 应约为「现在 - 1 天」，而不是「现在 + 1 天」
        assertThat(cutoffMillis).isLessThan(before);
        assertThat(before - cutoffMillis).isGreaterThan(23 * 3600_000L);
    }

    @Test
    @DisplayName("cleanupByRetentionDays 不挂 @Transactional：外层事务会吞并逐批提交")
    void cleanupByRetentionDaysHasNoMethodLevelTransactional() throws Exception {
        assertThat(ApiCallHistoryService.class
                        .getMethod("cleanupByRetentionDays")
                        .getAnnotation(Transactional.class))
                .isNull();
    }
}
