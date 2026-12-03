package org.unreal.modelrouter.monitor.tracing;

import io.micrometer.context.ThreadLocalAccessor;

/**
 * 把 {@link TracingContextHolder} 的 ThreadLocal 接进 Micrometer Context Registry（issue #1392）。
 *
 * <p>背景：{@code TracingContextHolder} 用普通 {@link ThreadLocal} 存追踪上下文，WebFlux 的
 * {@code publishOn}/{@code subscribeOn}（审计落库走 {@code Schedulers.boundedElastic()}）会让它
 * 在业务线程里读到 {@code null}，于是 {@code config_change_audit_log.trace_id} 恒空。Reactor 的
 * 自动上下文传播（{@code Hooks.enableAutomaticContextPropagation()}）只对「已在
 * {@code ContextRegistry} 注册过 accessor 的 ThreadLocal」做捕获-恢复，本类就是那条注册。</p>
 *
 * <p>注册方式 = {@code META-INF/services/io.micrometer.context.ThreadLocalAccessor}
 * （ServiceLoader 自动装载），与 context-propagation 库自带的 {@code MdcThreadLocalAccessor}
 * 是<b>合并</b>关系而非覆盖 —— 两者各管各的 ThreadLocal，互不重复接管 MDC。</p>
 *
 * <p><b>reset() 只摘 ThreadLocal，不动 {@link TracingContext} 对象本身</b>：自动传播会在每个
 * 算子边界调用 {@code reset()}，若改用 {@link TracingContextHolder#clearCurrentContext()}
 * （它会 {@code context.clear()}），共享的上下文对象会被清空，殃及其他持有者（同一请求在多个
 * 并行分支上跑时尤其明显）。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.2
 */
public class TracingContextThreadLocalAccessor implements ThreadLocalAccessor<TracingContext> {

    /** Reactor Context 中的键名，与 {@code ReactiveTracingContextHolder} 的键区分开. */
    public static final String KEY = "tracingContext";

    @Override
    public TracingContext getValue() {
        return TracingContextHolder.getCurrentContext();
    }

    @Override
    public void setValue(final TracingContext value) {
        TracingContextHolder.setCurrentContext(value);
    }

    @Override
    public void reset() {
        TracingContextHolder.setCurrentContext(null);
    }

    @Override
    public String key() {
        return KEY;
    }
}
