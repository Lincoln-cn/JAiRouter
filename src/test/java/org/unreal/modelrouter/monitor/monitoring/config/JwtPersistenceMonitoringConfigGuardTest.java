package org.unreal.modelrouter.monitor.monitoring.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code jairouter.security.monitoring.jwt-persistence} 子树「只保留活键」守卫（issue #1715）。
 *
 * <p>起因：这棵树里 {@code export.prometheus.include-labels} 与
 * {@code diagnostics.profiling.include-operations} 两块能正常解析、也能被运维读到并被赋予
 * 合理语义，但全仓没有任何 {@code @Value} / {@code @ConditionalOnProperty} / {@code @Scheduled}
 * 读它们，而且**该前缀压根没有 {@code @ConfigurationProperties} 绑定类**（松散绑定在无绑定类时
 * 不产生任何 effect、也不报错）⇒ 运维调了以为生效，实际零效果。</p>
 *
 * <p>两块已随 issue #1715 删除。本测试把「该前缀下只允许出现已登记的三个活键」钉住：
 * 新增任何键都必须同时回答「谁读它」，否则这里会红 —— 这是本测试与
 * {@code SecurityPerformanceTreeGuardTest} 的区别：那棵树整体已删、断言「一个键都不许有」，
 * 而这棵树仍有活键，断言的是「活键清单恰好等于登记表」（双向：少一个也红、多一个也红）。</p>
 *
 * <p>⚠️ 现有两个绑定守卫（{@code AuditConfigBindingGuardTest} / {@code TracingConfigBindingGuardTest}）
 * 抓不到这类残留：它们用 {@code NoUnboundElementsBindHandler} 对**已绑定的前缀**做扫描，
 * 没有绑定类的前缀根本不会交给绑定器。本测试改用「按前缀枚举 environment 属性名」的手法，
 * 不依赖绑定类是否存在。</p>
 *
 * <p>⚠️ 本地排查提示：Maven 资源插件只拷贝、不删除「源文件已删」的旧副本，所以刚改过某个 yml 后
 * {@code target/classes} 下可能残留旧内容；先 {@code mvn clean} 再看。CI 是干净构建，没有这个问题。</p>
 */
@DisplayName("jairouter.security.monitoring.jwt-persistence 子树只保留有消费方的键（issue #1715）")
class JwtPersistenceMonitoringConfigGuardTest {

    private static final String PREFIX = "jairouter.security.monitoring.jwt-persistence";

    /**
     * 该前缀下允许出现的键（全部有真实消费方）：
     * <ul>
     *   <li>{@code enabled} —— 三个 metrics service 的 {@code @ConditionalOnProperty}</li>
     *   <li>{@code health-checks.enabled} —— {@code JwtPersistenceHealthIndicator:21}</li>
     *   <li>{@code health-checks.check-interval} —— {@code StorageHealthMetricsService:62} 的 {@code @Scheduled}</li>
     * </ul>
     */
    private static final Set<String> EXPECTED_KEYS = Set.of(
            "enabled",
            "health-checks.enabled",
            "health-checks.check-interval");

    @Test
    @DisplayName("该子树下的键必须恰好等于已登记的三个活键")
    void onlyLiveKeysRemain() {
        final StandardEnvironment environment = loadAllYml();

        assertEquals(EXPECTED_KEYS, propertyNamesUnderPrefix(environment),
                "jairouter.security.monitoring.jwt-persistence 子树新增/删除了键。"
                        + "新增键必须同时具备绑定类或 @Value/@ConditionalOnProperty/@Scheduled 读取方，"
                        + "并把该键登记到 EXPECTED_KEYS；删除键则要从 EXPECTED_KEYS 里同步移除（issue #1715）。");
    }

    @Test
    @DisplayName("扫描器本身有效：同一手法能检出仍然存在的 security.monitoring.alerts 前缀")
    void scannerActuallyDetectsThings() {
        final StandardEnvironment environment = loadAllYml();

        assertTrue(!propertyNamesStartingWith(environment,
                        "jairouter.security.monitoring.alerts").isEmpty(),
                "扫描器应当能检出 jairouter.security.monitoring.alerts（它仍有键）—— "
                        + "若这里为空，说明枚举 yml 的逻辑坏了，上一条断言会因此静默通过");
    }

    /** 取该前缀下的相对键名（去掉前缀与分隔点），可直观比对登记表。 */
    private static Set<String> propertyNamesUnderPrefix(final StandardEnvironment environment) {
        final Set<String> relative = new TreeSet<>();
        final String dotPrefix = PREFIX + ".";
        for (final String name : propertyNamesStartingWith(environment, PREFIX)) {
            relative.add(name.startsWith(dotPrefix) ? name.substring(dotPrefix.length()) : name);
        }
        return relative;
    }

    private static Set<String> propertyNamesStartingWith(final StandardEnvironment environment,
                                                         final String prefix) {
        final Set<String> names = new TreeSet<>();
        for (final PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource)) {
                continue;
            }
            for (final String name : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
                if (name.startsWith(prefix)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * 读 classpath 上**真实**的 yml。
     */
    private static StandardEnvironment loadAllYml() {
        final StandardEnvironment environment = new StandardEnvironment();
        final MutablePropertySources sources = environment.getPropertySources();
        final YamlPropertySourceLoader loader = new YamlPropertySourceLoader();

        final List<Resource> resources = new ArrayList<>();
        try {
            final PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
            resources.addAll(Arrays.asList(resolver.getResources("classpath*:application*.yml")));
            resources.addAll(Arrays.asList(resolver.getResources("classpath*:config/**/*.yml")));
        } catch (IOException e) {
            throw new IllegalStateException("枚举 classpath 上的 yml 失败", e);
        }

        assertTrue(resources.size() > 5,
                "应当枚举到多个 yml（含 config/ 下的模块配置），实际 " + resources.size() + " 个");

        for (final Resource resource : resources) {
            try {
                loader.load(resource.getFilename(), resource).forEach(sources::addFirst);
            } catch (IOException e) {
                throw new IllegalStateException("读取 " + resource.getDescription() + " 失败", e);
            }
        }
        return environment;
    }
}
