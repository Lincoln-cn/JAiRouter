package org.unreal.modelrouter.monitor.tracing;

import io.micrometer.context.integration.Slf4jThreadLocalAccessor;

/**
 * 让 SLF4J MDC 进入 Micrometer Context Registry（issue #1392）。
 *
 * <p>context-propagation 自带 {@link Slf4jThreadLocalAccessor}，但它的构造是
 * {@code String...} varargs（字节码签名 {@code (String[])})，而 {@code ServiceLoader} 只能实例化
 * <b>无参构造</b>的类 —— 所以库里<b>没有</b>给它写 {@code META-INF/services} 声明（已核对
 * context-propagation 1.2.1 jar 的内容）。结果是：光加依赖 MDC 并不会被
 * {@code contextCapture()} 捕获，{@code %X{traceId:-}} 在异步线程仍显示 {@code -}。</p>
 *
 * <p>本类补一个无参构造的壳，让它走 ServiceLoader 自动注册；委托给零参的
 * {@code new Slf4jThreadLocalAccessor()}，即「接管<b>整个</b> MDC」
 * （{@code GlobalMdcThreadLocalAccessor}），而不是选择性接管几个键。</p>
 *
 * <p><b>不会重复接管 MDC</b>：本仓不引 {@code micrometer-tracing} / {@code micrometer-observation}
 * （已核对 {@code pom.xml}），classpath 上没有任何其他 {@code ThreadLocalAccessor} 声明；
 * 且 {@code ContextRegistry.registerThreadLocalAccessor} 按 {@code key()}（{@code "cp.slf4j"}）
 * 去重，同 key 后注册的替换先注册的 —— 与其他库共用同一个 delegate 实现时替换是等价的。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.2
 */
public class MdcThreadLocalAccessor extends Slf4jThreadLocalAccessor {

    /** 无参构造：零个 key = 全局 MDC 模式. */
    public MdcThreadLocalAccessor() {
        super();
    }
}
