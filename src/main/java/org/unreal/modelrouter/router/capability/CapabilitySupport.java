package org.unreal.modelrouter.router.capability;

/**
 * 实例对某项能力的声明状态（三态）.
 *
 * <p>缺失元数据或值非法一律为 {@link #UNKNOWN}，由路由策略决定是否保留；
 * 只有运维显式写 {@code false} 才是 {@link #UNSUPPORTED}。</p>
 *
 * @since 3.11.0
 */
public enum CapabilitySupport {

    /** 实例标签显式声明支持（{@code "true"}）。 */
    SUPPORTED,

    /** 实例标签显式声明不支持（{@code "false"}）。 */
    UNSUPPORTED,

    /** 未声明或声明值非法；不推断实例能力。 */
    UNKNOWN
}
