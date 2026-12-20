package org.unreal.modelrouter.persistence.jpa.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.persistence.jpa.entity.ApiCallHistoryEntity;

import jakarta.persistence.EntityManager;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #2013：{@link ApiCallHistoryRepository#countByMinute(LocalDateTime, LocalDateTime)} 在真实 H2 上的分组语义。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@DisplayName("调用历史按分钟聚合查询（#2013）")
class ApiCallHistoryMinuteTrendQueryIntegrationTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 20, 10, 58, 0);

    @Autowired
    private ApiCallHistoryRepository repository;

    @Autowired
    private EntityManager entityManager;

    private static ApiCallHistoryEntity row(final String id, final LocalDateTime createdAt, final boolean success) {
        return ApiCallHistoryEntity.builder()
                .traceId("t-" + id)
                .requestId(id)
                .requestMethod("POST")
                .requestPath("/v1/chat/completions")
                .serviceType("OPENAI")
                .modelName("m")
                .httpStatusCode(success ? 200 : 502)
                .isSuccess(success)
                .responseTimeMs(12L)
                .createdAt(createdAt)
                .requestDate(createdAt.toLocalDate().toString())
                .requestHour(createdAt.getHour())
                .build();
    }

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        // @CreationTimestamp 会在 persist 时把 createdAt 改为当前时间；插入后用原生 UPDATE 固定测试时刻。
        final Map<String, LocalDateTime> times = new LinkedHashMap<>();
        final List<ApiCallHistoryEntity> rows = List.of(
                // 窗口起点之前 1 毫秒，不应计入
                row("before", BASE.minusNanos(1_000_000L), true),
                // 起始边界（含）
                row("b1", BASE, true),
                row("b2", BASE.plusSeconds(10), true),
                row("b3", BASE.plusSeconds(59), false),
                row("b4", BASE.plusMinutes(1).plusSeconds(30), false),
                // 结束边界（含）
                row("b6", BASE.plusMinutes(2).plusSeconds(5), true),
                row("b5", BASE.plusMinutes(2), true),
                // 结束边界之后，不应计入
                row("after", BASE.plusMinutes(2).plusSeconds(6), true));
        for (final ApiCallHistoryEntity entity : rows) {
            times.put(entity.getRequestId(), entity.getCreatedAt());
        }
        repository.saveAll(rows);
        repository.flush();
        for (final Map.Entry<String, LocalDateTime> entry : times.entrySet()) {
            entityManager.createNativeQuery("UPDATE api_call_history SET created_at = ?1 WHERE request_id = ?2")
                    .setParameter(1, Timestamp.valueOf(entry.getValue()))
                    .setParameter(2, entry.getKey())
                    .executeUpdate();
        }
        entityManager.clear();
    }

    @Test
    @DisplayName("按年/月/日/时/分分组，边界两端包含、范围外排除，按时间升序返回")
    void groupsByMinuteWithinInclusiveWindow() {
        final LocalDateTime end = BASE.plusMinutes(2).plusSeconds(5);

        final List<Object[]> rows = repository.countByMinute(BASE, end);

        assertEquals(3, rows.size());
        assertRow(rows.get(0), 2026, 12, 20, 10, 58, 3L, 2L);
        assertRow(rows.get(1), 2026, 12, 20, 10, 59, 1L, 0L);
        assertRow(rows.get(2), 2026, 12, 20, 11, 0, 2L, 2L);
        long total = 0;
        for (final Object[] row : rows) {
            total += ((Number) row[5]).longValue();
        }
        assertEquals(6L, total);
    }

    @Test
    @DisplayName("单分钟窗口只返回该分钟内、边界内的记录")
    void singleMinuteWindow() {
        final List<Object[]> rows = repository.countByMinute(BASE, BASE.plusSeconds(30));

        assertEquals(1, rows.size());
        assertRow(rows.get(0), 2026, 12, 20, 10, 58, 2L, 2L);
    }

    private static void assertRow(final Object[] row, final int year, final int month, final int day,
            final int hour, final int minute, final long total, final long success) {
        assertEquals(7, row.length);
        assertEquals(year, ((Number) row[0]).intValue());
        assertEquals(month, ((Number) row[1]).intValue());
        assertEquals(day, ((Number) row[2]).intValue());
        assertEquals(hour, ((Number) row[3]).intValue());
        assertEquals(minute, ((Number) row[4]).intValue());
        assertEquals(total, ((Number) row[5]).longValue());
        assertEquals(success, ((Number) row[6]).longValue());
    }
}
