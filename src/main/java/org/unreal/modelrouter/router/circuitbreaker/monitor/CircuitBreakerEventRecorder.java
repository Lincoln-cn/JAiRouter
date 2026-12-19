package org.unreal.modelrouter.router.circuitbreaker.monitor;

import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.util.CsvEscaper;

import java.io.StringWriter;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 熔断器事件记录器
 * 使用环形缓冲区存储最近的采样记录
 * 支持暂停/恢复监控和历史记录导出
 *
 * @author JAiRouter Team
 * @since 2.7.0
 */
@Slf4j
@Component
public final class CircuitBreakerEventRecorder {

    private final CircuitBreakerMonitorConfig config;

    /**
     * 按实例ID分组的事件缓冲区
     */
    private final Map<String, RingBuffer<CircuitBreakerEvent>> eventBuffers = new ConcurrentHashMap<>();

    /**
     * 采样计数器
     */
    private final AtomicLong samplingCounter = new AtomicLong(0);

    /**
     * WebSocket 推送回调列表（issue #1382: 单槽改为多订阅，多个订阅者都能收到事件）
     */
    private final CopyOnWriteArrayList<Consumer<CircuitBreakerEvent>> eventCallbacks = new CopyOnWriteArrayList<>();

    /**
     * 监控暂停状态
     */
    private final AtomicBoolean paused = new AtomicBoolean(false);

    /**
     * JSON 序列化器
     */
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CircuitBreakerEventRecorder(CircuitBreakerMonitorConfig config) {
        this.config = config;
        log.info("CircuitBreakerEventRecorder initialized: enabled={}, sampleRate={}, historySize={}",
            config.isEnabled(), config.getSampleRate(), config.getHistorySize());
    }

    /**
     * 记录熔断器事件（带采样判断）
     *
     * @param event 熔断器事件
     * @return 是否被采样记录
     */
    public boolean record(CircuitBreakerEvent event) {
        if (!config.isEnabled()) {
            return false;
        }

        if (paused.get()) {
            return false;
        }

        // 状态变化事件必须记录，不做采样
        boolean shouldSample = event.eventType() == CircuitBreakerEvent.EventType.STATE_CHANGE
                || shouldSample();

        if (!shouldSample) {
            return false;
        }

        String instanceId = event.instanceId();

        // 获取或创建该实例的环形缓冲区
        RingBuffer<CircuitBreakerEvent> buffer = eventBuffers.computeIfAbsent(
            instanceId,
            k -> new RingBuffer<>(config.getHistorySize())
        );

        // 添加到缓冲区
        buffer.add(event);

        // 触发 WebSocket 推送（issue #1382: 遍历所有订阅者，单个回调抛异常不影响其它订阅者）
        if (config.isWebsocketEnabled()) {
            for (Consumer<CircuitBreakerEvent> callback : eventCallbacks) {
                try {
                    callback.accept(event);
                } catch (Exception e) {
                    log.debug("Failed to push event via WebSocket: {}", e.getMessage());
                }
            }
        }

        log.debug("Recorded circuit breaker event: {}", event.toCompactString());
        return true;
    }

    /**
     * 判断是否应该采样
     */
    private boolean shouldSample() {
        double sampleRate = config.getSampleRate();

        // #1995：防御性兜底——非有限值一律不记录，避免落入“全部记录”分支
        if (!Double.isFinite(sampleRate)) {
            return false;
        }

        if (sampleRate >= 1.0) {
            return true;
        }

        if (sampleRate <= 0.0) {
            return false;
        }

        long count = samplingCounter.incrementAndGet();
        long interval = Math.max(1, Math.round(1.0 / sampleRate));

        return count % interval == 0;
    }

    /**
     * 获取指定实例的历史记录
     */
    public List<CircuitBreakerEvent> getHistory(String instanceId, int limit) {
        RingBuffer<CircuitBreakerEvent> buffer = eventBuffers.get(instanceId);
        if (buffer == null) {
            return Collections.emptyList();
        }

        List<CircuitBreakerEvent> all = buffer.getAll();
        // #1926：负 limit 会让 subList 抛 IndexOutOfBoundsException；下限夹取到 0。
        int size = Math.min(Math.max(0, limit), all.size());
        // issue #1958：all 是“最旧→最新”，limit 小于存量时应取最新的尾部，而不是最早的头部。
        List<CircuitBreakerEvent> result = new ArrayList<>(all.subList(all.size() - size, all.size()));
        Collections.reverse(result);
        return result;
    }

    /**
     * 获取所有实例的历史记录
     */
    public Map<String, List<CircuitBreakerEvent>> getAllHistory(int limit) {
        Map<String, List<CircuitBreakerEvent>> result = new ConcurrentHashMap<>();
        eventBuffers.forEach((instanceId, buffer) -> {
            result.put(instanceId, getHistory(instanceId, limit));
        });
        return result;
    }

    /**
     * 获取总采样数量
     */
    public long getTotalSampledCount() {
        return eventBuffers.values().stream()
            .mapToLong(RingBuffer::size)
            .sum();
    }

