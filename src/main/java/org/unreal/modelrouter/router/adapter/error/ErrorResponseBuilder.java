package org.unreal.modelrouter.router.adapter.error;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.common.exception.DownstreamServiceException;
import org.unreal.modelrouter.common.exception.MultipartPayloadTooLargeException;
import reactor.core.publisher.Mono;

/**
 * 错误响应构建器
 *
 * 负责将各种异常类型统一转换为 ResponseStatusException 并封装为 Mono.error()。
 *
 * 设计原则:
 * - 单一职责：专注于错误响应构建，不涉及分类或重试逻辑
 * - 与 AdapterErrorHandler 协作：AdapterErrorHandler 负责分类，本组件负责构建
 *
 * @author JAiRouter Team
 * @since v2.28.0
 */
@Component
public final class ErrorResponseBuilder {

    private static final Logger logger = LoggerFactory.getLogger(ErrorResponseBuilder.class);

    // ============ 核心方法 ============

    /**
     * 构建错误响应 (统一入口)
     *
     * 自动识别异常类型并转换为适当的 ResponseStatusException。
     *
     * @param throwable 异常对象
     * @return Mono.error() 封装的 ResponseStatusException
     */
    public Mono<ResponseStatusException> buildErrorResponse(final Throwable throwable) {
        if (throwable == null) {
            return Mono.error(new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "未知错误"));
        }

