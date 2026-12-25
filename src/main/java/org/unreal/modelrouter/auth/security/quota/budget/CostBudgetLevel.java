package org.unreal.modelrouter.auth.security.quota.budget;

/**
 * 成本预算状态级别。
 *
 * <p>{@link #WARNING} 与 {@link #EXCEEDED} 都是「已越过阈值」的可观测状态，不代表网关拒绝请求——
 * 3.11 的预算是软预算，只做告警与报表，不参与放行/拒绝决策。</p>
 */
public enum CostBudgetLevel {

    /** 低于 80%。 */
    OK,

    /** 80% ≤ 已用 < 100%。 */
    WARNING,

    /** 已用 ≥ 100%。 */
    EXCEEDED
}
