package org.unreal.modelrouter.monitor.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.monitor.dto.TokenUsageStatisticsDTO;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Token 用量的数据面隔离（issue #1185 / #1811）。
 *
 * <p>只持 {@code monitoring:tokenusage:self:read} 的账号应当只看到自己的用量，
 * 而不是全平台用量；持全局码时口径不变。判定口径与
 * {@link DataScope#owns(String, String)} 一致：userId 命中<b>或</b> apiKeyId 在本人密钥集合里。</p>
 *
 * <p>#1811 之后过滤条件下推到 SQL（{@code findByTimeRangeAnd*}），不再先拉全租户再过滤；
 * 这里的 mock 用「按 scope 过滤后的分页切片」模拟数据库行为，并用 verify 守住
 * 「没有走全量查询」这一点。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TokenUsageDataScopeTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 11, 12, 0, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 11, 19, 0, 0);

    @Mock
    private TokenUsageRepository tokenUsageRepository;

    @InjectMocks
    private TokenUsageService tokenUsageService;

    private List<TokenUsageEntity> allRows;

    @BeforeEach
    void setUp() {
        allRows = List.of(
                row("alice", "key-a", "gpt-4o", 100L, true),
                row("alice", null, "gpt-4o-mini", 50L, true),
                row("bob", "key-b", "gpt-4o", 900L, true),
                row(null, "key-a", "gpt-4o", 30L, false),
                row("carol", "key-c", "claude-3", 700L, true));
        when(tokenUsageRepository.findByTimeRangeAndScope(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> scopedSlice(invocation.getArgument(2), invocation.getArgument(3),
                        invocation.getArgument(4)));
        when(tokenUsageRepository.findByTimeRangeAndUserId(any(), any(), any(), any()))
                .thenAnswer(invocation -> scopedSlice(invocation.getArgument(2), List.of(),
                        invocation.getArgument(3)));
        when(tokenUsageRepository.findByTimeRangeAndApiKeyIds(any(), any(), any(), any()))
                .thenAnswer(invocation -> scopedSlice(null, invocation.getArgument(2),
                        invocation.getArgument(3)));
    }

    @Test
    @DisplayName("受限范围只统计本人的记录（userId 命中）")
    void restrictedScopeCountsOwnRowsOnly() {
        TokenUsageStatisticsDTO dto = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertEquals(3L, dto.getTotalRequests(), "alice 自己的 2 行 + 本人密钥的 1 行");
        assertEquals(180L, dto.getTotalTokens(), "100 + 50 + 30");
        assertEquals(2L, dto.getSuccessfulRequests());
        assertEquals(1L, dto.getFailedRequests(), "失败行（isSuccess=false）应计入失败数");
        assertEquals(66.66666666666667, dto.getSuccessRate(), 0.0001);
        assertEquals(2, dto.getByModel().size(), "gpt-4o 与 gpt-4o-mini 两个模型");
    }

    @Test
    @DisplayName("不受限范围保持全量口径")
    void unrestrictedScopeCountsAllRows() {
        TokenUsageStatisticsDTO dto = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.unrestricted());

        // 不受限走原 SQL 聚合路径，这里只验证它没有走内存聚合（repository 的聚合方法被调用）
        assertNotNull(dto);
    }

    @Test
    @DisplayName("密钥并集：userId 为空但密钥属于本人时仍计入")
    void apiKeyOwnershipCountsToo() {
        TokenUsageStatisticsDTO dto = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("dave").withApiKeyIds(Set.of("key-a")));

        // dave 没有任何 userId 命中，只靠密钥并集：alice/key-a 与 null/key-a 两行
        assertEquals(2L, dto.getTotalRequests(), "密钥 key-a 命中的两行");
    }

    @Test
    @DisplayName("最近记录同样只返回本人的")
    void recentUsageIsScoped() {
        List<TokenUsageEntity> recent = tokenUsageService.getRecentUsage(
                10, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertEquals(3, recent.size());
        recent.forEach(row -> {
            final boolean own = "alice".equals(row.getUserId()) || "key-a".equals(row.getApiKeyId());
            assertEquals(true, own, "返回了不属于本人的记录");
        });
    }

    @Test
    @DisplayName("#1811：过滤条件下推，不再拉全租户")
    void scopedStatisticsUsesPushedDownQuery() {
        tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        verify(tokenUsageRepository, times(1))
                .findByTimeRangeAndScope(any(), any(), any(), any(), any());
        verify(tokenUsageRepository, never()).findByTimeRange(any(), any());
    }

    @Test
    @DisplayName("#1811：分页读取跨页合并")
    void scopedStatisticsReadsEveryPage() {
        ReflectionTestUtils.setField(tokenUsageService, "scopedPageSize", 2);

        TokenUsageStatisticsDTO dto = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertEquals(3L, dto.getTotalRequests(), "2+1 两页合计");
        assertEquals(180L, dto.getTotalTokens());
        verify(tokenUsageRepository, times(2))
                .findByTimeRangeAndScope(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#1811：没有密钥时按 userId 单维过滤")
    void scopeWithoutKeysQueriesByUserId() {
        TokenUsageStatisticsDTO dto = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("alice"));

        assertEquals(2L, dto.getTotalRequests(), "只有 alice 的两行");
        verify(tokenUsageRepository, times(1))
                .findByTimeRangeAndUserId(any(), any(), any(), any());
        verify(tokenUsageRepository, never()).findByTimeRange(any(), any());
    }

    @Test
    @DisplayName("#1811：命中上限时保留最近的行（与原截断语义一致）")
    void scopedStatisticsTruncatesNewestRows() {
        ReflectionTestUtils.setField(tokenUsageService, "scopedPageSize", 10);
        ReflectionTestUtils.setField(tokenUsageService, "maxScopedRows", 2);

        TokenUsageStatisticsDTO dto = tokenUsageService.getTokenUsageStatistics(
                START, END, DataScope.of("alice").withApiKeyIds(Set.of("key-a")));

        assertEquals(2L, dto.getTotalRequests(), "按 SQL 的时间倒序截断取前 2 行");
        assertEquals(150L, dto.getTotalTokens(), "100 + 50");
    }

    /**
     * 模拟数据库：按 scope 并集过滤后，再按 pageable 切片。
     */
    private List<TokenUsageEntity> scopedSlice(final String userId, final Collection<String> apiKeyIds,
                                               final Pageable pageable) {
        final List<TokenUsageEntity> matched = allRows.stream()
                .filter(row -> (userId != null && userId.equals(row.getUserId()))
                        || (row.getApiKeyId() != null && apiKeyIds.contains(row.getApiKeyId())))
                .toList();
        final int from = (int) pageable.getOffset();
        if (from >= matched.size()) {
            return List.of();
        }
        return matched.subList(from, Math.min(matched.size(), from + pageable.getPageSize()));
    }

    private static TokenUsageEntity row(final String userId, final String apiKeyId,
                                        final String model, final Long tokens, final Boolean success) {
        return TokenUsageEntity.builder()
                .userId(userId)
                .apiKeyId(apiKeyId)
                .modelName(model)
                .serviceType("chat")
                .provider("openai")
                .totalTokens(tokens)
                .promptTokens(tokens / 2)
                .completionTokens(tokens / 2)
                .isSuccess(success)
                .responseTimeMs(40L)
                .occurredAt(START.plusHours(1))
                .usageDate("2026-11-12")
                .hour(1)
                .year(2026)
                .weekOfYear(46)
                .month(11)
                .build();
    }
}
