package org.unreal.modelrouter.router.rule;

/**
 * 本请求「规则求值已做过」的传递暂存（issue #1285）。
 *
 * <p>问题:规则引擎求值点在 {@code ModelServiceRegistry.selectInstance} 内部，而响应缓存命中
 * 早于 {@code selectInstance} 直接返回 ⇒ 命中缓存的请求完全绕过规则引擎（限流 / 目标重写）。
 * 修法:入口在读缓存<b>之前</b>先求值一次规则（访问控制先于缓存生效）。为避免 {@code selectInstance}
 * 内部再求值一次造成规则命中统计双计、限流令牌双扣，把已求值的决策暂存在本 Holder，
 * {@code selectInstance} 复用。</p>
 *
 * <p><b>为什么用线程上下文而不是把 {@code RuleDecision} 作为参数传进 {@code selectInstance}:</b>
 * 后者更类型安全，但 {@code selectInstance} 的既有签名有 3 处生产调用（{@code ServiceRequestHandler}
 * / {@code BaseAdapter} 失败重选 / {@code InstanceSelector}）与 20 余处测试 stub/verify 依赖，
 * 传参要全改且容易误伤;本 Holder 与既有 {@code ServiceRateLimitHolder} / {@code SelectedInstanceHolder}
 * / {@code AffinityContextHolder} 同构——同一个同步段线程内 set → selectInstance → finally clear，
 * 生命周期完全对齐（{@code ServiceRequestHandler} 的同步段在订阅时执行，{@code selectInstance}
 * 在 finally 之前同线程发生。</p>
 *
 * <p><b>#1849 更新:</b>{@code BaseAdapter} 的失败重选发生在订阅后的异步段，此时 Holder 已 clear；
 * 重选改走显式携带请求级上下文的 {@code selectInstance(..., preservedEvaluation, preservedAffinity)}
 * 重载，传入请求进入时捕获的决策快照，不再依赖线程上下文或走内部重复求值。</p>
 *
 * <p><b>状态语义:</b>{@code null} = 本次请求尚未求值（调用方须自行求值）;
 * 非 {@code null} = 已求值，其 {@code decision()} 可能为 {@code null}（已求值但无规则命中）。
 * 「已求值但无命中」与「未求值」必须区分，否则无规则命中的请求会在 {@code selectInstance}
 * 里重复求值、破坏与修复前完全一致的调用次数。</p>
 *
 * <p><b>生命周期纪律（#689 教训）:</b>求值点与复用点之间存在抛 429 等早退路径，
 * clear 必须放在覆盖所有早退的 finally 里，不能放在正常路径末尾。</p>
 */
public final class RuleDecisionHolder {

    /** 已求值结果包装;持有 {@code null} 决策表示「已求值、无规则命中」。 */
    public record Evaluated(RuleDecision decision) {
    }

    private static final ThreadLocal<Evaluated> HOLDER = new ThreadLocal<>();

    private RuleDecisionHolder() {
    }

    /**
     * 记录「本请求规则求值已完成」（决策可为 {@code null}，表示无规则命中）。
     */
    public static void setEvaluated(final RuleDecision decision) {
        HOLDER.set(new Evaluated(decision));
    }

    /**
     * 读取已求值结果。
     *
     * @return {@code null} 表示尚未求值;非 {@code null} 时其 {@code decision()} 可能为 {@code null}
     */
    public static Evaluated current() {
        return HOLDER.get();
    }

    /** 清理（必须在覆盖所有早退路径的 finally 中调用）。 */
    public static void clear() {
        HOLDER.remove();
    }
}
