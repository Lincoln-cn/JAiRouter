package org.unreal.modelrouter.common.exceptionhandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import org.unreal.modelrouter.common.exception.InvalidChatRequestException;
import org.unreal.modelrouter.monitor.monitoring.error.ErrorTracker;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * V1 入口异常兜底链：真实 WebFlux 解码直接抛出的 InvalidChatRequestException 须由
 * {@link ReactiveGlobalExceptionHandler} 转为 400，而不是落进通用 500 分支。
 */
@DisplayName("V1 入站图片校验异常由 ReactiveGlobalExceptionHandler 兜底为 400")
class ReactiveGlobalExceptionHandlerVisionInputTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String OPENAI_PATH = "/v1/chat/completions";
    private static final String GENERIC_PATH = "/api/v1/chat/completions";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("直接抛出的 InvalidChatRequestException 在两个协议面均返回 400 且错误追踪记录正确")
    @SuppressWarnings("unchecked")
    void directInvalidChatRequestMapsToSecure400ForBothProtocols() throws Exception {
        final ErrorTracker tracker = mock(ErrorTracker.class);
        final ReactiveGlobalExceptionHandler handler = new ReactiveGlobalExceptionHandler(tracker);
        final String reason = "invalid base64 data";
        final String secret = "data:image/png;base64,SECRET_MARKER";

        for (final String path : new String[] {OPENAI_PATH, GENERIC_PATH}) {
            final MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.post(path).build());
            handler.handle(exchange, new InvalidChatRequestException(reason)).block(TIMEOUT);

            assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode(), path);
            final String body = exchange.getResponse().getBodyAsString().block(TIMEOUT);
            final JsonNode json = objectMapper.readTree(body);
            if (OPENAI_PATH.equals(path)) {
                assertEquals(reason, json.path("error").path("message").asText());
                assertEquals("invalid_request_error", json.path("error").path("type").asText());
                assertEquals("400", json.path("error").path("code").asText());
            } else {
                assertEquals(reason, json.path("message").asText());
                assertEquals("400", json.path("errorCode").asText());
                assertFalse(json.path("success").asBoolean(true));
            }
            assertFalse(body.contains(secret), "响应不得回显原始 data URL");
        }

        final ArgumentCaptor<Map<String, Object>> infoCaptor = ArgumentCaptor.forClass(Map.class);
        verify(tracker, times(2)).trackError(any(Throwable.class),
                eq("reactive_global_exception_handling"), infoCaptor.capture());
        for (final Map<String, Object> info : infoCaptor.getAllValues()) {
            assertEquals("400", info.get("responseStatus"));
            assertEquals("400", info.get("errorCode"));
        }
    }

    @Test
    @DisplayName("WebFlux 包装后的 InvalidChatRequestException 仍提升安全文案并返回 400")
    @SuppressWarnings("unchecked")
    void wrappedInvalidChatRequestKeepsSafeReasonForBothProtocols() throws Exception {
        final ErrorTracker tracker = mock(ErrorTracker.class);
        final ReactiveGlobalExceptionHandler handler = new ReactiveGlobalExceptionHandler(tracker);
        final String reason = "image source url must be a valid absolute http(s) URL";
        final String secret = "https://images.example.com/photo.png?token=SECRET_MARKER";
        final ServerWebInputException wrapped = new ServerWebInputException(
                "Failed to read HTTP message", null, new InvalidChatRequestException(reason));

        for (final String path : new String[] {OPENAI_PATH, GENERIC_PATH}) {
            final MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.post(path).build());
            handler.handle(exchange, wrapped).block(TIMEOUT);

            assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode(), path);
            final String body = exchange.getResponse().getBodyAsString().block(TIMEOUT);
            final JsonNode json = objectMapper.readTree(body);
            if (OPENAI_PATH.equals(path)) {
                assertEquals(reason, json.path("error").path("message").asText());
                assertEquals("invalid_request_error", json.path("error").path("type").asText());
                assertEquals("400", json.path("error").path("code").asText());
            } else {
                assertEquals(reason, json.path("message").asText());
                assertEquals("400", json.path("errorCode").asText());
                assertFalse(json.path("success").asBoolean(true));
            }
            assertFalse(body.contains("Failed to read HTTP message"));
            assertFalse(body.contains(secret), "响应不得回显原始 URL");
        }

        final ArgumentCaptor<Map<String, Object>> infoCaptor = ArgumentCaptor.forClass(Map.class);
        verify(tracker, times(2)).trackError(any(Throwable.class),
                eq("reactive_global_exception_handling"), infoCaptor.capture());
        for (final Map<String, Object> info : infoCaptor.getAllValues()) {
            assertEquals("400", info.get("responseStatus"));
            assertEquals("400", info.get("errorCode"));
        }
    }
}
