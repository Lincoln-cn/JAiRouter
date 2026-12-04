package org.unreal.modelrouter.monitor.tracing.logger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.status.Status;
import org.mockito.Mockito;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TracingLogbackAppender} 的 JSON 输出（issue #211）。
 *
 * <p>本 appender 直接往 {@code System.out} 写（它是容器里 stdout 结构化日志的唯一写出点，
 * 见 {@code logback-spring.xml} 的 {@code json-logs} profile），因此测试捕获 stdout 后断言 JSON 字段：
 * 配了副本标识就必须带上 {@code instanceId}，没配就不能凭空写一个空字段。
 */
@DisplayName("TracingLogbackAppender 的 JSON 输出（issue #211）")
class TracingLogbackAppenderTest {

    private final PrintStream originalOut = System.out;
    private ByteArrayOutputStream captured;
    private TracingLogbackAppender appender;

    @BeforeEach
    void setUp() {
        captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        appender = new TracingLogbackAppender();
        appender.setJsonFormat(true);
        appender.start();
    }

    @AfterEach
    void tearDown() {
        appender.stop();
        System.setOut(originalOut);
    }

    @Test
    @DisplayName("配置了副本标识时 JSON 应带上 instanceId")
    void includesInstanceIdWhenConfigured() {
        appender.setInstanceId("jairouter-probe-1");

        appender.append(eventOf("hello"));

        final String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("\"instanceId\":\"jairouter-probe-1\""),
                "多副本下需要按副本检索日志，缺 instanceId 就做不到：" + out);
        assertTrue(out.contains("\"message\":\"hello\""), "消息本体应保留：" + out);
    }

    @Test
    @DisplayName("未配置副本标识时不应写出空 instanceId 字段")
    void omitsInstanceIdWhenAbsent() {
        appender.setInstanceId("");

        appender.append(eventOf("hello"));

        final String out = captured.toString(StandardCharsets.UTF_8);
        assertFalse(out.contains("instanceId"), "空值不应产生字段（保持既有 JSON 形状）：" + out);
    }

    @Test
    @DisplayName("格式化失败时诊断进 Logback Status，不写 stdout/stderr（issue #1432）")
    void formattingFailureGoesToStatusNotStdout() {
        final LoggerContext context = new LoggerContext();
        appender.setContext(context);
        final PrintStream originalErr = System.err;
        final ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
        try {
            // getLevel() 为 null：formatAsJson 里 event.getLevel().toString() 抛 NPE，进 catch 兜底。
            // 用哨兵消息判断「是否把原文回显」：断言「整体为空」会被框架自有的 stdout 噪音干扰，
            // 而回显兜底必然带出这条哨兵，判定更精确（issue #1432 删掉的正是 println(event.getFormattedMessage())）。
            // 用真实的 LoggingEvent 且不设 level：formatAsJson 里 event.getLevel() 为 null 会抛 NPE，
            // 必然进入 catch 兜底（比 mock 更可靠 —— mock 的 getLevel() 可能给出默认值，导致事件被
            // 正常格式化输出，等于没测到失败路径）。
            captured.reset();
            final String sentinel = "LEAK-SENTINEL-1432";
            // 参数顺序：fqcn, logger, level, message, throwable, argArray；level 传 null 触发 NPE，message 传哨兵用于检测回显
            final ch.qos.logback.classic.spi.LoggingEvent brokenEvent =
                    new ch.qos.logback.classic.spi.LoggingEvent(
                            "org.unreal.modelrouter.test",
                            new ch.qos.logback.classic.LoggerContext().getLogger("org.unreal.modelrouter.test"),
                            null, sentinel, null, null);

            appender.append(brokenEvent);

            final String stdout = captured.toString(StandardCharsets.UTF_8);
            final String stderr = capturedErr.toString(StandardCharsets.UTF_8);
            assertFalse(stdout.contains(sentinel),
                    "格式化失败不得向 stdout 回显原文（issue #1432 删掉了兜底回显）：" + stdout);
            assertTrue(stdout.isEmpty(),
                    "格式化失败不得向 stdout 写任何东西（issue #1432）：" + stdout);
            assertTrue(stderr.isEmpty(),
                    "格式化失败不得向 stderr 直写诊断（issue #1432 改走 Logback Status）：" + stderr);
            final List<Status> statuses = context.getStatusManager().getCopyOfStatusList();
            assertTrue(statuses.stream().anyMatch(s -> s.getMessage().contains("Formatting error")),
                    "格式化失败的诊断应进 Logback Status：" + statuses);
        } finally {
            System.setErr(originalErr);
        }
    }

    private static LoggingEvent eventOf(final String message) {
        final LoggerContext context = new LoggerContext();
        final Logger logger = context.getLogger("org.unreal.modelrouter.test");
        return new LoggingEvent("org.unreal.modelrouter.test", logger, Level.INFO, message, null, null);
    }
}
