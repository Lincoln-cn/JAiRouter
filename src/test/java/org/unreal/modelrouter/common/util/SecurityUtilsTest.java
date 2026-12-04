package org.unreal.modelrouter.common.util;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SecurityUtils#getCurrentUserId()} 兜底路径的输出契约（issue #1432）。
 *
 * <p>该 catch 分支历史上直写 {@code System.err}：既污染 stderr，又绕过日志级别与收集配置。
 * 改走 SLF4J logger 后的可观察契约是「兜底信息进 logger、不再向 stdout/stderr 直写」。</p>
 *
 * <p>主断言选「走 logger」而非「捕获 stderr 断言为空」：后者在 catch 分支根本没被触发时也会
 * 通过（假绿），前者要求 warn 真实落进 logger，是正面证据。stderr 为空的反向断言在同一次
 * 捕获里顺手带上，一行补齐「既写 logger 又写 stderr」的盲区。</p>
 */
@DisplayName("SecurityUtils 兜底路径走 logger 而非 System.err（issue #1432）")
class SecurityUtilsTest {

    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    private ByteArrayOutputStream capturedOut;
    private ByteArrayOutputStream capturedErr;

    private LoggerContext loggerContext;
    private Logger securityUtilsLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        capturedOut = new ByteArrayOutputStream();
        capturedErr = new ByteArrayOutputStream();
        System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));

        loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        securityUtilsLogger = loggerContext.getLogger(SecurityUtils.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        securityUtilsLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        securityUtilsLogger.detachAppender(logAppender);
        logAppender.stop();
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    @DisplayName("取用户ID失败的兜底分支：warn 进 logger，且不向 stdout/stderr 直写")
    void fallbackBranchLogsWarnInsteadOfWritingStderr() {
        // 触发 catch 分支：在 Reactor 非阻塞线程（Schedulers.parallel）上调用 getCurrentUserId()，
        // 其内部 blockOptional() 会因「blocking 不被非阻塞线程支持」抛 IllegalStateException。
        final String userId = Mono.fromCallable(SecurityUtils::getCurrentUserId)
                .subscribeOn(Schedulers.parallel())
                .block(Duration.ofSeconds(5));

        // catch 分支确实被走到（防「没触发却假绿」）：兜底必须返回系统默认用户
        assertEquals("system", userId, "异常兜底应返回系统默认用户");

        // 主断言：兜底信息走了 logger（warn 级），消息保留原文案
        final List<ILoggingEvent> events = logAppender.list;
        assertEquals(1, events.size(), "兜底分支应记录且仅记录一条 warn：" + events);
        assertEquals(Level.WARN, events.get(0).getLevel(), "兜底信息应为 warn 级");
        assertTrue(events.get(0).getFormattedMessage().contains("获取当前用户ID时发生异常"),
                "warn 应保留原兜底文案：" + events.get(0).getFormattedMessage());

        // 反向断言：不得再污染 stderr（原缺陷面就是 System.err.println）。
        // 不断言 stdout 为空：Logback 的 ConsoleAppender 可能实时写 System.out，warn 落到
        // 捕获流属日志框架输出而非「直写」，断言它会假红。
        assertTrue(capturedErr.toString(StandardCharsets.UTF_8).isEmpty(),
                "兜底路径不得直写 System.err（issue #1432）：" + capturedErr);
    }
}
