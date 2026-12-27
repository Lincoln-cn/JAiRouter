package org.unreal.modelrouter.common.exception;

/**
 * Chat 请求体校验失败，{@link #getMessage()} 仅包含可安全展示给客户端的说明。
 *
 * <p>由入口反序列化器抛出；Jackson / Spring 的包装异常会通过 cause 链保留本异常，
 * 控制器异常处理器仅对白名单类型提升其安全文案，其余输入解析错误继续沿用既有语义。</p>
 *
 * <p>继承 {@link ClientFacingException} 显式声明消息可外显；响应处理器通过
 * {@link ClientErrors#message(Throwable, String)} 读取该消息，不直接拼接异常原文。</p>
 */
public final class InvalidChatRequestException extends ClientFacingException {

    private static final long serialVersionUID = 1L;

    /**
     * 创建可安全展示的请求校验异常.
     *
     * @param message 不含原始图片 URL/base64 的校验说明
     */
    public InvalidChatRequestException(final String message) {
        super(message);
    }
}
