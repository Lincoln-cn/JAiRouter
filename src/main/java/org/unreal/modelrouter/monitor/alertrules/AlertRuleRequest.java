package org.unreal.modelrouter.monitor.alertrules;

import java.math.BigDecimal;

/**
 * 告警规则创建/更新请求体（v3.13 主题 A1，issue #2163）。
 *
 * <p>所有字符串枚举字段都按 {@link AlertRuleValidator} 的归一规则解析
 * （去空白、转大写）。{@code enabled} 不在请求体中：新建默认停用，
 * 启停走专用 {@code /enable}、{@code /disable} 接口。{@code version} 仅 PUT 使用，
 * 用于乐观锁校验（缺失时由 JPA {@code @Version} 兜底）。</p>
 *
 * @param name            规则名（必填，≤128，唯一）
 * @param description     说明（可空，≤512）
 * @param metric          指标白名单枚举名（必填）
 * @param operator        比较操作符 GT/GTE/LT/LTE（必填）
 * @param threshold       阈值（必填）
 * @param windowSeconds   评估时间窗秒数；缺省 300，[60, 86400]
 * @param forSeconds      持续满足秒数；缺省 0，[0, 86400]
 * @param severity        严重度 INFO/WARNING/CRITICAL（必填）
 * @param scopeType       范围类型 GLOBAL/API_KEY/MODEL/PROVIDER/SERVICE_TYPE（必填）
 * @param scopeValue      范围值；GLOBAL 必须为空，其余必填且 ≤128
 * @param cooldownSeconds 重复提醒冷却秒数；缺省 0，[0, 86400]
 * @param currency        币种；仅 COST_AMOUNT 必填，其余必须为空
 * @param version         乐观锁版本号（PUT 可选）
 */
public record AlertRuleRequest(
        String name,
        String description,
        String metric,
        String operator,
        BigDecimal threshold,
        Integer windowSeconds,
        Integer forSeconds,
        String severity,
        String scopeType,
        String scopeValue,
        Integer cooldownSeconds,
        String currency,
        Long version) {
}
