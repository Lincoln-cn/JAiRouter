/*
 * Copyright (c) 2025 JAiRouter Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.unreal.modelrouter.auth.security.service.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.unreal.modelrouter.common.dto.BlacklistStatsDTO;
import org.unreal.modelrouter.common.dto.AddBlacklistRequest;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistStatus;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistType;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.RiskLevel;
import org.unreal.modelrouter.persistence.jpa.repository.SecurityBlacklistRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 黑名单统计的"契约面字段"测试（issue #501）。
 *
 * <p>回归点：{@code highRiskCount} / {@code criticalRiskCount} / {@code lastAddedAt} /
 * {@code lastExpiredAt} / {@code lastCleanupAt} 这 5 个字段曾在 DTO 里声明、**生产者从不赋值**，
 * 于是响应里恒为 null。这里断言它们现在有真实来源。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SecurityBlacklistServiceImpl 统计契约测试")
class SecurityBlacklistServiceImplTest {

    @Mock
    private SecurityBlacklistRepository repository;

    @InjectMocks
    private SecurityBlacklistServiceImpl service;

    private void stubEmptyBaseline() {
        when(repository.countByStatus(any())).thenReturn(0L);
        when(repository.countByType(any())).thenReturn(List.of());
        when(repository.countByStatusAndRiskLevelIn(any(), any())).thenReturn(0L);
        when(repository.findMaxAddedAt(any())).thenReturn(null);
        when(repository.findMaxExpiresAt(any())).thenReturn(null);
    }

    @Test
    @DisplayName("TOKEN 类型不再接受新增（issue #1863）")
    void tokenTypeAdditionIsRejected() {
        AddBlacklistRequest request = AddBlacklistRequest.builder()
                .blacklistType("TOKEN")
                .targetValue("token-hash")
                .build();

        assertThrows(IllegalArgumentException.class,
                () -> service.addToBlacklist(request, "admin"));
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("批量添加中的 TOKEN 条目被跳过、其余类型照常登记（issue #1863）")
    void batchSkipsTokenAndKeepsOtherTypes() {
        when(repository.findByBlacklistTypeAndTargetValue(BlacklistType.IP, "10.0.0.1"))
                .thenReturn(Optional.empty());
        SecurityBlacklistEntity saved = SecurityBlacklistEntity.builder()
                .blacklistType(BlacklistType.IP)
                .targetValue("10.0.0.1")
                .targetHash("hash")
                .status(BlacklistStatus.ACTIVE)
                .build();
        when(repository.save(any(SecurityBlacklistEntity.class))).thenReturn(saved);

        int added = service.batchAddToBlacklist(List.of(
                AddBlacklistRequest.builder().blacklistType("TOKEN").targetValue("token-hash").build(),
                AddBlacklistRequest.builder().blacklistType("IP").targetValue("10.0.0.1").build()),
                "admin");

        assertEquals(1, added);
        verify(repository).save(any(SecurityBlacklistEntity.class));
    }

    @Test
    @DisplayName("风险计数与最近时间来自仓库，不再恒为 null")
    void statsExposeRiskCountsAndTimestamps() {
        stubEmptyBaseline();
        when(repository.countByStatus(BlacklistStatus.ACTIVE)).thenReturn(3L);
        when(repository.countByType(BlacklistStatus.ACTIVE)).thenReturn(List.of(
                new Object[]{BlacklistType.TOKEN, 2L},
                new Object[]{BlacklistType.IP, 1L}));
        when(repository.countByStatusAndRiskLevelIn(
                BlacklistStatus.ACTIVE, List.of(RiskLevel.HIGH))).thenReturn(2L);
        when(repository.countByStatusAndRiskLevelIn(
                BlacklistStatus.ACTIVE, List.of(RiskLevel.CRITICAL))).thenReturn(1L);
        when(repository.findMaxAddedAt(BlacklistStatus.ACTIVE))
                .thenReturn(LocalDateTime.of(2026, 1, 1, 10, 0, 0));
        when(repository.findMaxExpiresAt(BlacklistStatus.EXPIRED))
                .thenReturn(LocalDateTime.of(2026, 1, 2, 11, 30, 0));

        BlacklistStatsDTO stats = service.getBlacklistStats();

        assertEquals(3L, stats.getTotalActive());
        assertEquals(2L, stats.getHighRiskCount(), "高风险计数必须来自仓库统计");
        assertEquals(1L, stats.getCriticalRiskCount(), "严重风险计数必须来自仓库统计");
        assertEquals("2026-01-01T10:00:00", stats.getLastAddedAt());
        assertEquals("2026-01-02T11:30:00", stats.getLastExpiredAt());
        assertNull(stats.getLastCleanupAt(), "尚未发生有效清理时应为 null，而不是伪造时间");
    }

    @Test
    @DisplayName("清理确实标记了过期条目后，lastCleanupAt 才有值")
    void cleanupSetsLastCleanupAtOnlyWhenItMarksEntries() {
        stubEmptyBaseline();
        when(repository.markExpired(any(), any(), any())).thenReturn(0);
        when(repository.findIdsByStatusAndExpiresAtBefore(any(), any(), any())).thenReturn(List.of());

        service.cleanupExpiredEntries();
        assertNull(service.getBlacklistStats().getLastCleanupAt(),
                "没有条目被标记为过期时不应更新时间");

        when(repository.markExpired(any(), any(), any())).thenReturn(2);
        service.cleanupExpiredEntries();
        assertNotNull(service.getBlacklistStats().getLastCleanupAt(),
                "标记了过期条目后应记录清理时间");
    }

    @Test
    @DisplayName("清理过期条目按批删除并受单轮上限约束")
    void cleanupExpiredEntriesBatchesAndCapsPerRun() {
        stubEmptyBaseline();
        when(repository.markExpired(any(), any(), any())).thenReturn(0);
        final List<Long> fullBatch = java.util.stream.LongStream.rangeClosed(1, 1000).boxed().toList();
        when(repository.findIdsByStatusAndExpiresAtBefore(any(), any(), any())).thenReturn(fullBatch);

        assertEquals(200_000, service.cleanupExpiredEntries());
        verify(repository, org.mockito.Mockito.times(200)).deleteAllByIdInBatch(fullBatch);
    }

    @Test
    @DisplayName("分页 page/size 负值与超大值被夹取（#1926）")
    void getBlacklistPageClampsInvalidPaging() {
        when(repository.findAll(any(PageRequest.class))).thenReturn(Page.empty());

        service.getBlacklistPage(null, null, -1, 0);
        service.getBlacklistPage(null, null, 0, 1000);

        ArgumentCaptor<PageRequest> captor = ArgumentCaptor.forClass(PageRequest.class);
        verify(repository, times(2)).findAll(captor.capture());
        PageRequest first = captor.getAllValues().get(0);
        assertEquals(0, first.getPageNumber());
        assertEquals(1, first.getPageSize());
        PageRequest second = captor.getAllValues().get(1);
        assertEquals(0, second.getPageNumber());
        assertEquals(100, second.getPageSize());
    }
}
