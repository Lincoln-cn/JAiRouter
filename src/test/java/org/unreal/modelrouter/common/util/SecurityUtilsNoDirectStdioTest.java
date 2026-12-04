package org.unreal.modelrouter.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link SecurityUtils} 不得直接写标准输出/标准错误（issue #1432）。
 *
 * <p>该类的 {@code getCurrentUserId()} 兜底分支只有在「非阻塞线程上调用阻塞 API」时才会进入，
 * 该条件在测试中**可确定性触发**：reactor-core 3.8.8 的 {@code BlockingOptionalMonoSubscriber.blockingGet()}
 * 首行就是 {@code Schedulers.isInNonBlockingThread()} 检查并抛 {@code IllegalStateException}（该版本的
 * {@code Mono.blockOptional(Duration)} 无 Callable 短路），故用 {@code subscribeOn(Schedulers.parallel())}
 * 即可稳定进 catch。下方同时守护**源码契约**（兜底诊断必须走 SLF4J logger，
 * 不得再用 {@code System.err}/{@code System.out}），并用运行时断言验证 catch 触发时确实走了 logger。</p>
 */
@DisplayName("SecurityUtils 不直写标准输出/标准错误（issue #1432）")
class SecurityUtilsNoDirectStdioTest {

    private static final Path SOURCE = Paths.get(
            "src/main/java/org/unreal/modelrouter/common/util/SecurityUtils.java");

    @Test
    @DisplayName("兜底分支走 logger 且不直写标准错误（issue #1432）")
    void fallbackBranchLogsWarnInsteadOfWritingStderr() {
        // 被测代码用 LoggerFactory.getLogger(SecurityUtils.class) 取 logger，这里用同样的方式取实例后挂 ListAppender，
        // 避免 logger 实例解析差异导致假红（被测代码与测试必须拿到同一个 Logger 实例）。
        final ch.qos.logback.classic.LoggerContext ctx =
                (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        final ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SecurityUtils.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logAppender =
                new ch.qos.logback.core.read.ListAppender<>();
        logAppender.setContext(ctx);
        logAppender.start();
        logger.addAppender(logAppender);
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);

        final java.io.PrintStream originalErr = System.err;
        final java.io.ByteArrayOutputStream capturedErr = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(capturedErr, true, StandardCharsets.UTF_8));
        try {
            // 触发兜底：blockOptional() 在非阻塞线程必抛 ISE（见类注释的字节码依据）→ catch 生效 → 返 "system"。
            final String userId = reactor.core.publisher.Mono.fromCallable(SecurityUtils::getCurrentUserId)
                    .subscribeOn(reactor.core.scheduler.Schedulers.parallel())
                    .block(java.time.Duration.ofSeconds(5));
            assertEquals("system", userId,
                    "兜底分支应生效返回 system（证明 catch 真实触发，防假绿）");

            // 选「断言走 logger」而非「断言 stderr 为空」：前者直接对应改动语义（诊断走 SLF4J），
            // 后者会被 Logback 的日志输出干扰（warn 可能被配置送到 stderr）而假红；
            // 故主断言 ListAppender 收到 warn，再用 stderr 反向断言补一层。
            assertEquals(1, logAppender.list.size(),
                    "兜底分支应记录且仅记录一条 warn：" + logAppender.list);
            assertEquals(ch.qos.logback.classic.Level.WARN, logAppender.list.get(0).getLevel(),
                    "应为 warn 级别");

            final String stderr = capturedErr.toString(StandardCharsets.UTF_8);
            assertFalse(stderr.contains("获取当前用户ID时发生异常"),
                    "兜底诊断必须走 logger，不得再直写 System.err：" + stderr);
        } finally {
            System.setErr(originalErr);
            logger.detachAppender(logAppender);
            logAppender.stop();
        }
    }


    @Test
    @DisplayName("源码中不得出现 System.err / System.out 直写")
    void sourceDoesNotWriteToStandardStreams() throws IOException {
        assumeTrue(Files.exists(SOURCE),
                "当前工作目录不是项目根（CI 从根目录运行，会正常执行这条断言）");

        final String source = Files.readString(SOURCE, StandardCharsets.UTF_8);

        // 只检查代码行：注释里会提到 System.err（说明改动缘由），那不算直写
        final java.util.List<String> offenders = source.lines()
                .filter(line -> {
                    final String t = line.trim();
                    return !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")
                            && (t.contains("System.err") || t.contains("System.out"));
                })
                .toList();
        assertTrue(offenders.isEmpty(),
                "兜底路径不得直写标准流（issue #1432 已改走 logger）：" + offenders);
    }
}
