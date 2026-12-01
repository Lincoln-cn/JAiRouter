package org.unreal.modelrouter.adapter.handler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.router.adapter.ResponseBodyLogSummary;
import org.unreal.modelrouter.router.adapter.builder.RequestBuilder;
import org.unreal.modelrouter.router.adapter.handler.ResponseHandler;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.adapter.request.NonStreamingRequestProcessor;
import org.unreal.modelrouter.router.adapter.request.TokenUsageExtractor;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #1303：非 JSON 响应体不得原文落进错误日志 / 错误消息.
 *
 * <p>issue 点名 {@code ResponseHandler.handleResponse} 的 JacksonException 分支
 * （此前 {@code logger.error("无法解析下游服务的响应体：{}", responseEntity.getBody(), e)}）。
 * 同族的活路径还有两处：{@code ResponseHandler} 与 {@code NonStreamingRequestProcessor} 的
 * 非 2xx 兜底把响应体原文拼进 {@code ResponseStatusException} 的 reason —— 该 reason 会被
 * {@code ReactiveGlobalExceptionHandler} 写进 ERROR 日志、也会回给调用方，上游错误页（HTML）
 * 里的 PII 就此落地。三处统一改为「长度 + UTF-8 字节数 + SHA-256 前缀」摘要。</p>
 *
 * @author JAiRouter Team
 * @since 3.5.6
 */
@DisplayName("#1303 非 JSON 响应体不入错误日志")
class DownstreamBodyNotLoggedTest {

    /** 刻意带上像密钥、中文与 prompt 的片段，任何一段出现在日志/错误消息里都算泄漏。 */
    private static final String SECRET_BODY =
            "<html>用户私密提示词-sk-live-abcdef123456 模型补全内容</html>";

    private static final String[] SECRET_FRAGMENTS = {
        "用户私密提示词", "sk-live-abcdef123456", "模型补全内容", "<html>"
    };

    private static NonStreamingRequestProcessor newProcessor() {
        return new NonStreamingRequestProcessor(
                new ObjectMapper(),
                mock(RequestBuilder.class),
                mock(AdapterMetricsRecorder.class),
                mock(TokenUsageExtractor.class));
    }

    /**
     * 驱动真实请求路径，返回拿到的异常。
     *
     * @param entity {@code toEntity} 返回的下游实体（2xx 非 JSON，或非 2xx 带错误体）
     */
    private static ResponseStatusException drive(final ResponseEntity<String> entity) {
        final NonStreamingRequestProcessor processor = newProcessor();

        final WebClient client = mock(WebClient.class);
        final WebClient.RequestBodyUriSpec uriSpec = mock(WebClient.RequestBodyUriSpec.class);
        final WebClient.RequestBodySpec bodySpec = mock(WebClient.RequestBodySpec.class);
        final WebClient.ResponseSpec responseSpec = mock(WebClient.ResponseSpec.class);

        when(client.post()).thenReturn(uriSpec);
        when(uriSpec.uri(anyString())).thenReturn(bodySpec);
        // #1280：出站守卫把展开后的 URI 直接交给 uri(...)，走的是 uri(URI) 重载而不是 uri(String)。
        when(uriSpec.uri(any(java.net.URI.class))).thenReturn(bodySpec);
        when(bodySpec.contentType(any(MediaType.class))).thenReturn(bodySpec);
        when(bodySpec.header(anyString(), any(String[].class))).thenReturn(bodySpec);
        when(bodySpec.body(any(BodyInserter.class))).thenReturn(bodySpec);
        when(bodySpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.onStatus(any(), any())).thenReturn(responseSpec);
        when(responseSpec.toEntity(String.class)).thenReturn(Mono.just(entity));

        final ModelInstance instance = new ModelInstance();
        instance.setName("inst-1");
        instance.setBaseUrl("https://api.example.com");

        final ServerHttpRequest httpRequest = mock(ServerHttpRequest.class);
        when(httpRequest.getAttributes()).thenReturn(new HashMap<>(Map.of()));

        return assertThrows(ResponseStatusException.class, () -> processor.processRequest(
                Map.of("model", "gpt-4"),
                null,
                client,
                "/v1/chat/completions",
                instance,
                ServiceType.chat,
                String.class,
                "openai",
                request -> request,
                response -> response,
                null,
                httpRequest,
                null).block());
    }

