package org.unreal.modelrouter.config;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * issue #1473 的守卫：生产档下 {@code org.unreal.modelrouter} 的 logger 此前只挂文件类 appender，
 * 启动门闩 fail-fast 抛出的 {@code IllegalStateException} 只进 {@code /app/logs/*.log}，
 * {@code docker logs} 里一行明细都没有，运维只能看到容器反复重启。
 *
 * <p>本测试确保该 logger 在 {@code prod & !json-logs} 块里挂了 CONSOLE —— 它 level=WARN，
 * 不会把热路径日志放大到 stdout。</p>
 */
@DisplayName("#1473 生产档启动门闩明细进标准输出")
class ProdGateConsoleGuardTest {

    private static final String LOGBACK = "logback-spring.xml";

    @Test
    @DisplayName("prod 块的 org.unreal.modelrouter logger 挂了 CONSOLE")
    void prodModelRouterLoggerHasConsoleAppender() throws IOException {
        final String xml = readLogback();
        final Matcher prodBlock = Pattern.compile(
                "<springProfile\\s+name=\"prod &amp; !json-logs\">(.*?)</springProfile>", Pattern.DOTALL).matcher(xml);
        assertTrue(prodBlock.find(), "logback-spring.xml 里应存在 prod & !json-logs 块");

        final Matcher logger = Pattern.compile(
                "<logger name=\"org\\.unreal\\.modelrouter\" level=\"WARN\"[^>]*>(.*?)</logger>",
                Pattern.DOTALL).matcher(prodBlock.group(1));
        assertTrue(logger.find(), "prod 块里应存在 org.unreal.modelrouter 的 WARN logger");

        final String appenders = logger.group(1);
        assertTrue(appenders.contains("ref=\"CONSOLE\""),
                "prod 块的 org.unreal.modelrouter logger 应挂 CONSOLE（#1473），实际：" + appenders.trim());
        assertTrue(appenders.contains("ref=\"ASYNC_FILE\""),
                "文件通道不能被顺手删掉，实际：" + appenders.trim());
    }

    @Test
    @DisplayName("反空转：dev 块的同一 logger 本来就挂了 CONSOLE")
    void devModelRouterLoggerStillHasConsole() throws IOException {
        final String xml = readLogback();
        assertTrue(xml.contains("<springProfile name=\"dev &amp; !json-logs\">"), "dev 块应存在");
        assertTrue(xml.contains("<logger name=\"org.unreal.modelrouter\" level=\"DEBUG\" additivity=\"false\">"),
                "dev 块的 org.unreal.modelrouter logger 应存在");
    }

    private static String readLogback() throws IOException {
        try (var in = new ClassPathResource(LOGBACK).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
