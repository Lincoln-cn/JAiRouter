package org.unreal.modelrouter.router.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #1807：{@link TagsHeaderProperties} 是可变的运行时配置载体 ——
 * 同步服务在任意线程调 setter，请求线程则在一次请求里读好几次（准入判定与匹配）。
 * 字段未加 volatile 时，JMM 不保证写入对读线程可见，读到旧值可能让同一请求前后
 * 用两套配置（「先按 enabled=true 收了键，再按旧前缀匹配」）。
 *
 * <p>volatile 的可见性无法在单测里稳定复现，这里用反射守住修饰符，防止后续
 * 重构把它悄悄去掉。</p>
 */
class TagsHeaderPropertiesVisibilityTest {

    @Test
    @DisplayName("TAGS-CFG-001: 运行时可变字段用 volatile 发布")
    void mutableFieldsAreVolatile() throws Exception {
        assertThat(isVolatile("enabled")).isTrue();
        assertThat(isVolatile("allowedPrefix")).isTrue();
    }

    @Test
    @DisplayName("TAGS-CFG-002: 部署参数不需要 volatile（只在启动绑定）")
    void syncIntervalIsDeploymentOnly() throws Exception {
        assertThat(isVolatile("syncIntervalMs")).isFalse();
    }

    private static boolean isVolatile(final String fieldName) throws Exception {
        final Field field = TagsHeaderProperties.class.getDeclaredField(fieldName);
        return Modifier.isVolatile(field.getModifiers());
    }
}
