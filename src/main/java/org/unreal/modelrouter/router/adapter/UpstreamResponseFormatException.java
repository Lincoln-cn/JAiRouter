package org.unreal.modelrouter.router.adapter;

import org.unreal.modelrouter.common.constants.ErrorCode;

/**
 * 上游响应体不可解析（HTTP 200 但正文不是 JSON，如 WAF 拦截页 / 网关错误页）。
 *
 * <p>issue #1435：这类失败<b>不是</b>实例故障 —— 实例存活并返回了 200，是「响应格式」问题。
 * 修复前它被当作普通 5xx 处理（{@code ResponseStatusException(500)}）：
 * 换实例最多重试 {@code maxRetries}（chat 2 次）后，仍以 {@code INSTANCE_FAILURE}
 * 计入实例熔断（5 次 / 60 秒），全局配置错误会把健康实例逐个打进熔断。</p>
 *
 * <ul>
 *   <li>对外语义 = 502 + {@code UPSTREAM_RESPONSE_INVALID}（由
 *       {@code ReactiveGlobalExceptionHandler} 显式分派渲染）；</li>
 *   <li>最多换实例重试 1 次（{@code RetryPolicy#canRetry} 特例）；</li>
 *   <li>不计入实例熔断（{@code AdapterMetricsRecorder.CallOutcome#UPSTREAM_FORMAT_ERROR}），
 *       走独立指标 {@code jairouter_upstream_format_errors_total}。</li>
 * </ul>
 *
 * <p>⚠️ message 只写描述，<b>不得把上游响应体内容写进 message</b>（#1352 口径：错误体
 * 可能回给调用方，上游错误页 / 纯文本里可能有 PII）；正文摘要仅进日志
 * （见 {@code NonStreamingRequestProcessor#logUnparseableResponseBody}，#725）。</p>
 *
 * @author JAiRouter Team
 * @since v3.5.0
 */
public class UpstreamResponseFormatException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String errorCode = ErrorCode.UPSTREAM_RESPONSE_INVALID.code();

    /**
     * @param message 仅描述性文字，不得包含上游响应体内容
     */
    public UpstreamResponseFormatException(final String message) {
        super(message);
    }

    /**
     * @param message 仅描述性文字，不得包含上游响应体内容
     * @param cause   原始解析异常（如 {@code JacksonException}）
     */
    public UpstreamResponseFormatException(final String message, final Throwable cause) {
        super(message, cause);
    }

    /** 该异常对应的对外错误码（{@code UPSTREAM_RESPONSE_INVALID}） */
    public String getErrorCode() {
        return errorCode;
    }
}
