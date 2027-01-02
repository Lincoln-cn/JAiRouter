package org.unreal.modelrouter.monitor.rejection;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 限流拒绝事件异步写入器测试（v3.13.1 R，issue #2180）。
 *
 * <p>真实 H2 + Flyway 验证入队/批量落库/队列满丢弃/关闭与写入失败计数；
 * Mockito 验证批量写入异常不抛出且计入 dropped。</p>
 */
class RejectionEventRecorderTest {

    private static final String H2_URL =
            "jdbc:h2:mem:rejection_event_recorder;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE";
    private static final String H2_USER = "sa";
    private static final String H2_PASS = "";

    private static JdbcTemplate jdbc;
    private RejectionStatsProperties properties;
    private LocalDateTime now;
    private Clock clock;

    @BeforeAll
    static void initDatabase() {
        Flyway.configure()
                .dataSource(H2_URL, H2_USER, H2_PASS)
                .locations("classpath:db/migration/h2")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(H2_URL, H2_USER, H2_PASS));
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM rate_limit_rejection");
        properties = new RejectionStatsProperties();
        properties.setBufferSize(4);
        properties.setBatchSize(2);
        now = LocalDateTime.of(2027, 1, 2, 10, 30, 15);
        clock = Clock.fixed(now.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());
    }

    private RejectionEventRecorder recorder() {
        return new RejectionEventRecorder(jdbc, properties, clock);
    }

    @Test
    @DisplayName("入队后 drainNow 批量落库，occurred_at/event_date/event_hour 与配额字段齐全")
    void drainNowPersistsEvents() {
        RejectionEventRecorder recorder = recorder();
        recorder.record(RejectionReason.QUOTA_LIMIT, "CHAT", "gpt-4o", null, "alice",
                "dailyTokenLimit", "day");
        recorder.record(RejectionReason.API_KEY_MINUTE_LIMIT, "CHAT", "gpt-4o", "key-1", null, null, null);

        assertEquals(2, recorder.getBufferSize());
        assertEquals(2, recorder.getTotalRecords());
        assertEquals(0, recorder.getDroppedRecords());

        recorder.drainNow();

        assertEquals(0, recorder.getBufferSize());
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT occurred_at, event_date, event_hour, reason, service_type, model_name, "
                        + "api_key_id, user_id, quota_metric, quota_window FROM rate_limit_rejection ORDER BY id");
        assertEquals(2, rows.size());
        Map<String, Object> first = rows.get(0);
        assertEquals(now, ((java.sql.Timestamp) first.get("occurred_at")).toLocalDateTime());
        assertEquals("2027-01-02", first.get("event_date"));
        assertEquals(10, ((Number) first.get("event_hour")).intValue());
        assertEquals("QUOTA_LIMIT", first.get("reason"));
        assertEquals("CHAT", first.get("service_type"));
        assertEquals("gpt-4o", first.get("model_name"));
        assertNull(first.get("api_key_id"));
        assertEquals("alice", first.get("user_id"));
        assertEquals("dailyTokenLimit", first.get("quota_metric"));
        assertEquals("day", first.get("quota_window"));
        assertEquals("API_KEY_MINUTE_LIMIT", rows.get(1).get("reason"));
    }

    @Test
    @DisplayName("队列满：后续事件被丢弃并累计 droppedRecords")
    void fullQueueDropsEvents() {
        properties.setBufferSize(1);
        RejectionEventRecorder recorder = recorder();
        recorder.record(RejectionReason.GLOBAL_LIMIT, "CHAT", null, "key-1", null, null, null);
        recorder.record(RejectionReason.SERVICE_LIMIT, "CHAT", null, "key-1", null, null, null);

        assertEquals(1, recorder.getBufferSize());
        assertEquals(2, recorder.getTotalRecords());
        assertEquals(1, recorder.getDroppedRecords());

        recorder.drainNow();

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_rejection", Integer.class));
    }

    @Test
    @DisplayName("enabled=false：record 直接忽略")
    void disabledRecorderIgnoresEvents() {
        properties.setEnabled(false);
        RejectionEventRecorder recorder = recorder();
        recorder.record(RejectionReason.GLOBAL_LIMIT, "CHAT", null, "key-1", null, null, null);

        assertEquals(0, recorder.getBufferSize());
        assertEquals(0, recorder.getTotalRecords());
        recorder.drainNow();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_rejection", Integer.class));
    }

    @Test
    @DisplayName("reason 为 null：忽略")
    void nullReasonIgnored() {
        RejectionEventRecorder recorder = recorder();
        recorder.record(null, "CHAT", null, "key-1", null, null, null);

        assertEquals(0, recorder.getBufferSize());
        assertEquals(0, recorder.getTotalRecords());
    }

    @Test
    @DisplayName("批量写入抛异常：不向外抛出，计入 droppedRecords")
    void batchFailureCountsDropped() {
        JdbcTemplate failingJdbc = mock(JdbcTemplate.class);
        when(failingJdbc.batchUpdate(anyString(), any(List.class), anyInt(), any())).thenThrow(new RuntimeException("db down"));
        RejectionEventRecorder recorder = new RejectionEventRecorder(failingJdbc, properties, clock);
        recorder.record(RejectionReason.GLOBAL_LIMIT, "CHAT", null, "key-1", null, null, null);

        assertDoesNotThrow(recorder::drainNow);

        assertEquals(1, recorder.getDroppedRecords());
        assertEquals(1, recorder.getTotalRecords());
    }

    @Test
    @DisplayName("后台线程按批自动落库；shutdown 停止并 drain")
    void backgroundThreadFlushesAndShutdownStops() throws Exception {
        RejectionEventRecorder recorder = recorder();
        recorder.init();
        try {
            recorder.record(RejectionReason.GLOBAL_LIMIT, "CHAT", null, "key-1", null, null, null);
            recorder.record(RejectionReason.SERVICE_LIMIT, "CHAT", null, "key-1", null, null, null);
            long deadline = System.currentTimeMillis() + 4000;
            int count = 0;
            while (System.currentTimeMillis() < deadline) {
                count = jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_rejection", Integer.class);
                if (count == 2) {
                    break;
                }
                Thread.sleep(50);
            }
            assertEquals(2, count, "后台线程应在超时前把两条事件批量写入");
        } finally {
            recorder.shutdown();
        }
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_rejection", Integer.class));
    }

    @Test
    @DisplayName("shutdown 会把队列中剩余事件落库")
    void shutdownDrainsRemaining() {
        RejectionEventRecorder recorder = recorder();
        recorder.record(RejectionReason.CONCURRENCY_LIMIT, "CHAT", null, null, "bob", null, null);

        recorder.shutdown();

        assertEquals(0, recorder.getBufferSize());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_rejection", Integer.class));
    }
}
