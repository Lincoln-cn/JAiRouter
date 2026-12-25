package org.unreal.modelrouter.auth.security.quota.budget;

/**
 * 成本预算的统计周期：按服务器默认时区的自然日 / 自然月。
 */
public enum CostBudgetPeriod {

    /** 自然日：当天 00:00 至次日 00:00（左闭右开）。 */
    DAILY,

    /** 自然月：当月 1 日 00:00 至下月 1 日 00:00（左闭右开）。 */
    MONTHLY
}