    /**
     * 清空所有历史记录
     */
    public void clearAllHistory() {
        eventBuffers.clear();
        samplingCounter.set(0);
        log.info("Cleared all circuit breaker history");
    }

    /**
     * 设置 WebSocket 事件回调（兼容入口，内部等价于 {@link #addCallback}，issue #1382）
     */
    public void setEventCallback(Consumer<CircuitBreakerEvent> callback) {
        addCallback(callback);
    }

    /**
     * 注册事件回调（issue #1382: 支持多个订阅者并存）
     */
    public void addCallback(Consumer<CircuitBreakerEvent> callback) {
        if (callback != null) {
            eventCallbacks.add(callback);
        }
    }

    /**
     * 移除事件回调（issue #1382: 订阅方断开时调用，避免回调泄漏）
     */
    public void removeCallback(Consumer<CircuitBreakerEvent> callback) {
        eventCallbacks.remove(callback);
    }

    /**
     * 更新缓冲区大小
     */
    public void updateHistorySize(int newSize) {
        eventBuffers.forEach((instanceId, oldBuffer) -> {
            RingBuffer<CircuitBreakerEvent> newBuffer = new RingBuffer<>(newSize);
            for (CircuitBreakerEvent event : oldBuffer.getAll()) {
                newBuffer.add(event);
            }
            eventBuffers.put(instanceId, newBuffer);
        });
        log.info("Updated history buffer size to: {}", newSize);
    }

    public void pause() {
        paused.set(true);
        log.info("Circuit breaker monitor paused");
    }

    public void resume() {
        paused.set(false);
        log.info("Circuit breaker monitor resumed");
    }

    public boolean isPaused() {
        return paused.get();
    }

    /**
     * 导出历史记录为 JSON 格式
     */
    public String exportAsJson(int limit) {
        try {
            Map<String, List<CircuitBreakerEvent>> history = getAllHistory(limit);

            ExportData exportData = new ExportData(
                Instant.now().toString(),
                config.getSampleRate(),
                history
            );

            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(exportData);
        } catch (RuntimeException e) {
            // #1263：导出失败时返回固定的合法 JSON。原先手工拼接 e.getMessage()，
            // 消息里含引号/换行就会产出非法 JSON，同时把内部异常细节回给了调用方。
            log.error("Failed to export history as JSON", e);
            return "{\"error\":\"export-failed\",\"message\":\"导出失败，请稍后重试\"}";
        }
    }

    /**
     * 导出历史记录为 CSV 格式
     */
    public String exportAsCsv(int limit) {
        StringWriter writer = new StringWriter();

        writer.write("timestamp,instance_id,instance_name,service_type,"
                + "event_type,previous_state,current_state,"
                + "failure_count,success_count,trigger_reason\n");

        DateTimeFormatter formatter = DateTimeFormatter.ISO_INSTANT;

        getAllHistory(limit).forEach((instanceId, events) -> {
            for (CircuitBreakerEvent event : events) {
                writer.write(String.format("%s,%s,%s,%s,%s,%s,%s,%d,%d,%s\n",
                    CsvEscaper.escape(formatter.format(event.timestamp())),
                    CsvEscaper.escape(event.instanceId()),
                    CsvEscaper.escape(event.instanceName() != null ? event.instanceName() : ""),
                    CsvEscaper.escape(event.serviceType() != null ? event.serviceType() : ""),
                    CsvEscaper.escape(event.eventType().name()),
                    CsvEscaper.escape(event.previousState() != null ? event.previousState() : ""),
                    CsvEscaper.escape(event.currentState() != null ? event.currentState() : ""),
                    event.failureCount(),
                    event.successCount(),
                    CsvEscaper.escape(event.triggerReason() != null ? event.triggerReason() : "")
                ));
            }
        });

        return writer.toString();
    }

    public record ExportData(
        String exportTime,
        double sampleRate,
        Map<String, List<CircuitBreakerEvent>> history
    ) {}

    private static class RingBuffer<T> {
        private final CopyOnWriteArrayList<T> buffer;
        private final int maxSize;
        private volatile int head = 0;

        RingBuffer(int maxSize) {
            this.maxSize = maxSize;
            this.buffer = new CopyOnWriteArrayList<>();
        }

        synchronized void add(T item) {
            if (buffer.size() < maxSize) {
                buffer.add(item);
            } else {
                buffer.set(head, item);
                head = (head + 1) % maxSize;
            }
        }

        synchronized List<T> getAll() {
            // issue #1958：写满覆盖后 buffer 是环状物理顺序，按 head 回正为“最旧→最新”；
            // getHistory 依赖该顺序取前缀再反转。同步读取保证拷贝的槽位与 head 属于同一快照。
            List<T> snapshot = new ArrayList<>(buffer);
            if (snapshot.size() == maxSize && head != 0) {
                Collections.rotate(snapshot, -head);
            }
            return snapshot;
        }

        public int size() {
            return buffer.size();
        }

        public void clear() {
            buffer.clear();
            head = 0;
        }
    }
}
