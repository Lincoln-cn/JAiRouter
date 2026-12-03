package org.unreal.modelrouter.monitor.tracing;

import io.micrometer.context.integration.Slf4jThreadLocalAccessor;
import org.slf4j.MDC;

import java.util.Map;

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

    /**
     * 已收尾请求的 MDC 值快照：命中即拒绝写回。
     *
     * <p>为什么需要它：自动上下文传播的 {@code Scope.close()} 会在<b>所有算子回调之后</b>
     * 把订阅时保存的 MDC（previousValues）原样写回。{@code RequestIdWebFilter} 在
     * {@code doFinally} 里清 MDC，清理成功后又被这个写回撤销，导致请求结束后
     * {@code MDC.get("traceId")} 仍是本次请求的值、线程复用时串号（#1392 修复引入的 CI 回归）。
     * 由于写回点在任何算子之外，链内挪不动清理的位置，只能在写回这一侧拒绝它。</p>
     *
     * <p><b>为什么按「值」而不是按「布尔开关」</b>：实测一次请求有<b>多次</b>写回（每层算子
     * wrapper 各有一次 {@code Scope.close()}），一次性挡不干净；而长开的布尔开关会在并发
     * 请求下误伤 —— 请求 B 的 {@code filter()} 一旦进来就清标记，A 的 close 又被放行。按值判断
     * 只拒绝「属于已收尾请求」的那次写回，不影响并发的其它请求。</p>
     *
     * <p>误判面：两个请求的 MDC 快照完全相同时（同一 traceId 的并发请求）会一起被拒，后果是
     * 该 trace 的日志丢 traceId，比「线程复用串号」轻得多。</p>
     */
    private static final java.util.Map<String, Boolean> ENDED_VALUES = new java.util.concurrent.ConcurrentHashMap<>();

    /** 记录上限：超过即整体清空重来，避免长期运行下无界增长. */
    private static final int ENDED_VALUES_MAX = 512;

    /**
     * 把 MDC 快照规范化成稳定的键序串，用作判等依据.
     *
     * <p>{@code Map.toString()} 的键序随实现与插入顺序而变，同一份内容可能给出不同串；先按
     * 键排序再串化，才能保证 {@link #markRequestEnded} 记的与 {@link #setValue} 收到的可比。</p>
     */
    private static String normalize(final Map<String, String> mdc) {
        return mdc == null ? null : new java.util.TreeMap<>(mdc).toString();
    }

    /** 无参构造：零个 key = 全局 MDC 模式. */
    public MdcThreadLocalAccessor() {
        super();
    }

    /**
     * 请求收尾后调用：记下本次 MDC 快照，之后的同值写回一律拒绝.
     *
     * <p>由 {@code RequestIdWebFilter} 在 {@code doFinally} 里调用，参数取
     * {@code MDC.getCopyOfContextMap()}，与 {@link #setValue(Map)} 收到的形状一致。</p>
     *
     * @param mdcSnapshot 收尾时刻的 MDC 快照，可为 {@code null}
     */
    public static void markRequestEnded(final java.util.Map<String, String> mdcSnapshot) {
        final String normalized = normalize(mdcSnapshot);
        if (normalized == null) {
            return;
        }
        if (ENDED_VALUES.size() >= ENDED_VALUES_MAX) {
            ENDED_VALUES.clear();
        }
        ENDED_VALUES.put(normalized, Boolean.TRUE);
    }

    @Override
    public void setValue(final Map<String, String> value) {
        if (value != null && ENDED_VALUES.containsKey(normalize(value))) {
            // 属于已收尾请求的写回：保持线程当前状态不动（调用方已在 doFinally 清过 traceId）。
            // 不用 MDC.clear()，以免连带清掉同线程上其他合法的 MDC 键。
            return;
        }
        super.setValue(value);
    }
}
