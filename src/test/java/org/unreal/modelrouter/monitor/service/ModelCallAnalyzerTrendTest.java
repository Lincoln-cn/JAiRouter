package org.unreal.modelrouter.monitor.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.persistence.jpa.repository.ApiCallHistoryRepository;
import org.unreal.modelrouter.persistence.repository.ModelCallStatsRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * #2013：GET /api/model-stats/trend 真实分钟桶行为测试（不依赖控制器 mock）。
 */
@ExtendWith(MockitoExtension.class)
class ModelCallAnalyzerTrendTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Mock
    private ModelCallStatsRepository statsRepository;

    @Mock
    private ApiCallHistoryRepository historyRepository;

    private static Clock fixedClockAt(final LocalDateTime localDateTime) {
        return Clock.fixed(localDateTime.atZone(ZONE).toInstant(), ZONE);
    }

    private ModelCallAnalyzer analyzerAt(final LocalDateTime localDateTime) {
        return new ModelCallAnalyzer(statsRepository, historyRepository, fixedClockAt(localDateTime));
    }

    @Test
    @DisplayName("按分钟窗口查询历史表并返回升序桶、空桶补零，各桶之和等于窗口内总数")
    void returnsAscendingMinuteBucketsMappedFromHistoryRows() {
        final LocalDateTime now = LocalDateTime.of(2026, 12, 20, 10, 30, 45);
        when(historyRepository.countByMinute(LocalDateTime.of(2026, 12, 20, 10, 28, 0), now)).thenReturn(List.of(
                new Object[] {2026, 12, 20, 10, 28, 2L, 1L},
                new Object[] {2026, 12, 20, 10, 29, 1L, 1L},
                new Object[] {2026, 12, 20, 10, 30, 3L, 2L}));

        final List<Map<String, Object>> trend = analyzerAt(now).getCallTrend(3);

        verify(historyRepository).countByMinute(LocalDateTime.of(2026, 12, 20, 10, 28, 0), now);
        verifyNoInteractions(statsRepository);
        assertEquals(3, trend.size());
        assertEquals(LocalDateTime.of(2026, 12, 20, 10, 28, 0).atZone(ZONE).toInstant().toEpochMilli(),
                trend.get(0).get("timestamp"));
        assertEquals(LocalDateTime.of(2026, 12, 20, 10, 29, 0).atZone(ZONE).toInstant().toEpochMilli(),
                trend.get(1).get("timestamp"));
        assertEquals(LocalDateTime.of(2026, 12, 20, 10, 30, 0).atZone(ZONE).toInstant().toEpochMilli(),
                trend.get(2).get("timestamp"));

        assertEquals(2L, trend.get(0).get("totalCalls"));
        assertEquals(1L, trend.get(0).get("totalSuccess"));
        assertEquals(1L, trend.get(0).get("totalFailure"));
        assertEquals(1L, trend.get(1).get("totalCalls"));
        assertEquals(0L, trend.get(1).get("totalFailure"));
        assertEquals(3L, trend.get(2).get("totalCalls"));
        assertEquals(2L, trend.get(2).get("totalSuccess"));
        assertEquals(1L, trend.get(2).get("totalFailure"));

        long sumCalls = 0;
        long sumSuccess = 0;
        long sumFailure = 0;
        for (final Map<String, Object> point : trend) {
            sumCalls += (Long) point.get("totalCalls");
            sumSuccess += (Long) point.get("totalSuccess");
            sumFailure += (Long) point.get("totalFailure");
        }
        assertEquals(6L, sumCalls);
        assertEquals(4L, sumSuccess);
        assertEquals(2L, sumFailure);
    }

    @Test
    @DisplayName("无调用分钟返回 0 桶；不同窗口（1 分钟 vs 60 分钟）返回不同数量的桶")
    void emptyMinutesAreZeroFilledAndWindowSizeChangesBucketCount() {
        final LocalDateTime now = LocalDateTime.of(2026, 12, 20, 10, 30, 45);
        when(historyRepository.countByMinute(any(), any())).thenReturn(List.of());

        final List<Map<String, Object>> one = analyzerAt(now).getCallTrend(1);
        assertEquals(1, one.size());
        assertEquals(0L, one.get(0).get("totalCalls"));
        assertEquals(LocalDateTime.of(2026, 12, 20, 10, 30, 0).atZone(ZONE).toInstant().toEpochMilli(),
                one.get(0).get("timestamp"));

        final List<Map<String, Object>> sixty = analyzerAt(now).getCallTrend(60);
        assertEquals(60, sixty.size());
        assertEquals(LocalDateTime.of(2026, 12, 20, 9, 31, 0).atZone(ZONE).toInstant().toEpochMilli(),
                sixty.get(0).get("timestamp"));
        assertEquals(LocalDateTime.of(2026, 12, 20, 10, 30, 0).atZone(ZONE).toInstant().toEpochMilli(),
                sixty.get(59).get("timestamp"));
        for (int i = 1; i < sixty.size(); i++) {
            assertTrue((Long) sixty.get(i).get("timestamp") > (Long) sixty.get(i - 1).get("timestamp"));
        }
    }

    @Test
    @DisplayName("minutes 小于 1 按 1 处理；超过上限按 7 天（10080 分钟）夹取")
    void minutesAreClampedToSupportedWindow() {
        final LocalDateTime now = LocalDateTime.of(2026, 12, 20, 10, 30, 45);
        when(historyRepository.countByMinute(any(), any())).thenReturn(List.of());

        assertEquals(1, analyzerAt(now).getCallTrend(0).size());
        assertEquals(1, analyzerAt(now).getCallTrend(-30).size());
        verify(historyRepository, times(2)).countByMinute(LocalDateTime.of(2026, 12, 20, 10, 30, 0), now);

        final List<Map<String, Object>> max = analyzerAt(now).getCallTrend(Integer.MAX_VALUE);
        assertEquals(ModelCallAnalyzer.MAX_TREND_MINUTES, max.size());
        final LocalDateTime expectedStart = LocalDateTime.of(2026, 12, 20, 10, 30, 0)
                .minusMinutes(ModelCallAnalyzer.MAX_TREND_MINUTES - 1L);
        assertEquals(expectedStart.atZone(ZONE).toInstant().toEpochMilli(), max.get(0).get("timestamp"));
        verify(historyRepository).countByMinute(expectedStart, now);
    }

    @Test
    @DisplayName("聚合结果按 Number 宽类型读取（兼容 H2 Integer 与 PostgreSQL BigDecimal），窗口外桶被忽略")
    void numericTypesAreConvertedAndOutOfWindowRowsIgnored() {
        final LocalDateTime now = LocalDateTime.of(2026, 12, 20, 10, 30, 45);
        when(historyRepository.countByMinute(LocalDateTime.of(2026, 12, 20, 10, 30, 0), now)).thenReturn(List.of(
                new Object[] {BigDecimal.valueOf(2026), BigDecimal.valueOf(12), BigDecimal.valueOf(20),
                        BigDecimal.valueOf(10), BigDecimal.valueOf(30), BigDecimal.valueOf(4), BigDecimal.valueOf(3)},
                new Object[] {2026, 12, 20, 10, 29, 5L, 5L}));

        final List<Map<String, Object>> trend = analyzerAt(now).getCallTrend(1);

        assertEquals(1, trend.size());
        assertEquals(4L, trend.get(0).get("totalCalls"));
        assertEquals(3L, trend.get(0).get("totalSuccess"));
        assertEquals(1L, trend.get(0).get("totalFailure"));
    }
}
