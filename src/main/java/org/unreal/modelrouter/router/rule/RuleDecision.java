package org.unreal.modelrouter.router.rule;

import org.unreal.modelrouter.router.rule.model.RuleDefinition;

import java.util.Map;

/**
 * 规则求值决策结果
 * 命中规则后携带动作目标;无命中时返回 null
 */
public final class RuleDecision {

    private final RuleDefinition rule;

    public RuleDecision(final RuleDefinition rule) {
        this.rule = rule;
    }

    public RuleDefinition getRule() {
        return rule;
    }

    /** 动作目标:重写模型名 */
    public String getTargetModelName() {
        return rule.getAction() != null && rule.getAction().getType() == RuleDefinition.ActionType.TARGET_MODEL
                ? rule.getAction().getModelName() : null;
    }

    /** 动作目标:锁定实例 */
    public String getTargetInstanceId() {
        return rule.getAction() != null && rule.getAction().getType() == RuleDefinition.ActionType.TARGET_INSTANCE
                ? rule.getAction().getInstanceId() : null;
    }

    /** 动作目标:覆盖适配器 */
    public String getTargetAdapterName() {
        return rule.getAction() != null && rule.getAction().getType() == RuleDefinition.ActionType.TARGET_ADAPTER
                ? rule.getAction().getAdapterName() : null;
    }

    /** 动作目标:覆盖 LB 策略 */
    public String getLbStrategy() {
        return rule.getAction() != null && rule.getAction().getType() == RuleDefinition.ActionType.LB_STRATEGY
                ? rule.getAction().getLbStrategy() : null;
    }

    /** 动作目标:按标签圈选实例(v2.9.7) */
    public Map<String, String> getTargetTags() {
        return rule.getAction() != null && rule.getAction().getType() == RuleDefinition.ActionType.TARGET_TAGS
                ? rule.getAction().getTags() : null;
    }

    /**
     * 本决策是否会改变「响应目标维度」（模型 / 实例 / 适配器 / 标签圈选 / LB 策略）。
     *
     * <p>issue #1285:响应缓存键不含这些维度（只按 租户 × 服务类型 × 模型名 × 请求体 构建），
     * 目标被规则重写后命中的是「原目标」的缓存响应，语义错误 ⇒ 此类决策必须跳过缓存读取，
     * 走正常选路（规则在 {@code selectInstance} 内生效）。</p>
     *
     * <p>{@link RuleDefinition.ActionType#RATE_LIMIT} 不改变目标维度：它是访问控制（限流），
     * 超限直接 429、通过后仍可读缓存；通过缓存命中时也不能跳过它（否则蹭缓存绕过限流，
     * 同 issue 的另一半）。枚举穷举 + default 抛错，新增动作类型时编译期与运行期都不漏判。</p>
     *
     * @return true 表示命中后必须跳过缓存读取
     */
    public boolean changesRoutingTarget() {
        if (rule.getAction() == null || rule.getAction().getType() == null) {
            return false;
        }
        return switch (rule.getAction().getType()) {
            case RATE_LIMIT -> false;
            case TARGET_MODEL, TARGET_INSTANCE, TARGET_ADAPTER, TARGET_TAGS, LB_STRATEGY -> true;
        };
    }
}
