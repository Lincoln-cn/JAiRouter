package org.unreal.modelrouter.common.exceptionhandler;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import org.unreal.modelrouter.common.exception.ClientFacingException;
import org.unreal.modelrouter.monitor.monitoring.error.ErrorTracker;

import reactor.test.StepVerifier;

/**
 * #856：兜底 500 只给固定文案，异常原文只进日志。
 *
 * <p>此前两个兜底分支都把 {@code ex.getMessage()} 拼进响应体（「系统异常: …」），
 * 内部类名、SQL 片段、文件路径都可能被带出去。本用例把带敏感文本的异常喂给真实处理器，
 * 断言客户端可见体不含原文、不含类名，而日志侧仍然记录异常。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("兜底 500 不回显异常原文（#856）")
class GenericErrorNoDetailLeakTest {

    private static final String SECRET = "jdbc:h2:file:./data/jairouter;user=sa;password=SuperSecret123";
    private static final String IMAGE_DATA = "data:image/png;base64,QUJDVklTS05TRUNSRVQxMjM0NTY=";
    private static final String SIGNED_IMAGE_URL =
            "https://cdn.example.com/private/photo.png?token=QUERY_SECRET_987&sign=XYZ";

    @Mock
    private ErrorTracker errorTracker;

    private ReactiveGlobalExceptionHandler handler;

    @BeforeEach
    void setUp() {
        handler = new ReactiveGlobalExceptionHandler(errorTracker);
    }

    @Test
    @DisplayName("856-001 /v1 面兜底 500 不回显异常原文与类名")
    void genericFailureOnProtocolFaceHidesDetails() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        final IllegalStateException exception = new IllegalStateException("底层失败: " + SECRET);

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("系统异常"), "文案应能看出是服务端兜底，实际: " + body);
        assertFalse(body.contains("SuperSecret123"), "错误体不得回显异常原文，实际: " + body);
        assertFalse(body.contains("jdbc:h2"), "错误体不得回显连接串，实际: " + body);
        assertFalse(body.contains("IllegalStateException"), "错误体不得回显异常类名，实际: " + body);
    }

    @Test
    @DisplayName("856-002 非 /v1 面兜底 500 同样只给固定文案")
    void genericFailureOnConsoleFaceHidesDetails() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());
        final RuntimeException exception = new RuntimeException("查询失败: " + SECRET);

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("系统异常"), "文案应能看出是服务端兜底，实际: " + body);
        assertFalse(body.contains("SuperSecret123"), "错误体不得回显异常原文，实际: " + body);
        assertFalse(body.contains("RuntimeException"), "错误体不得回显异常类名，实际: " + body);
    }

    @Test
    @DisplayName("856-003 同步版处理器（ServerExceptionHandler）同样不回显原文")
    void syncHandlerHidesDetails() {
        final ServerExceptionHandler syncHandler = new ServerExceptionHandler(errorTracker);
        final RuntimeException exception = new RuntimeException("查询失败: " + SECRET);

        final var response = syncHandler.handleException(exception);

        assertEquals("500", response.getErrorCode());
        assertTrue(response.getMessage().contains("系统异常"), "实际: " + response.getMessage());
        assertFalse(response.getMessage().contains("SuperSecret123"),
                "兜底文案不得回显异常原文，实际: " + response.getMessage());
    }

    // ==================== #1197：参数类异常不再回显原文 ====================

    @Test
    @DisplayName("1197-001 请求体解析异常：字段名与期望类型不外显")
    void webInputExceptionHidesParseDetail() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/models").build());
        final ServerWebInputException exception = new ServerWebInputException(
                "JSON parse error: Cannot deserialize value of type `int` from String \"abc\"");

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("请求体无效或缺失"), "实际: " + body);
        assertFalse(body.contains("Cannot deserialize"), "不得回显解析细节，实际: " + body);
        assertFalse(body.contains("abc"), "不得回显请求体片段，实际: " + body);
    }

    @Test
    @DisplayName("1197-002 参数校验异常：原文只进日志")
    void illegalArgumentExceptionHidesDetail() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());
        final IllegalArgumentException exception =
                new IllegalArgumentException("'username' must not be null");

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("参数验证失败"), "实际: " + body);
        assertFalse(body.contains("must not be null"), "不得回显校验原文，实际: " + body);
        assertFalse(body.contains("'username'"), "不得回显字段名，实际: " + body);
    }

    @Test
    @DisplayName("1197-003 ClientFacingException：人工确认过的业务语仍可外显")
    void clientFacingExceptionStaysVisible() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());
        final ClientFacingException exception = new ClientFacingException("用户名不能为空");

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("用户名不能为空"), "业务校验语应到达调用方，实际: " + body);
        assertTrue(body.contains("参数验证失败"), "实际: " + body);
    }

    // ==================== #1352：ResponseStatusException reason 的二次兜底 ====================

    @Test
    @DisplayName("1352-001 reason 带异常字样：固定文案，内部类名与方法名不外显")
    void suspiciousReasonReplacedByFixedMessage() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());
        final ResponseStatusException exception = new ResponseStatusException(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "NullPointerException at com.x.Y.z.doWork(Y.java:42)");

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("请求处理失败"), "文案应能看出是通用失败，实际: " + body);
        assertFalse(body.contains("com.x.Y.z"), "不得回显方法名，实际: " + body);
        assertFalse(body.contains("NullPointerException"), "不得回显异常类名，实际: " + body);
        assertFalse(body.contains("Y.java"), "不得回显文件名，实际: " + body);
    }

    @Test
    @DisplayName("1352-002 reason 超过 200 字符：改用固定文案")
    void overlongReasonReplacedByFixedMessage() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());
        final StringBuilder reason = new StringBuilder();
        while (reason.length() < 240) {
            reason.append("internal detail com.x.Y.z ");
        }
        final ResponseStatusException exception = new ResponseStatusException(
                HttpStatus.INTERNAL_SERVER_ERROR, reason.toString());

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        final String body = bodyOf(exchange);
        assertTrue(body.contains("请求处理失败"), "实际: " + body);
        assertFalse(body.contains("doWork"), "超长 reason 不得原样下发，实际: " + body);
        assertFalse(body.contains("internal detail"), "超长 reason 不得原样下发，实际: " + body);
    }

    @Test
    @DisplayName("1352-003 reason 为空：改用固定文案而不是拼出 null")
    void blankReasonReplacedByFixedMessage() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());
        final ResponseStatusException exception =
                new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, (String) null);

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        final String body = bodyOf(exchange);
        assertTrue(body.contains("请求处理失败"), "实际: " + body);
        assertFalse(body.contains("null"), "不得拼出 null 字样，实际: " + body);
    }

    @Test
    @DisplayName("1352-004 正常 reason 保留既有「请求处理失败: <reason>」形态")
    void cleanReasonKeepsLegacyShape() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());
        final ResponseStatusException exception = new ResponseStatusException(
                HttpStatus.BAD_REQUEST, "参数错误");

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("请求处理失败: 参数错误"),
                "正常 reason 不得被兜底遮蔽，实际: " + body);
    }

    @Test
    @DisplayName("1352-005 /v1 协议面：reason 带异常细节时 error.message 同样只剩固定文案")
    void suspiciousReasonHiddenOnProtocolFace() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        final ResponseStatusException exception = new ResponseStatusException(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "NullPointerException at com.x.Y.z.doWork(Y.java:42)");

        StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, exchange.getResponse().getStatusCode());
        final String body = bodyOf(exchange);
        assertTrue(body.contains("请求处理失败"), "协议面应给出可识别的固定文案，实际: " + body);
        assertFalse(body.contains("com.x.Y.z"), "协议面不得回显方法名，实际: " + body);
        assertFalse(body.contains("NullPointerException"), "协议面不得回显异常类名，实际: " + body);
    }

    @Test
    @DisplayName("V5a-001 请求解析异常：响应与日志都不含图片 base64 或签名 URL 查询串")
    void imagePayloadInParseExceptionIsRedactedFromBodyAndLog() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        final ServerWebInputException exception = new ServerWebInputException(
                "JSON parse error: Unexpected character while reading " + IMAGE_DATA + " ; url=" + SIGNED_IMAGE_URL);
        final Logger logger = (Logger) LoggerFactory.getLogger(ReactiveGlobalExceptionHandler.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();
            final String body = bodyOf(exchange);
            assertTrue(body.contains("请求体无效或缺失"), "实际: " + body);
            assertFalse(body.contains("QUJDVklTS05TRUNSRVQxMjM0NTY="), "响应体不得回显 data URL payload");
            assertFalse(body.contains("QUERY_SECRET_987"), "响应体不得回显 URL query");
            assertFalse(body.contains("data:image/png"), "响应体不得回显 data URL 前缀");

            final ILoggingEvent event = appender.list.stream()
                    .filter(e -> e.getFormattedMessage().contains("请求体读取异常"))
                    .findFirst().orElseThrow(() -> new AssertionError("没有记录请求体解析日志：" + appender.list));
            final String message = event.getFormattedMessage();
            assertTrue(message.contains("[image data:image/png;base64 28 chars]"),
                    "日志应说明图片已被长度摘要替代: " + message);
            assertTrue(message.contains("https://cdn.example.com/private/photo.png"), "日志可保留无查询串的 URL: " + message);
            assertFalse(message.contains("QUJDVklTS05TRUNSRVQxMjM0NTY="), "日志不得回显图片 base64: " + message);
            assertFalse(message.contains("QUERY_SECRET_987"), "日志不得回显 URL query: " + message);
            assertFalse(message.contains("sign=XYZ"), "日志不得回显 URL fragment/sign: " + message);
            assertFalse(message.contains("data:image/png;base64,QUJD"), "日志不得回显完整 data URL: " + message);
            assertFalse(event.getFormattedMessage().contains("QUJD"), "日志不得包含任意 base64 前缀");
            assertEquals(null, event.getThrowableProxy(), "该解析异常分支不应展开含原始请求的堆栈");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("V5a-002 参数校验异常：错误响应不回显，日志只记脱敏摘要")
    void imagePayloadInValidationExceptionIsRedactedFromLog() {
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        final IllegalArgumentException exception = new IllegalArgumentException(
                "Invalid image source " + IMAGE_DATA + " and " + SIGNED_IMAGE_URL);
        final Logger logger = (Logger) LoggerFactory.getLogger(ReactiveGlobalExceptionHandler.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            StepVerifier.create(handler.handle(exchange, exception)).verifyComplete();
            final String body = bodyOf(exchange);
            assertTrue(body.contains("参数验证失败"), "实际: " + body);
            assertFalse(body.contains("QUJDVklTS05TRUNSRVQxMjM0NTY="), "响应体不得回显图片原文");
            assertFalse(body.contains("QUERY_SECRET_987"), "响应体不得回显 URL query");

            final ILoggingEvent event = appender.list.stream()
                    .filter(e -> e.getFormattedMessage().contains("参数验证异常"))
                    .findFirst().orElseThrow(() -> new AssertionError("没有记录参数校验日志：" + appender.list));
            final String message = event.getFormattedMessage();
            assertTrue(message.contains("[image data:image/png;base64 28 chars]"),
                    "日志应含 data URL 长度摘要: " + message);
            assertFalse(message.contains("QUJDVklTS05TRUNSRVQxMjM0NTY="), "日志不得回显图片原文: " + message);
            assertFalse(message.contains("data:image/png;base64,QUJD"), "日志不得回显完整 data URL: " + message);
            assertFalse(message.contains("QUERY_SECRET_987"), "日志不得回显 URL query: " + message);
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static String bodyOf(final ServerWebExchange exchange) {
        return ((MockServerHttpResponse) exchange.getResponse()).getBodyAsString().block();
    }
}
