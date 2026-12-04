package org.unreal.modelrouter.monitor.tracing.logger;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.status.ErrorStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

/**
 * 追踪信息Logback Appender
 * 
 * 为日志添加追踪上下文信息，包括traceId和spanId，支持JSON格式输出
 * 
 * @author JAiRouter Team
 * @since 1.0.0
 */
@Slf4j
public final class TracingLogbackAppender extends AppenderBase<ILoggingEvent> {
    
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final DateTimeFormatter DATE_FORMATTER = 
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());
    
    private boolean jsonFormat = true;
    private boolean includeTraceContext = true;

    /**
     * 副本标识（容器里由 Downward API 注入 {@code INSTANCE_ID}，见 logback-spring.xml 的
     * {@code springProperty}）。为空时不写入 JSON —— 多副本下用它区分日志来自哪个 Pod（issue #211）。
     */
    private String instanceId;
    
    /**
     * 把格式化后的日志写到 {@code System.out}。
     *
     * <p><b>这是本 appender 的输出契约，不是遗留调试直写（issue #1432 刻意保留）：</b>
     * {@code json-logs} profile 下它是容器 stdout 结构化日志的唯一写出点（见
     * {@code logback-spring.xml} 与 {@code TracingLogbackAppenderTest}）；事件是否送到这里
     * 由 logback 配置的挂载决定（必须经 {@code ASYNC_TRACING} 异步挂载，见
     * {@code LogbackTracingAppenderWiringTest}）。把这两行改道到 Status 或 SLF4J 会让
     * stdout 结构化日志整体消失。</p>
     *
     * @param event 日志事件
     */
    @Override
    protected void append(final ILoggingEvent event) {
        try {
            if (jsonFormat) {
                String jsonLog = formatAsJson(event);
                System.out.println(jsonLog);
            } else {
                String textLog = formatAsText(event);
                System.out.println(textLog);
            }
        } catch (Exception e) {
            // 格式化失败的诊断进 Logback Status，而不是 stdout/stderr（issue #1432）：
            // ① 这里是 Logback Appender，走 SLF4J（log.error 等）会再次回到本 appender，造成无限递归；
            // ② stdout 是本 appender 的结构化日志出口（json-logs profile 下是容器 stdout 结构化日志的
            //    唯一写出点），诊断或原文混进去会破坏下游按 JSON 采集的形状。
            // 也不再兜底回显 event.getFormattedMessage()：事件以什么形状写出，由 logback 配置
            // （logback-spring.xml 的挂载）与本 appender 的格式化契约决定，格式化失败时不应降级成裸行。
            // 诊断可通过 StatusManager / StatusPrinter 查看。
            if (getContext() != null && getContext().getStatusManager() != null) {
                getContext().getStatusManager().add(new ErrorStatus(
                        "[TracingLogbackAppender] Formatting error: " + e.getMessage(), this, e));
            }
        }
    }
    
    /**
     * 将日志事件格式化为JSON格式
     * 
     * @param event 日志事件
     * @return JSON格式的日志字符串
     */
    private String formatAsJson(final ILoggingEvent event) throws JacksonException {
        Map<String, Object> logData = new HashMap<>();
        
        // 基本日志信息
        logData.put("timestamp", DATE_FORMATTER.format(Instant.ofEpochMilli(event.getTimeStamp())));
        logData.put("level", event.getLevel().toString());
        logData.put("logger", event.getLoggerName());
        logData.put("message", event.getFormattedMessage());
        logData.put("thread", event.getThreadName());

        // 多副本部署：带上副本标识，便于按副本检索（issue #211）
        if (instanceId != null && !instanceId.isEmpty()) {
            logData.put("instanceId", instanceId);
        }
        
        // 添加追踪上下文信息
        if (includeTraceContext) {
            addTraceContext(logData);
        }
        
        // 添加异常信息
        if (event.getThrowableProxy() != null) {
            Map<String, Object> throwableData = new HashMap<>();
            throwableData.put("class", event.getThrowableProxy().getClassName());
            throwableData.put("message", event.getThrowableProxy().getMessage());
            logData.put("throwable", throwableData);
        }
        
        return objectMapper.writeValueAsString(logData);
    }
    
    /**
     * 将日志事件格式化为文本格式
     * 
     * @param event 日志事件
     * @return 文本格式的日志字符串
     */
    private String formatAsText(final ILoggingEvent event) {
        StringBuilder sb = new StringBuilder();
        
        // 时间戳
        sb.append(DATE_FORMATTER.format(Instant.ofEpochMilli(event.getTimeStamp())));
        
        // 线程名
        sb.append(" [").append(event.getThreadName()).append("]");
        
        // 日志级别
        sb.append(" ").append(event.getLevel().toString());
        
        // 追踪上下文
        if (includeTraceContext) {
            String traceId = TracingContextHolder.getCurrentTraceId();
            String spanId = TracingContextHolder.getCurrentSpanId();
            
            boolean hasTraceId = traceId != null && !traceId.isEmpty();
            boolean hasSpanId = spanId != null && !spanId.isEmpty();
            
            if (hasTraceId || hasSpanId) {
                sb.append(" [");
                if (hasTraceId) {
                    sb.append("traceId=").append(traceId);
                    if (hasSpanId) {
                        sb.append(", ");
                    }
                }
                if (hasSpanId) {
                    sb.append("spanId=").append(spanId);
                }
                sb.append("]");
            }
        }
        
        // Logger名称和消息
        sb.append(" ").append(event.getLoggerName()).append(" - ").append(event.getFormattedMessage());
        
        return sb.toString();
    }
    
    /**
     * 添加追踪上下文信息到日志数据中
     * 
     * @param logData 日志数据Map
     */
    private void addTraceContext(final Map<String, Object> logData) {
        String traceId = TracingContextHolder.getCurrentTraceId();
        String spanId = TracingContextHolder.getCurrentSpanId();
        
        if (traceId != null && !traceId.isEmpty()) {
            logData.put("traceId", traceId);
        }
        
        if (spanId != null && !spanId.isEmpty()) {
            logData.put("spanId", spanId);
        }
    }
    
    // Getters and Setters
    
    public boolean isJsonFormat() {
        return jsonFormat;
    }
    
    public void setJsonFormat(final boolean jsonFormat) {
        this.jsonFormat = jsonFormat;
    }
    
    public boolean isIncludeTraceContext() {
        return includeTraceContext;
    }
    
    public void setIncludeTraceContext(final boolean includeTraceContext) {
        this.includeTraceContext = includeTraceContext;
    }

    public String getInstanceId() {
        return instanceId;
    }

    public void setInstanceId(final String instanceId) {
        this.instanceId = instanceId;
    }
}