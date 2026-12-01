package org.unreal.modelrouter.common.dto;

import java.util.ArrayList;
import java.util.List;

/**
 * 批量令牌撤销结果摘要（issue #1297）。
 *
 * <p>批量撤销必须真正等待每个令牌撤销完成，并把逐条结果聚合成可被调用方感知的摘要：
 * {@code total} 为实际尝试撤销的令牌数（{@code null}/空白令牌被跳过、不计入），
 * {@code succeeded + failed == total}；{@code failures} 为逐条失败留痕
 * （issue #1279：单个令牌撤销失败不得被日志吞掉，聚合结果里必须看得见），
 * 每条形如 {@code "令牌#3: <错误消息>"}，不含令牌原文。</p>
 */
public final class BatchRevokeResult {
    private int total;
    private int succeeded;
    private int failed;
    private List<String> failures;

    public BatchRevokeResult() {
    }

    /**
     * 空摘要（未尝试撤销任何令牌）。
     */
    public static BatchRevokeResult empty() {
        BatchRevokeResult result = new BatchRevokeResult();
        result.setTotal(0);
        result.setSucceeded(0);
        result.setFailed(0);
        result.setFailures(new ArrayList<>());
        return result;
    }

    /**
     * 单个令牌撤销成功的单条结果。
     */
    public static BatchRevokeResult singleSuccess() {
        BatchRevokeResult result = new BatchRevokeResult();
        result.setTotal(1);
        result.setSucceeded(1);
        result.setFailed(0);
        result.setFailures(new ArrayList<>());
        return result;
    }

    /**
     * 单个令牌撤销失败的单条结果（failureDetail 为失败留痕）。
     */
    public static BatchRevokeResult singleFailure(final String failureDetail) {
        BatchRevokeResult result = new BatchRevokeResult();
        result.setTotal(1);
        result.setSucceeded(0);
        result.setFailed(1);
        result.setFailures(new ArrayList<>(List.of(failureDetail)));
        return result;
    }

    /**
     * 全部令牌均未尝试成功（如管理服务未启用），逐条留痕 failureDetail。
     */
    public static BatchRevokeResult allFailed(final int total, final String failureDetail) {
        BatchRevokeResult result = new BatchRevokeResult();
        result.setTotal(total);
        result.setSucceeded(0);
        result.setFailed(total);
        result.setFailures(new ArrayList<>());
        for (int i = 1; i <= total; i++) {
            result.failures.add("令牌#" + i + ": " + failureDetail);
        }
        return result;
    }

    /**
     * 把逐条单条结果聚合成批量摘要（succeeded + failed == total）。
     */
    public static BatchRevokeResult aggregate(final List<BatchRevokeResult> attempts) {
        BatchRevokeResult result = empty();
        for (BatchRevokeResult attempt : attempts) {
            result.total += attempt.total;
            result.succeeded += attempt.succeeded;
            result.failed += attempt.failed;
            if (attempt.failures != null) {
                result.failures.addAll(attempt.failures);
            }
        }
        return result;
    }

    public int getTotal() {
        return this.total;
    }

    public void setTotal(final int total) {
        this.total = total;
    }

    public int getSucceeded() {
        return this.succeeded;
    }

    public void setSucceeded(final int succeeded) {
        this.succeeded = succeeded;
    }

    public int getFailed() {
        return this.failed;
    }

    public void setFailed(final int failed) {
        this.failed = failed;
    }

    public List<String> getFailures() {
        return this.failures;
    }

    public void setFailures(final List<String> failures) {
        this.failures = failures;
    }

    public String toString() {
        return "BatchRevokeResult(total=" + this.getTotal() + ", succeeded=" + this.getSucceeded()
                + ", failed=" + this.getFailed() + ", failures=" + this.getFailures() + ")";
    }
}
