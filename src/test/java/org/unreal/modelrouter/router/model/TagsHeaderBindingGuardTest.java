package org.unreal.modelrouter.router.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * issue #1734：{@code jairouter.routing.tags-header.*} 的绑定守卫.
 *
 * <p>只证明两件事：yml 键能落到 {@link TagsHeaderProperties} 的字段上、默认值与文档一致。
 * 「有没有读取方」由 {@code ModelServiceRegistryTagRoutingIntegrationTest.TagsHeaderAdmissionTests}
 * 的四条准入用例证明（它们直接改 setter 观察选路结果）。</p>
 */
@DisplayName("请求级标签准入配置绑定")
class TagsHeaderBindingGuardTest {

    private static Binder binder(final Map<String, Object> source) {
        return new Binder(new MapConfigurationPropertySource(source));
    }

    @Test
    @DisplayName("TAG-BIND-001: 键能绑定到字段")
    void keysBindToFields() {
        TagsHeaderProperties props = binder(Map.of(
                        "jairouter.routing.tags-header.enabled", "false",
                        "jairouter.routing.tags-header.allowed-prefix", "client-",
                        "jairouter.routing.tags-header.sync-interval-ms", "15000"))
                .bind("jairouter.routing.tags-header", TagsHeaderProperties.class)
                .get();

        assertFalse(props.isEnabled(), "enabled 应绑定为 false");
        assertEquals("client-", props.getAllowedPrefix(), "allowed-prefix 应绑定");
        assertEquals(15_000L, props.getSyncIntervalMs(), "sync-interval-ms 应绑定");
    }

    @Test
    @DisplayName("TAG-BIND-002: 不配置时默认开启且前缀为 x-")
    void defaultsMatchDocumentation() {
        TagsHeaderProperties props = binder(Map.of())
                .bind("jairouter.routing.tags-header", TagsHeaderProperties.class)
                .orElseGet(TagsHeaderProperties::new);

        assertTrue(props.isEnabled(), "默认应接受调用方标签，保持既有部署行为");
        assertEquals("x-", props.getAllowedPrefix(), "默认前缀应为 x-");
    }

    @Test
    @DisplayName("TAG-BIND-003: sync-interval-ms 小于 1 秒下限时被钳到 1000（#1824）")
    void pollIntervalClampedToMinimum() {
        TagsHeaderProperties props = binder(Map.of(
                        "jairouter.routing.tags-header.sync-interval-ms", "10"))
                .bind("jairouter.routing.tags-header", TagsHeaderProperties.class)
                .get();

        assertEquals(1_000L, props.getSyncIntervalMs());
    }
}
