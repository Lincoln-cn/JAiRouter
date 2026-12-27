package org.unreal.modelrouter.router.capability;

/**
 * 可由实例声明、从请求推断的模型能力（v3.11 主题 A 引入，v3.12 主题 A 扩充）.
 *
 * <p>能力元数据复用实例 {@code tags} 的保留命名空间 {@code capability.*}，
 * 不新增实例字段；{@link #TOOLS} 表示工具调用能力，{@link #VISION} 表示图片输入能力。</p>
 *
 * @since 3.11.0
 */
public enum Capability {

    /** 函数 / 工具调用能力；实例标签键为 {@code capability.tools}。 */
    TOOLS("capability.tools"),

    /**
     * 图片输入能力；实例标签键为 {@code capability.vision}.
     *
     * <p>声明允许不等于具备传输能力：选路时还要求实例生效适配器的
     * {@code AdapterCapabilities.supportVisionInput} 为 {@code true}。</p>
     */
    VISION("capability.vision");

    private final String tagKey;

    Capability(final String tagKey) {
        this.tagKey = tagKey;
    }

    /**
     * 取得声明该能力的实例标签键.
     *
     * @return 标签键（如 {@code capability.tools}）
     */
    public String tagKey() {
        return tagKey;
    }
}
