package org.unreal.modelrouter.common.exceptionhandler;

import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.common.controller.response.RouterResponse; // 确保引入您项目中的Response类
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.common.exception.ClientErrors;
import org.unreal.modelrouter.common.exception.InvalidChatRequestException;
import org.unreal.modelrouter.router.vision.VisionPayloadRedactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 控制台面（{@code /api/**}）控制器异常处理器.
 *
 * <p>v3.1 PR-4d：本 advice 对<b>所有</b>路径生效，且在 WebFlux 中先于
 * {@link ReactiveGlobalExceptionHandler} 拿到注解控制器内抛出的异常（advice 由
 * {@code RequestMappingHandlerAdapter.handleError} 解析，早于 {@code WebExceptionHandler} 链）。
 * 因此 {@code /v1/**}（OpenAI SDK / Claude Code 直连面）的错误体必须在此一并分形状输出：
 * {@code /v1/messages}（Anthropic 面）→ {@code {"type":"error","error":{"type","message"}}}；
 * 其余 {@code /v1/**} → {@code {"error":{"message","type","code"}}}；映射见 {@link V1ErrorBodyMapper}。
 * 状态码与日志语义不变，{@code /api/**} 及其它路径仍返回 {@link RouterResponse}。</p>
 */
@RestControllerAdvice
public class GlobalControllerExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(GlobalControllerExceptionHandler.class);

    /**
     * 处理 V1 视觉入口的请求校验异常（可由请求体解码直接上抛）.
     *
     * <p>异常消息本身只含安全的字段/类型说明，业务路径不打印异常堆栈，也不重新拼接
     * Jackson 的原始解析详情，避免复现 data URL / 带签名 URL。</p>
     *
     * @param ex       聊天请求校验异常
     * @param exchange 当前交换对象（仅用于决定错误体形状）
     * @return 400 安全错误体
     */
    @ExceptionHandler(InvalidChatRequestException.class)
    public ResponseEntity<?> handleInvalidChatRequestException(final InvalidChatRequestException ex,
                                                               final ServerWebExchange exchange) {
        final String clientMessage = ClientErrors.message(ex, null);
        logger.warn("通过 @RestControllerAdvice 捕获到无效的聊天请求: status=400, reason={}, exceptionType={}",
                ex.getMessage(), ex.getClass().getName());
        final ResponseEntity<?> clientResponse = V1ErrorBodyMapper.toClientErrorResponse(
                exchange, HttpStatus.BAD_REQUEST.value(), clientMessage,
                String.valueOf(HttpStatus.BAD_REQUEST.value()));
        if (clientResponse != null) {
            return clientResponse;
        }
        return new ResponseEntity<>(RouterResponse.error(clientMessage,
                String.valueOf(HttpStatus.BAD_REQUEST.value())), HttpStatus.BAD_REQUEST);
    }

    /**
     * 处理响应状态异常.
     *
     * @param ex       状态异常（含 {@code ServerWebInputException} 等子类）
     * @param exchange 当前交换对象（仅用于取请求路径，决定错误体形状）
     * @return {@code /v1/**}：客户端协议形状错误体（状态码原样）；其余路径：{@link RouterResponse}
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<?> handleResponseStatusException(final ResponseStatusException ex,
                                                           final ServerWebExchange exchange) {
        final InvalidChatRequestException invalidChatRequest = InvalidChatRequestException.findInCauseChain(ex);
        if (invalidChatRequest != null) {
            // WebFlux 请求体解码会把反序列化器抛出的安全校验语包进 ServerWebInputException；
            // 仅提升白名单类型，避免通用解析措辞暴露原始 JSON。
            return handleInvalidChatRequestException(invalidChatRequest, exchange);
        }

        final String rawReason = ex.getReason();
        final String safeReason = VisionPayloadRedactor.redactSensitiveText(rawReason);
        // #1263：4xx 是客户端用法问题，按 ERROR 记会把运维告警阈值抬爆；
        // 5xx 才是服务端故障，保持 ERROR。口径与 SecurityExceptionHandler 一致。
        if (ex.getStatusCode().is4xxClientError()) {
            logger.warn("通过 @RestControllerAdvice 捕获到响应状态异常: status={}, reason={}",
                    ex.getStatusCode(), safeReason);
        } else if (safeReason != null && !safeReason.equals(rawReason)) {
            // V5a：reason 被脱敏时不能再把带原文的异常堆栈写进日志。
            logger.error("通过 @RestControllerAdvice 捕获到响应状态异常: status={}, reason={}, exceptionType={}",
                    ex.getStatusCode(), safeReason, ex.getClass().getName());
        } else {
            logger.error("通过 @RestControllerAdvice 捕获到响应状态异常: status={}, reason={}",
                    ex.getStatusCode(), safeReason, ex);
        }

        final String safeMessage = VisionPayloadRedactor.redactSensitiveText(
                ClientErrors.message(ex, "请求处理失败"));
        RouterResponse<Void> errorResponse = RouterResponse.error(
                // #1197：只保留 status 异常自己的 reason，不再整体拼接 getMessage()
                safeMessage,
                String.valueOf(ex.getStatusCode().value())
        );

        final ResponseEntity<?> clientResponse = V1ErrorBodyMapper.toClientErrorResponse(
                exchange, ex.getStatusCode().value(),
                errorResponse.getMessage(), errorResponse.getErrorCode());
        if (clientResponse != null) {
            return clientResponse;
        }

        return new ResponseEntity<>(errorResponse, ex.getStatusCode());
    }

    /**
     * 处理业务异常（issue #94）.
     *
     * <p>控制器此前把失败写成 {@code Mono.just(RouterResponse.error(msg, code))}，导致状态码恒为 200、
     * 全局处理器失效。迁移为 {@code Mono.error(ApiException.of(code, msg))} 后由此处统一处理：
     * <b>响应体与旧行为完全一致</b>（{@code RouterResponse} 的 {@code message}/{@code errorCode} 原样保留，
     * 不加任何前缀），仅把 HTTP 状态码修正为错误码对应的语义（见 {@link ApiException#resolveStatus}）。</p>
     *
     * @param ex       业务异常
     * @param exchange 当前交换对象（仅用于取请求路径，决定 {@code /v1/**} 的错误体形状）
     * @return 带正确状态码的响应
     */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<?> handleApiException(final ApiException ex,
                                                final ServerWebExchange exchange) {

        logger.warn("通过 @RestControllerAdvice 捕获到业务异常: code={}, status={}, message={}",
                ex.getErrorCode(), ex.getStatus().value(), ex.getMessage());

        final ResponseEntity<?> clientResponse = V1ErrorBodyMapper.toClientErrorResponse(
                exchange, ex.getStatus().value(), ex.getMessage(), ex.getErrorCode());
        if (clientResponse != null) {
            return clientResponse;
        }

        return new ResponseEntity<>(
                RouterResponse.error(ex.getMessage(), ex.getErrorCode()), ex.getStatus());
    }
}
