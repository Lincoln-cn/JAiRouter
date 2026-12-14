package org.unreal.modelrouter.router.circuitbreaker;

public interface CircuitBreaker {
    enum State {
        CLOSED,     // 正常状态
        OPEN,       // 熔断开启状态
        HALF_OPEN   // 半开状态
    }

    boolean canExecute();  // 检查是否允许执行请求

    /**
     * #1850: 只读可用性判据——供候选过滤与诊断使用，<b>不得占用 HALF_OPEN 探针名额、不得改变状态</b>。
     *
     * <p>与 {@link #canExecute()} 分离：过滤/诊断路径可反复调用，真正准备执行请求前才调用
     * {@code canExecute()} 获取一次探针名额。</p>
     *
     * <p>默认实现保守地只在非 OPEN 时返回 true；有超时语义的实现（如
     * {@link LockFreeCircuitBreaker}）应覆写为「OPEN 达 timeout 亦可探测」。</p>
     */
    default boolean isAvailable() {
        return getState() != State.OPEN;
    }

    void onSuccess();      // 记录成功
    void onFailure();      // 记录失败

    /**
     * 记录失败（带失败详情，issue #1010）。
     *
     * <p>默认委托 {@link #onFailure()}：实现类可覆写以保存
     * {@code reason}（如 CONNECT_FAILED）与 {@code exceptionClass}（异常类名），
     * 供 503 响应体 / 管理端点 / 复位响应回显真实失败原因。</p>
     *
     * @param reason        失败原因标识（可空）
     * @param exceptionClass 异常类名（可空）
     * @since v3.8.0
     */
    default void onFailure(final String reason, final String exceptionClass) {
        onFailure();
    }

    State getState();      // 获取当前状态
}
