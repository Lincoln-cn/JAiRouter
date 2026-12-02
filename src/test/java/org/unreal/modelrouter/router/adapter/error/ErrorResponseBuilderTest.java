package org.unreal.modelrouter.router.adapter.error;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.common.exception.DownstreamServiceException;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ErrorResponseBuilder 单元测试
 */
@ExtendWith(MockitoExtension.class)
class ErrorResponseBuilderTest {

    @InjectMocks
    private ErrorResponseBuilder builder;

    @Nested
    @DisplayName("buildErrorResponse(Throwable) 测试")
    class BuildErrorResponseTests {
        @Test
        @DisplayName("null 异常应返回 500 错误")
        void shouldReturn500ForNull() {
            StepVerifier.create(builder.buildErrorResponse((Throwable) null))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }

        @Test
        @DisplayName("ResponseStatusException 应保持原样")
        void shouldKeepResponseStatusException() {
            ResponseStatusException ex = new ResponseStatusException(HttpStatus.NOT_FOUND, "not found");

            StepVerifier.create(builder.buildErrorResponse(ex))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }

        @Test
        @DisplayName("WebClientResponseException 应保持状态码")
        void shouldKeepWebClientStatusCode() {
            WebClientResponseException ex = new WebClientResponseException(
                    404, "Not Found", null, null, null);

            StepVerifier.create(builder.buildErrorResponse(ex))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }

        @Test
        @DisplayName("DownstreamServiceException 应保持状态码")
        void shouldKeepDownstreamStatusCode() {
            DownstreamServiceException ex = new DownstreamServiceException("error", HttpStatus.BAD_GATEWAY);

            StepVerifier.create(builder.buildErrorResponse(ex))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }

        @Test
        @DisplayName("其他异常应转换为 500")
        void shouldConvertOtherExceptionsTo500() {
            RuntimeException ex = new RuntimeException("unexpected error");

            StepVerifier.create(builder.buildErrorResponse(ex))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }
    }

    @Nested
    @DisplayName("兜底 500 只给固定文案（#1352）")
    class FallbackMessageTests {
        @Test
        @DisplayName("NPE 的兜底 reason 不含参数名 / 异常类名 / 方法名")
        void shouldHideNullPointerExceptionDetails() {
            StepVerifier.create(builder.buildErrorResponse(new NullPointerException(
                            "The \"foo\" parameter of com.x.Y.z was null")))
                    .expectErrorSatisfies(error -> {
                        final ResponseStatusException status = (ResponseStatusException) error;
                        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, status.getStatusCode());
                        assertEquals("系统异常，请稍后重试", status.getReason(),
                                "兜底必须是固定文案，实际: " + status.getReason());
                        assertFalse(status.getReason().contains("foo"),
                                "不得回显参数名，实际: " + status.getReason());
                        assertFalse(status.getReason().contains("NullPointerException"),
                                "不得回显异常类名，实际: " + status.getReason());
                        assertFalse(status.getReason().contains("com.x.Y.z"),
                                "不得回显方法名，实际: " + status.getReason());
                    })
                    .verify();
        }