        ResponseStatusException responseEx = convertToResponseStatusException(throwable);
        logError(responseEx, throwable);
        return Mono.error(responseEx);
    }

    /**
     * 构建带自定义消息的错误响应
     *
     * @param throwable 异常对象
     * @param customMessage 自定义错误消息
     * @return Mono.error() 封装的 ResponseStatusException
     */
    public Mono<ResponseStatusException> buildErrorResponse(
            final Throwable throwable, final String customMessage) {
        if (throwable == null) {
            return Mono.error(new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, customMessage));
        }

        HttpStatus status = extractHttpStatus(throwable);
        ResponseStatusException responseEx = new ResponseStatusException(
                status, customMessage, throwable);
        logError(responseEx, throwable);
        return Mono.error(responseEx);
    }

    /**
     * 构建基于 HTTP 状态码的错误响应
     *
     * @param statusCode HTTP 状态码
     * @param message 错误消息
     * @return Mono.error() 封装的 ResponseStatusException
     */
    public Mono<ResponseStatusException> buildErrorResponse(
            final HttpStatus statusCode, final String message) {
        ResponseStatusException responseEx = new ResponseStatusException(statusCode, message);
        logger.error("错误响应构建: status={}, message={}", statusCode, message);
        return Mono.error(responseEx);
    }

    /**
     * 构建下游服务 4xx/5xx 错误响应
     *
     * @param statusCode HTTP 状态码
     * @param instanceName 实例名称（用于日志）
     * @param path 请求路径（用于日志）
     * @return Mono.error() 封装的 DownstreamServiceException
     */
    public Mono<DownstreamServiceException> buildDownstreamError(
            final HttpStatus statusCode, final String instanceName, final String path) {

        String errorMessage = getDownstreamErrorMessage(statusCode);
        logger.error("下游服务错误 ({}): instance={}, path={}", statusCode.value(), instanceName, path);

        return Mono.error(new DownstreamServiceException(errorMessage, statusCode));
    }

    // ============ 异常类型判断方法 ============

    /**
     * 判断是否为 WebClient 响应异常
     */
    public boolean isWebClientResponseException(final Throwable throwable) {
        return throwable instanceof WebClientResponseException;
    }

    /**
     * 判断是否为下游服务异常
     */
    public boolean isDownstreamServiceException(final Throwable throwable) {
        return throwable instanceof DownstreamServiceException;
    }

    /**
     * 判断是否为响应状态异常
     */
    public boolean isResponseStatusException(final Throwable throwable) {
        return throwable instanceof ResponseStatusException;
    }

    // ============ 类型转换方法 ============

    /**
     * 将异常转换为 ResponseStatusException
     *
     * 处理以下类型:
     * - WebClientResponseException: 保持原始状态码和消息
     * - DownstreamServiceException: 保持原始状态码和消息
     * - ResponseStatusException: 直接返回
     * - 其他: 转换为 500 INTERNAL_SERVER_ERROR
     */
    private ResponseStatusException convertToResponseStatusException(final Throwable throwable) {
        final MultipartPayloadTooLargeException tooLarge = findCause(throwable, MultipartPayloadTooLargeException.class);
        if (tooLarge != null) {
            // #862：上传超限在写请求体阶段抛出，WebClient 会把它包成 WebClientRequestException，
            // 必须沿 cause 链识别，否则客户端会拿到 500 + 一段内部异常文本。
            return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, tooLarge.getMessage(), throwable);
        }

        if (throwable instanceof WebClientResponseException) {
            WebClientResponseException webEx = (WebClientResponseException) throwable;
            return new ResponseStatusException(
                    webEx.getStatusCode(), webEx.getMessage(), webEx);
        }

        if (throwable instanceof DownstreamServiceException) {
            DownstreamServiceException downEx = (DownstreamServiceException) throwable;
            return new ResponseStatusException(
                    downEx.getStatusCode(), downEx.getMessage(), downEx);
        }

        if (throwable instanceof ResponseStatusException) {
            return (ResponseStatusException) throwable;
        }

        // #924：上游超时与连接失败各有明确语义，不再落进兜底 500
        if (isUpstreamTimeout(throwable)) {
            return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, UPSTREAM_TIMEOUT_MESSAGE, throwable);
        }

        final WebClientRequestException requestError = findCause(throwable, WebClientRequestException.class);
        if (requestError != null) {
            return new ResponseStatusException(HttpStatus.BAD_GATEWAY, UPSTREAM_CONNECT_MESSAGE, throwable);
        }

        // #1352：未分类异常的兜底只给固定文案 —— 原始异常消息（NPE 的 helpful message
        // 含参数名 / 类名 / 方法名 / 行号）只进日志，不得经 reason 下发到客户端
        logger.error("未分类异常，返回通用系统错误: {}", throwable.getMessage(), throwable);
        return new ResponseStatusException(
                HttpStatus.INTERNAL_SERVER_ERROR, "系统异常，请稍后重试", throwable);
    }

    /**
     * 上游超时 / 连接失败的两句客户端文案（#924）.
     *
     * <p>此前这两类传输层异常落到兜底分支，客户端拿到 500 与 Netty 原文
     * （如 {@code Connection prematurely closed BEFORE response}）；网关无法区分
     * 「上游超时」（504）、「上游连不上」（502）与「网关自身出错」（500），
     * OpenAI SDK 之类的重试中间件也会把 500 当成网关 bug。</p>
     */
    private static final String UPSTREAM_TIMEOUT_MESSAGE = "下游服务响应超时";
    private static final String UPSTREAM_CONNECT_MESSAGE = "下游服务连接失败";

    /**
     * 是否为上游超时（整体超时或传输层读超时）.
     *
     * <p>同时认 JDK 的 {@link java.util.concurrent.TimeoutException} 与 Reactor Netty 的
     * {@code io.netty.handler.timeout.TimeoutException}（{@code ReadTimeoutException} 属于后者）。</p>
     *
     * @param throwable 异常
     * @return 命中返回 {@code true}
     */
    private static boolean isUpstreamTimeout(final Throwable throwable) {
        return findCause(throwable, java.util.concurrent.TimeoutException.class) != null
                || findCause(throwable, io.netty.handler.timeout.TimeoutException.class) != null;
    }

    /**
     * 沿 cause 链查找指定类型的异常（含自身）.
     *
     * @param throwable 异常
     * @param type      目标类型
     * @param <T>       目标类型
     * @return 命中的异常，未命中返回 {@code null}
     */
    private static <T extends Throwable> T findCause(final Throwable throwable, final Class<T> type) {
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth < 8) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    /**
     * 从异常中提取 HTTP 状态码
     */
    private HttpStatus extractHttpStatus(final Throwable throwable) {
        if (findCause(throwable, MultipartPayloadTooLargeException.class) != null) {
            return HttpStatus.CONTENT_TOO_LARGE;
        }
        if (throwable instanceof WebClientResponseException) {
            HttpStatusCode statusCode = ((WebClientResponseException) throwable).getStatusCode();
            return HttpStatus.valueOf(statusCode.value());
        }
        if (throwable instanceof DownstreamServiceException) {
            return ((DownstreamServiceException) throwable).getStatusCode();
        }
        if (throwable instanceof ResponseStatusException) {
            HttpStatusCode statusCode = ((ResponseStatusException) throwable).getStatusCode();
            return HttpStatus.valueOf(statusCode.value());
        }
        // #924：与 convertToResponseStatusException 保持一致，避免「错误体 504、指标记 500」
        if (isUpstreamTimeout(throwable)) {
            return HttpStatus.GATEWAY_TIMEOUT;
        }
        if (findCause(throwable, WebClientRequestException.class) != null) {
            return HttpStatus.BAD_GATEWAY;
        }
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }

    /**
     * 获取下游服务错误消息
     */
    private String getDownstreamErrorMessage(final HttpStatus statusCode) {
        switch (statusCode.value()) {
            case 401:
                return "下游服务认证失败，请检查下游服务的认证配置";
            case 400:
                return "下游服务请求参数错误，请检查请求内容";
            case 503:
                return "下游服务暂时不可用，请稍后重试";
            default:
                return "下游服务异常";
        }
    }

    // ============ 日志记录方法 ============

    /**
     * 记录错误日志
     */
    private void logError(final ResponseStatusException responseEx, final Throwable originalEx) {
        String exceptionType = originalEx.getClass().getSimpleName();
        logger.error("{} 处理失败: {}", exceptionType, responseEx.getMessage(), responseEx);
    }
}