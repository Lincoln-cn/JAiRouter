package org.unreal.modelrouter.router.capability;

/**
 * 可由实例声明、从请求推断的模型能力（v3.11 主题 A）.
 *
 * <p>能力元数据复用实例 {@code tags} 的保留命名空间 {@code capability.*}，
 * 不新增实例字段；v1 只定义 {@link #TOOLS}。vision 需先完成多模态输入透传，后续再入词表。</p>
 *
 * @since 3.11.0
 */
public enum Capability {

    /** 函数 / 工具调用能力；实例标签键为 {@code capability.tools}。 */
    TOOLS("capability.tools");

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
