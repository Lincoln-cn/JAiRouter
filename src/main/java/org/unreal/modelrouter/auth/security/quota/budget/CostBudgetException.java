package org.unreal.modelrouter.auth.security.quota.budget;

import org.springframework.http.HttpStatus;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;

/**
 * 成本预算业务异常：继承 {@link ApiException}，由中央异常处理器按自带错误码与状态码输出
 * RouterResponse（{@code INVALID_REQUEST}→400、{@code NOT_FOUND}→404、{@code CONFLICT_STATE}→409）。
 *
 * <p>消息是面向调用方的业务校验语，不承载框架异常原文。</p>
 */
public class CostBudgetException extends ApiException {

    public enum Kind {
        VALIDATION,
        NOT_FOUND,
        CONFLICT
    }

    private final Kind kind;

    public CostBudgetException(final Kind kind, final String message) {
        super(errorCodeOf(kind), message, statusOf(kind));
        this.kind = kind;
    }

    public Kind getKind() {
        return kind;
    }

    private static String errorCodeOf(final Kind kind) {
        return switch (kind) {
            case VALIDATION -> ErrorCode.INVALID_REQUEST.code();
            case NOT_FOUND -> ErrorCode.NOT_FOUND.code();
            case CONFLICT -> ErrorCode.CONFLICT_STATE.code();
        };
    }

    private static HttpStatus statusOf(final Kind kind) {
        return switch (kind) {
            case VALIDATION -> HttpStatus.BAD_REQUEST;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
        };
    }

    public static CostBudgetException validation(final String message) {
        return new CostBudgetException(Kind.VALIDATION, message);
    }

    public static CostBudgetException notFound(final Long id) {
        return new CostBudgetException(Kind.NOT_FOUND, "Cost budget not found: " + id);
    }

    public static CostBudgetException conflict(final String message) {
        return new CostBudgetException(Kind.CONFLICT, message);
    }
}
