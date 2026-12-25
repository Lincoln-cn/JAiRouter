package org.unreal.modelrouter.router.capability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v3.11 A1：能力路由配置绑定测试.
 */
@DisplayName("能力路由配置")
class CapabilityRoutingPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
            .withUserConfiguration(CapabilityRoutingProperties.class);

    @Test
    @DisplayName("默认：enabled=true，unknown-policy=ALLOW")
    void defaults() {
        runner.run(context -> {
            final CapabilityRoutingProperties properties = context.getBean(CapabilityRoutingProperties.class);
            assertNotNull(properties);
            assertTrue(properties.isEnabled());
            assertEquals(CapabilityRoutingProperties.UnknownPolicy.ALLOW, properties.getUnknownPolicy());
        });
    }

    @Test
    @DisplayName("可绑定 jairouter.routing.capability.enabled 与 unknown-policy")
    void bindsExplicitValues() {
        runner.withPropertyValues(
                        "jairouter.routing.capability.enabled=false",
                        "jairouter.routing.capability.unknown-policy=DENY")
                .run(context -> {
                    final CapabilityRoutingProperties properties =
                            context.getBean(CapabilityRoutingProperties.class);
                    assertFalse(properties.isEnabled());
                    assertEquals(CapabilityRoutingProperties.UnknownPolicy.DENY, properties.getUnknownPolicy());
                });
    }

    @Test
    @DisplayName("unknown-policy 支持小写 relaxed 绑定")
    void unknownPolicyRelaxedBinding() {
        runner.withPropertyValues("jairouter.routing.capability.unknown-policy=deny")
                .run(context -> {
                    final CapabilityRoutingProperties properties =
                            context.getBean(CapabilityRoutingProperties.class);
                    assertEquals(CapabilityRoutingProperties.UnknownPolicy.DENY, properties.getUnknownPolicy());
                });
    }
}
