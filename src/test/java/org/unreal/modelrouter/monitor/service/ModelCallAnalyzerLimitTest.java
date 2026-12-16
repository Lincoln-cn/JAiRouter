package org.unreal.modelrouter.monitor.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.monitor.dto.ModelCallStats;
import org.unreal.modelrouter.persistence.repository.ModelCallStatsRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * issue #1926：模型统计分页的 page/size 下限夹取与大页码溢出防护。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ModelCallAnalyzerLimitTest {

    @Mock
    private ModelCallStatsRepository statsRepository;

    @InjectMocks
    private ModelCallAnalyzer analyzer;

    @BeforeEach
    void setUp() {
        List<ModelCallStats> stats = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            stats.add(ModelCallStats.builder()
                    .serviceType("CHAT")
                    .modelName("m-" + i)
                    .totalCalls(i)
                    .build());
        }
        when(statsRepository.getAllStats()).thenReturn(stats);
        when(statsRepository.getCurrentQps(anyString(), anyString())).thenReturn(1.0);
    }

    @Test
    void negativePageAndZeroSizeAreClamped() {
        Map<String, Object> result = analyzer.getAllModelStats(null, -1, 0, "totalCalls", false);

        assertEquals(1, result.get("page"));
        assertEquals(1, result.get("size"));
        assertEquals(5, result.get("total"));
        assertEquals(1, ((List<?>) result.get("content")).size());
    }

    @Test
    void sizeAboveMaximumIsClampedTo100() {
        Map<String, Object> result = analyzer.getAllModelStats(null, 1, 1000, "totalCalls", false);

        assertEquals(1, result.get("page"));
        assertEquals(100, result.get("size"));
        assertEquals(5, ((List<?>) result.get("content")).size());
    }

    @Test
    void hugePageDoesNotOverflowAndReturnsEmptyContent() {
        Map<String, Object> result = analyzer.getAllModelStats(
                null, Integer.MAX_VALUE, 100, "totalCalls", true);

        assertEquals(5, result.get("total"));
        assertTrue(((List<?>) result.get("content")).isEmpty());
    }
}
