package org.unreal.modelrouter.monitor.rejection;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code config/monitor/rejection-stats.yml} 的 {@code jairouter.monitoring.rejection-stats}
 * 段必须全部能绑上（v3.13.1 R，issue #2180）。
 *
 * <p>与 {@code AlertRulePropertiesBindingGuardTest} / {@code BusinessMetricsPropertiesBindingGuardTest}
 * 同一手法：真实 yml 严格绑定 + 反向自检（塞一个未登记键必须被抓到）。</p>
 */
@DisplayName("rejection-stats.yml 严格绑定守卫（配置诚实性）")
class RejectionStatsPropertiesBindingGuardTest {

    private static final String LOCATION = "config/monitor/rejection-stats.yml";
    private static final String PREFIX = "jairouter.monitoring.rejection-stats";

    @Test
    @DisplayName("真实 yml 严格绑定成功，且取值与 yml 一致")
    void everyKeyBinds() {
        RejectionStatsProperties properties = bindStrictly(loadYml());

        assertTrue(properties.isEnabled(), "yml 里 enabled: true 应生效");
        assertEquals(10000L, properties.getQueryTimeoutMs(), "query-timeout-ms: 10000");
        assertEquals(10000, properties.getBufferSize(), "buffer-size: 10000");
        assertEquals(100, properties.getBatchSize(), "batch-size: 100");
        assertEquals(30, properties.getRetentionDays(), "retention-days: 30");
    }

    @Test
    @DisplayName("多一个未登记的键会被严格绑定捕获（证明该守卫不是空转）")
    void unregisteredKeyIsDetected() {
        StandardEnvironment environment = loadYml();
        environment.getPropertySources().addFirst(new MapPropertySource("canary",
                Map.of(PREFIX + ".canary-unregistered-key", "true")));

        BindException thrown = assertThrows(BindException.class,
                () -> bindStrictly(environment),
                "多了未登记键却没有失败，说明这个守卫抓不到「能设、没人读」的键");

        UnboundConfigurationPropertiesException unbound = assertInstanceOf(
                UnboundConfigurationPropertiesException.class, thrown.getCause(),
                "失败原因应当是存在未绑定键，实际是：" + thrown);
        assertTrue(names(unbound).contains(PREFIX + ".canary-unregistered-key"),
                "未绑定键清单里应包含刚塞进去的那个键，实际是：" + names(unbound));
    }

    private static Set<String> names(final UnboundConfigurationPropertiesException thrown) {
        return thrown.getUnboundProperties().stream()
                .map(property -> property.getName().toString())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static RejectionStatsProperties bindStrictly(final StandardEnvironment environment) {
        Binder binder = new Binder(ConfigurationPropertySources.get(environment));
        BindHandler handler = new NoUnboundElementsBindHandler(BindHandler.DEFAULT);
        return binder.bind(PREFIX, Bindable.of(RejectionStatsProperties.class), handler)
                .orElseThrow(() -> new AssertionError("未能把 " + LOCATION + " 的 rejection-stats 段绑到配置类"));
    }

    private static StandardEnvironment loadYml() {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        try {
            new YamlPropertySourceLoader()
                    .load("rejection-stats", new ClassPathResource(LOCATION))
                    .forEach(sources::addFirst);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + LOCATION + " 失败", e);
        }
        return environment;
    }
}
