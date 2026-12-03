package org.unreal.modelrouter.monitor.monitoring.registry;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1378 回归守卫：{@link CustomMetricsConfiguration} 的门控键必须带 {@code jairouter.} 前缀。
 *
 * <p>三组断言：① 缺省语义不变（matchIfMissing=true 全开）；② 新前缀键能正确禁用；
 * ③ 旧裸键（无 {@code jairouter.} 前缀）不再生效——守住改名不被静默回退。
 * A/B 反证：把配置类的键名改回裸键，PPFX-002/003/004 会变红。</p>
 */
class CustomMetricsConfigurationPropertyTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(CustomMetricsConfiguration.class);

    @Test
    @DisplayName("PPFX-001 缺省时三个 Bean 都启用（matchIfMissing=true 语义不变）")
    void defaultEnablesAllBeans() {
        runner.run(context -> {
            assertThat(context).hasBean("customMeterRegistry");
            assertThat(context).hasBean("metricRegistrationService");
            assertThat(context).hasBean("metricLifecycleManager");
        });
    }

    @Test
    @DisplayName("PPFX-002 jairouter. 前缀键禁用 custom-registry（连带关闭依赖它的 lifecycle）")
    void prefixedCustomRegistryKeyDisablesRegistryBeans() {
        // metricLifecycleManager 依赖 CustomMeterRegistry/MetricRegistrationService，
        // 注册器关闭时必须连带关闭 lifecycle，否则上下文会因缺依赖启动失败
        runner
                .withPropertyValues(
                        "jairouter.monitoring.metrics.custom-registry.enabled=false",
                        "jairouter.monitoring.metrics.lifecycle-management.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean("customMeterRegistry");
                    assertThat(context).doesNotHaveBean("metricRegistrationService");
                    assertThat(context).doesNotHaveBean("metricLifecycleManager");
                });
    }

    @Test
    @DisplayName("PPFX-003 jairouter. 前缀键单独禁用 lifecycle-management，注册器不受影响")
    void prefixedLifecycleKeyDisablesOnlyLifecycleManager() {
        runner
                .withPropertyValues("jairouter.monitoring.metrics.lifecycle-management.enabled=false")
                .run(context -> {
                    assertThat(context).hasBean("customMeterRegistry");
                    assertThat(context).hasBean("metricRegistrationService");
                    assertThat(context).doesNotHaveBean("metricLifecycleManager");
                });
    }

    @Test
    @DisplayName("PPFX-004 旧裸键（无 jairouter. 前缀）不再生效")
    void legacyBareKeysNoLongerTakeEffect() {
        runner
                .withPropertyValues(
                        "monitoring.metrics.custom-registry.enabled=false",
                        "monitoring.metrics.lifecycle-management.enabled=false")
                .run(context -> {
                    assertThat(context).hasBean("customMeterRegistry");
                    assertThat(context).hasBean("metricRegistrationService");
                    assertThat(context).hasBean("metricLifecycleManager");
                });
    }
}
