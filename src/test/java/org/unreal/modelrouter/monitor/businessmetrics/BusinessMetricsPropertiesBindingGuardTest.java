package org.unreal.modelrouter.monitor.businessmetrics;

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
 * {@code config/monitor/business-metrics.yml} 的 {@code jairouter.monitoring.business-metrics}
 * 段必须全部能绑上（v3.13 B1，issue #2159）。
 *
 * <p>Spring 默认 {@code ignoreUnknownFields=true}，所以「yml 里写了键、类里没有字段」不会报错，
 * 只会让运维照着 yml 调参而静默不生效（本仓已因此收过 #312 / #320 / #321 三批）。
 * 这里用 {@link NoUnboundElementsBindHandler} 把真实 yml 严格绑一遍，并做反向自检：
 * 塞一个未登记键必须被同一个手法抓到。</p>
 */
@DisplayName("business-metrics.yml 严格绑定守卫（配置诚实性）")
class BusinessMetricsPropertiesBindingGuardTest {

    private static final String LOCATION = "config/monitor/business-metrics.yml";
    private static final String PREFIX = "jairouter.monitoring.business-metrics";

    @Test
    @DisplayName("真实 yml 严格绑定成功，且取值与 yml 一致")
    void everyKeyBinds() {
        BusinessMetricsProperties properties = bindStrictly(loadYml());

        assertTrue(properties.isEnabled(), "yml 里 enabled: true 应生效");
        assertEquals(10000L, properties.getQueryTimeoutMs(), "query-timeout-ms: 10000");
        assertEquals(90, properties.getMaxRangeDays(), "max-range-days: 90");
        assertEquals(11, properties.getMaxMetrics(), "max-metrics: 11");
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

    private static BusinessMetricsProperties bindStrictly(final StandardEnvironment environment) {
        Binder binder = new Binder(ConfigurationPropertySources.get(environment));
        BindHandler handler = new NoUnboundElementsBindHandler(BindHandler.DEFAULT);
        return binder.bind(PREFIX, Bindable.of(BusinessMetricsProperties.class), handler)
                .orElseThrow(() -> new AssertionError("未能把 " + LOCATION + " 的 business-metrics 段绑到配置类"));
    }

    /** 读仓库里真实的 yml（不是测试专用夹具）。 */
    private static StandardEnvironment loadYml() {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        try {
            new YamlPropertySourceLoader()
                    .load("business-metrics", new ClassPathResource(LOCATION))
                    .forEach(sources::addFirst);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + LOCATION + " 失败", e);
        }
        return environment;
    }
}
