package org.unreal.modelrouter.router.adapter;

/**
 * 上游以流式协议帧（而非 HTTP 状态码）回报的错误（#1844）.
 *
 * <p>例如 Anthropic 的 {@code event: error} / {@code {"type":"error"}} 或 Cohere 的
 * {@code stream-error} / {@code finish_reason: "ERROR"}。HTTP 状态码已经是 200，
 * 这类错误此前会被当成普通块放行、最终正常收尾（补 {@code [DONE]} / {@code message_stop}），
 * 客户端与监控都把半截响应当成成功。</p>
 *
 * <p>不在 {@link AdapterMetricsRecorder#classifyFailure} 的 4xx / 格式错误特判里，
 * 因此按实例侧失败计入调用结果（{@code INSTANCE_FAILURE}）。message 只写描述性文字，
 * <b>不得包含上游错误帧正文</b>（可能含 PII）。</p>
 */
public class UpstreamStreamErrorException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * @param message 仅描述性文字，不得包含上游响应体内容
     */
    public UpstreamStreamErrorException(final String message) {
        super(message);
    }
}
