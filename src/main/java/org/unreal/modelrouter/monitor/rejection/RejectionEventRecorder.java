package org.unreal.modelrouter.monitor.rejection;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 限流/配额拒绝事件的异步批量记录器（v3.13.1 R，issue #2180）。
 *
 * <p>写入路径只做有界队列入队（O(1)、非阻塞、永不抛出），由后台守护线程按批落库；
 * 队列满或批量写入失败时丢弃并累计 {@code droppedRecords}，不影响请求本身的 429 响应。
 * 多副本各自写本库，不做去重（事件表是「每次拒绝一行」的审计式明细）。</p>
 */
@Slf4j
@Component
public class RejectionEventRecorder {

    static final String INSERT_SQL = "INSERT INTO rate_limit_rejection "
            + "(occurred_at, event_date, event_hour, reason, service_type, model_name, api_key_id, user_id, quota_metric, quota_window) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final long POLL_TIMEOUT_MS = 1000L;

    private final JdbcTemplate jdbc;
    private final RejectionStatsProperties properties;
    private final Clock clock;
    private final BlockingQueue<RejectionEvent> buffer;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong droppedRecords = new AtomicLong(0);
    private final AtomicLong totalRecords = new AtomicLong(0);
    private Thread consumerThread;

    @Autowired
    public RejectionEventRecorder(final JdbcTemplate jdbc, final RejectionStatsProperties properties) {
        this(jdbc, properties, Clock.systemDefaultZone());
    }

    /**
     * 测试用构造：可注入固定时钟，且不启动后台线程（需自行调用 {@link #init()} 或 {@link #drainNow()}）。
     */
    public RejectionEventRecorder(final JdbcTemplate jdbc,
                                  final RejectionStatsProperties properties,
                                  final Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
        this.buffer = new ArrayBlockingQueue<>(Math.max(1, properties.getBufferSize()));
    }

    @PostConstruct
    public void init() {
        if (!properties.isEnabled()) {
            log.info("限流拒绝事件写入已关闭（rejection-stats.enabled=false）");
            return;
        }
        running.set(true);
        consumerThread = new Thread(this::consumeEvents, "rejection-stats-writer");
        consumerThread.setDaemon(true);
        consumerThread.start();
        log.info("限流拒绝事件写入已启动: bufferSize={}, batchSize={}, retentionDays={}",
                properties.getBufferSize(), properties.getBatchSize(), properties.getRetentionDays());
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        if (consumerThread != null) {
            consumerThread.interrupt();
            try {
                consumerThread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        drainNow();
        log.info("限流拒绝事件写入已停止: totalRecords={}, droppedRecords={}",
                totalRecords.get(), droppedRecords.get());
    }

    /**
     * 记录一条拒绝事件（非阻塞、尽力而为）。关闭或原因为空时忽略；队列满则丢弃并累计 dropped。
     */
    public void record(final RejectionReason reason, final String serviceType, final String modelName,
                       final String apiKeyId, final String userId, final String quotaMetric, final String quotaWindow) {
        if (!properties.isEnabled() || reason == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        totalRecords.incrementAndGet();
        RejectionEvent event = new RejectionEvent(
                now, reason, serviceType, modelName, apiKeyId, userId, quotaMetric, quotaWindow);
        if (!buffer.offer(event)) {
            droppedRecords.incrementAndGet();
            if (log.isDebugEnabled()) {
                log.debug("限流拒绝事件队列已满，丢弃事件: reason={}, totalDropped={}",
                        reason, droppedRecords.get());
            }
        }
    }

    /** 当前缓冲区积压数。 */
    public int getBufferSize() {
        return buffer.size();
    }

    /** 已丢弃（队列满或批量写入失败）的事件数。 */
    public long getDroppedRecords() {
        return droppedRecords.get();
    }

    /** 已接收的事件总数。 */
    public long getTotalRecords() {
        return totalRecords.get();
    }

    private void consumeEvents() {
        List<RejectionEvent> batch = new ArrayList<>(Math.max(1, properties.getBatchSize()));
        while (running.get()) {
            try {
                RejectionEvent event = buffer.poll(POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (event != null) {
                    batch.add(event);
                }
                if (batch.size() >= Math.max(1, properties.getBatchSize())) {
                    flushBatch(batch);
                    batch.clear();
                } else if (event == null && !batch.isEmpty()) {
                    flushBatch(batch);
                    batch.clear();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                log.warn("限流拒绝事件写入线程异常: {}", e.getMessage());
            }
        }
        if (!batch.isEmpty()) {
            flushBatch(batch);
            batch.clear();
        }
    }

    /**
     * 把队列里现有事件立即批量落库（关闭时与单测用；不启动线程也能工作）。
     */
    void drainNow() {
        List<RejectionEvent> remaining = new ArrayList<>();
        buffer.drainTo(remaining);
        if (!remaining.isEmpty()) {
            flushBatch(remaining);
        }
    }

    private void flushBatch(final List<RejectionEvent> batch) {
        if (batch.isEmpty()) {
            return;
        }
        try {
            ParameterizedPreparedStatementSetter<RejectionEvent> setter = (ps, event) -> {
                ps.setTimestamp(1, Timestamp.valueOf(event.occurredAt()));
                ps.setString(2, event.occurredAt().toLocalDate().toString());
                ps.setInt(3, event.occurredAt().getHour());
                ps.setString(4, event.reason().name());
                ps.setString(5, event.serviceType());
                ps.setString(6, event.modelName());
                ps.setString(7, event.apiKeyId());
                ps.setString(8, event.userId());
                ps.setString(9, event.quotaMetric());
                ps.setString(10, event.quotaWindow());
            };
            jdbc.batchUpdate(INSERT_SQL, batch, batch.size(), setter);
        } catch (RuntimeException e) {
            log.warn("限流拒绝事件批量写入失败: count={}, error={}", batch.size(), e.getMessage());
            droppedRecords.addAndGet(batch.size());
        }
    }
}