        @Test
        @DisplayName("长消息异常（<500 字符）的兜底 reason 仍是固定文案")
        void shouldHideLongFallbackMessage() {
            final StringBuilder longMessage = new StringBuilder();
            while (longMessage.length() < 480) {
                longMessage.append("internal detail: com.x.Y.z.doWork(NPE) ");
            }

            StepVerifier.create(builder.buildErrorResponse(new IllegalStateException(longMessage.toString())))
                    .expectErrorSatisfies(error -> {
                        final ResponseStatusException status = (ResponseStatusException) error;
                        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, status.getStatusCode());
                        assertEquals("系统异常，请稍后重试", status.getReason(),
                                "长消息不得原样下发，实际: " + status.getReason());
                        assertFalse(status.getReason().contains("doWork"),
                                "不得回显方法名，实际: " + status.getReason());
                    })
                    .verify();
        }

        @Test
        @DisplayName("ResponseStatusException 的 reason 原样保留（正常分支不受影响）")
        void shouldKeepResponseStatusExceptionReason() {
            StepVerifier.create(builder.buildErrorResponse(
                            new ResponseStatusException(HttpStatus.BAD_REQUEST, "参数错误")))
                    .expectErrorSatisfies(error -> {
                        final ResponseStatusException status = (ResponseStatusException) error;
                        assertEquals(HttpStatus.BAD_REQUEST, status.getStatusCode());
                        assertEquals("参数错误", status.getReason(),
                                "正常 reason 不得被兜底遮蔽，实际: " + status.getReason());
                    })
                    .verify();
        }
    }

    @Nested
    @DisplayName("buildErrorResponse(Throwable, String) 测试")
    class BuildErrorResponseWithMessageTests {
        @Test
        @DisplayName("null 异常应使用自定义消息")
        void shouldUseCustomMessageForNull() {
            StepVerifier.create(builder.buildErrorResponse((Throwable) null, "custom error"))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }

        @Test
        @DisplayName("应使用自定义消息")
        void shouldUseCustomMessage() {
            RuntimeException ex = new RuntimeException("original");

            StepVerifier.create(builder.buildErrorResponse(ex, "custom error"))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }
    }

    @Nested
    @DisplayName("buildErrorResponse(HttpStatus, String) 测试")
    class BuildErrorResponseWithHttpStatusTests {
        @Test
        @DisplayName("应使用指定的 HTTP 状态码")
        void shouldUseSpecifiedStatusCode() {
            StepVerifier.create(builder.buildErrorResponse(HttpStatus.BAD_REQUEST, "bad request"))
                    .expectError(ResponseStatusException.class)
                    .verify();
        }
    }

    @Nested
    @DisplayName("buildDownstreamError 测试")
    class BuildDownstreamErrorTests {
        @Test
        @DisplayName("401 错误应返回认证失败消息")
        void shouldReturnAuthFailureMessageFor401() {
            StepVerifier.create(builder.buildDownstreamError(HttpStatus.UNAUTHORIZED, "instance", "/path"))
                    .expectError(DownstreamServiceException.class)
                    .verify();
        }

        @Test
        @DisplayName("400 错误应返回请求错误消息")
        void shouldReturnRequestErrorMessageFor400() {
            StepVerifier.create(builder.buildDownstreamError(HttpStatus.BAD_REQUEST, "instance", "/path"))
                    .expectError(DownstreamServiceException.class)
                    .verify();
        }

        @Test
        @DisplayName("503 错误应返回服务不可用消息")
        void shouldReturnServiceUnavailableMessageFor503() {
            StepVerifier.create(builder.buildDownstreamError(HttpStatus.SERVICE_UNAVAILABLE, "instance", "/path"))
                    .expectError(DownstreamServiceException.class)
                    .verify();
        }

        @Test
        @DisplayName("其他错误应返回通用消息")
        void shouldReturnGenericMessageForOtherErrors() {
            StepVerifier.create(builder.buildDownstreamError(HttpStatus.INTERNAL_SERVER_ERROR, "instance", "/path"))
                    .expectError(DownstreamServiceException.class)
                    .verify();
        }
    }

    @Nested
    @DisplayName("类型判断方法测试")
    class TypeCheckTests {
        @Test
        @DisplayName("isWebClientResponseException 应正确判断")
        void shouldIdentifyWebClientResponseException() {
            WebClientResponseException ex = new WebClientResponseException(404, "Not Found", null, null, null);
            assertTrue(builder.isWebClientResponseException(ex));
            assertFalse(builder.isWebClientResponseException(new RuntimeException()));
        }

        @Test
        @DisplayName("isDownstreamServiceException 应正确判断")
        void shouldIdentifyDownstreamServiceException() {
            DownstreamServiceException ex = new DownstreamServiceException("error", HttpStatus.BAD_GATEWAY);
            assertTrue(builder.isDownstreamServiceException(ex));
            assertFalse(builder.isDownstreamServiceException(new RuntimeException()));
        }

        @Test
        @DisplayName("isResponseStatusException 应正确判断")
        void shouldIdentifyResponseStatusException() {
            ResponseStatusException ex = new ResponseStatusException(HttpStatus.NOT_FOUND);
            assertTrue(builder.isResponseStatusException(ex));
            assertFalse(builder.isResponseStatusException(new RuntimeException()));
        }
    }
}
