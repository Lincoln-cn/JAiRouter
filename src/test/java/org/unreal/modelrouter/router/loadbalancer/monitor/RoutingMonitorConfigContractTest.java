package org.unreal.modelrouter.router.loadbalancer.monitor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 路由监控的实际推送节拍是「连接时初始快照 + 路由事件实时推送 + 30 秒心跳」，不会周期刷新统计（issue #2081）。
 *
 * <p>历史上暴露过但从未被读取的统计刷新间隔配置已删除：若以后重新加入这个配置键或绑定字段，
 * 却没有对应的运行时消费点与测试，这两条守卫会失败，避免再出现「能配置但不生效」的假旋钮。</p>
 */
@DisplayName("路由监控配置只保留有消费者支持的字段（issue #2081）")
class RoutingMonitorConfigContractTest {

    private static final String PREFIX = "jairouter.loadbalancer.routing-monitor.";
    private static final Set<String> SUPPORTED_KEYS = Set.of(
            PREFIX + "enabled",
            PREFIX + "sample-rate",
            PREFIX + "history-size",
            PREFIX + "websocket-enabled"
    );

    @Test
    @DisplayName("真实 yml 只暴露有消费方的四个路由监控键，且不包含统计刷新间隔")
    void yamlExposesOnlySupportedRoutingMonitorKeys() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("loadbalancer", new ClassPathResource("config/router/loadbalancer.yml"))
                .forEach(environment.getPropertySources()::addFirst);

        Set<String> actual = new TreeSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String name : enumerable.getPropertyNames()) {
                if (name.startsWith(PREFIX)) {
                    actual.add(name);
                }
            }
        }

        assertFalse(actual.isEmpty(), "初始快照必须能从真实 yml 枚举到路由监控键，否则是空转守卫");
        assertEquals(SUPPORTED_KEYS, actual,
                "路由监控只能保留有消费方的四个键：新增配置前请先补消费方、测试，并同步更新本守卫");
    }

    @Test
    @DisplayName("RoutingMonitorConfig 不再声明不可生效的统计刷新间隔字段")
    void configClassExposesOnlySupportedFields() {
        Set<String> declaredFields = Arrays.stream(RoutingMonitorConfig.class.getDeclaredFields())
                .filter(field -> !field.isSynthetic())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getName)
                .collect(Collectors.toCollection(TreeSet::new));

        assertEquals(Set.of("enabled", "sampleRate", "historySize", "websocketEnabled"), declaredFields,
                "RoutingMonitorConfig 的字段必须与运行时读取方一一对应；不要让无效刷新间隔字段回归");
    }
}
