package org.unreal.modelrouter.common.exceptionhandler;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import org.unreal.modelrouter.common.controller.response.RouterResponse;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V5a：注解控制器 advice 的异常响应与日志不得原样带出图片输入.
 */
@DisplayName("GlobalControllerExceptionHandler 图片错误信息安全测试")
class GlobalControllerExceptionHandlerVisionTest {

    private static final String SECRET = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo=";
    private static final String RAW_DATA_URL = "data:image/png;base64," + SECRET;
    private static final String SIGNED_URL = "https://cdn.example.com/private/photo.png?token=QUERY_SECRET";
    private static final String IMAGE_DATA_PLACEHOLDER = "[image data:image/png;base64 36 chars]";
    private static final String IMAGE_URL_PLACEHOLDER = "[image https://cdn.example.com/private/photo.png]";

    @Test
    @DisplayName("/api 面：错误消息与 warn 日志均只保留图片占位摘要")
    void apiErrorBodyAndLog_shouldRedactImageLocations() {
        final GlobalControllerExceptionHandler handler = new GlobalControllerExceptionHandler();
        final MockServerWebExchange exchange = exchange("/api/v1/chat/completions");
        final ServerWebInputException ex = new ServerWebInputException(
                "Invalid request body " + RAW_DATA_URL + " " + SIGNED_URL);
        final Logger logger = (Logger) LoggerFactory.getLogger(GlobalControllerExceptionHandler.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            final ResponseEntity<?> response = handler.handleResponseStatusException(ex, exchange);

            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            final RouterResponse<?> body = assertInstanceOf(RouterResponse.class, response.getBody());
            assertRedacted(body.getMessage());

            final ILoggingEvent event = appender.list.stream()
                    .filter(item -> item.getFormattedMessage().contains("捕获到响应状态异常"))
                    .findFirst().orElseThrow(() -> new AssertionError("没有记录 advice 异常日志"));
            assertRedacted(event.getFormattedMessage());
            assertNull(event.getThrowableProxy());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("/v1/messages 面：客户端错误体同样脱敏，普通 reason 保持不变")
    void v1ErrorBody_shouldRedactImageLocationsWithoutChangingPlainReason() {
        final GlobalControllerExceptionHandler handler = new GlobalControllerExceptionHandler();
        final ResponseEntity<?> response = handler.handleResponseStatusException(
                new ServerWebInputException("Invalid request body " + RAW_DATA_URL + " " + SIGNED_URL),
                exchange("/v1/messages"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        final Map<?, ?> body = assertInstanceOf(Map.class, response.getBody());
        final Map<?, ?> error = assertInstanceOf(Map.class, body.get("error"));
        final String message = String.valueOf(error.get("message"));
        assertRedacted(message);

        final ResponseEntity<?> plain = handler.handleResponseStatusException(
                new ServerWebInputException("Request body is required"),
                exchange("/v1/messages"));
        final Map<?, ?> plainBody = assertInstanceOf(Map.class, plain.getBody());
        final Map<?, ?> plainError = assertInstanceOf(Map.class, plainBody.get("error"));
        final String plainMessage = String.valueOf(plainError.get("message"));
        assertTrue(plainMessage.contains("Request body is required"), plainMessage);
        assertFalse(plainMessage.contains("[image"), plainMessage);
    }

    private static void assertRedacted(final String value) {
        assertTrue(value.contains(IMAGE_DATA_PLACEHOLDER), value);
        assertTrue(value.contains(IMAGE_URL_PLACEHOLDER), value);
        assertFalse(value.contains(SECRET), value);
        assertFalse(value.contains("QUERY_SECRET"), value);
    }

    private static MockServerWebExchange exchange(final String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.post(path).build());
    }
}