    private static void assertNoLeak(final String text, final String where) {
        for (String fragment : SECRET_FRAGMENTS) {
            assertFalse(text.contains(fragment),
                    where + " 不得含响应体片段 [" + fragment + "]：" + text);
        }
    }

    @Test
    @DisplayName("解析失败路径：ERROR 日志只有长度与摘要，正文片段一个都不出现")
    void unparseableBodyIsNotLogged() {
        final ResponseHandler handler = new ResponseHandler(new ObjectMapper());
        final Logger logger = (Logger) LoggerFactory.getLogger(ResponseHandler.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            final ResponseEntity<String> bad = ResponseEntity.ok(SECRET_BODY);
            final ResponseStatusException error = assertThrows(ResponseStatusException.class,
                    () -> handler.handleResponse(bad, "test-adapter").block());
            assertEquals(500, error.getStatusCode().value(), "解析失败仍按 500 返回");

            final ILoggingEvent event = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.ERROR)
                    .filter(e -> e.getFormattedMessage().contains("无法解析下游服务的响应体"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("没有记录 ERROR 日志：" + appender.list));

            final String message = event.getFormattedMessage();
            assertTrue(message.contains("chars/"), "必须记长度：" + message);
            assertTrue(message.contains("sha256="), "必须记摘要：" + message);
            assertNoLeak(message, "ERROR 日志");

            assertNotNull(event.getThrowableProxy(), "异常栈必须保留（排障需要异常类型与行号）");
            assertTrue(event.getThrowableProxy().getClassName().toLowerCase().contains("jackson"),
                    "须保留 Jackson 解析异常类型：" + event.getThrowableProxy().getClassName());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("摘要形态：null 体、字符/字节口径、同文同摘要、异文异摘要、长度恒定")
    void summaryShape() {
        assertEquals("null", ResponseBodyLogSummary.summarizeForLog(null));

        final String chinese = "中文";
        final String chineseSummary = ResponseBodyLogSummary.summarizeForLog(chinese);
        assertTrue(chineseSummary.startsWith("2 chars/6 bytes "),
                "按字符数 + UTF-8 字节数记（中文 2 字 6 字节）：" + chineseSummary);

        final String a = ResponseBodyLogSummary.summarizeForLog("abc");
        assertEquals(a, ResponseBodyLogSummary.summarizeForLog("abc"), "同内容摘要必须稳定");
        assertFalse(a.equals(ResponseBodyLogSummary.summarizeForLog("abd")), "不同内容摘要必须不同");
        assertTrue(a.matches("3 chars/3 bytes sha256=[0-9a-f]{16}"),
                "摘要格式固定、且只有 16 位十六进制前缀：" + a);

        final String huge = "x".repeat(200_000);
        final String hugeSummary = ResponseBodyLogSummary.summarizeForLog(huge);
        assertTrue(hugeSummary.length() < 80, "摘要不得携带正文：" + hugeSummary);
        assertFalse(hugeSummary.contains("xxxx"), "摘要不得含正文片段：" + hugeSummary);
    }

    @Test
    @DisplayName("ResponseHandler 非 2xx：错误消息只给摘要，不带响应体原文")
    void handlerErrorReasonIsRedacted() {
        final ResponseHandler handler = new ResponseHandler(new ObjectMapper());
        final ResponseEntity<String> bad = ResponseEntity
                .status(HttpStatus.BAD_GATEWAY)
                .body(SECRET_BODY);

        final ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> handler.handleResponse(bad, "test-adapter").block());

        assertEquals(502, error.getStatusCode().value(), "状态码仍原样透传");
        assertNoLeak(error.getReason(), "错误消息");
        assertNoLeak(error.getMessage(), "异常 message");
        assertTrue(error.getReason().contains("sha256="), "错误消息应留可对齐的摘要：" + error.getReason());
    }

    @Test
    @DisplayName("NonStreamingRequestProcessor 非 2xx 兜底（活路径）：错误消息只给摘要")
    void processorErrorReasonIsRedacted() {
        final ResponseEntity<String> bad = ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(SECRET_BODY);

        final ResponseStatusException error = drive(bad);

        assertEquals(500, error.getStatusCode().value(), "状态码仍原样透传");
        assertNoLeak(error.getReason(), "错误消息");
        assertNoLeak(error.getMessage(), "异常 message");
        assertTrue(error.getReason().contains("sha256="), "错误消息应留可对齐的摘要：" + error.getReason());
    }
}
