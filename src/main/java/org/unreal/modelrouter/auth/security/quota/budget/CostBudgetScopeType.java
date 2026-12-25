package org.unreal.modelrouter.auth.security.quota.budget;

/**
 * 成本预算的归属范围（v3.11 主题 B）。
 *
 * <p>3.11 只有两个档位：{@link #GLOBAL} 全局（所有 API Key 合计）与
 * {@link #API_KEY} 单个 API Key。租户维度与现有配额账本的租户语义尚未打通，不在此版本贸然引入。</p>
 */
public enum CostBudgetScopeType {

    /** 全局：不区分调用方。 */
    GLOBAL,

    /** 单个 API Key。 */
    API_KEY
}
