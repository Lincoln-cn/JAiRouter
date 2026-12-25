package org.unreal.modelrouter.router.capability;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 能力感知路由配置（{@code jairouter.routing.capability.*}，v3.11 主题 A）.
 *
 * <p>默认开启且 UNKNOWN 保留：存量实例没有任何 {@code capability.*} 标签，
 * 行为与未启用时完全一致；只有运维显式声明 {@code false} 或把未知策略设为 DENY
 * 才会排除候选。</p>
 *
 * <p>v3.11 内置推断的能力只有 {@link Capability#TOOLS}；{@code vision} 不在本版范围，
 * 图片模态仍靠显式标签圈选。</p>
 *
 * @since 3.11.0
 */
@Component
@ConfigurationProperties(prefix = "jairouter.routing.capability")
public class CapabilityRoutingProperties {

    /** 总开关；false 时不推断、不按能力过滤（回到旧行为）。 */
    private boolean enabled = true;

    /** 实例缺少 / 非法能力标签时的处理策略。 */
    private UnknownPolicy unknownPolicy = UnknownPolicy.ALLOW;

    /**
     * 是否启用能力感知路由.
     *
     * @return 启用时为 true
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置是否启用能力感知路由.
     *
     * @param enabled 启用时为 true
     */
    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 取得未知能力声明状态的处理策略.
     *
     * @return ALLOW 或 DENY
     */
    public UnknownPolicy getUnknownPolicy() {
        return unknownPolicy;
    }

    /**
     * 设置未知能力声明状态的处理策略.
     *
     * @param unknownPolicy ALLOW 或 DENY；不得为 null
     */
    public void setUnknownPolicy(final UnknownPolicy unknownPolicy) {
        this.unknownPolicy = unknownPolicy;
    }

    /**
     * 未知（UNKNOWN）实例的保留策略.
     */
    public enum UnknownPolicy {

        /** 保留未声明或声明非法的实例（默认，不误杀存量部署）。 */
        ALLOW,

        /** 需要某能力时只保留显式声明 true 的实例。 */
        DENY
    }
}
