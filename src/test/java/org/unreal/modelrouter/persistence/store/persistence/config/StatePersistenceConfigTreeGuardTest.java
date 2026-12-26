package org.unreal.modelrouter.persistence.store.persistence.config;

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
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code jairouter.persistence} 配置树只保留有运行时读取方的键（issue #2080）。
 *
 * <p>已删除的旧字段（Redis 连接/TTL、H2、文件压缩、恢复开关/超时/并行度、退坡策略）没有消费者。
 * 这里直接读取 classpath 上的真实 yml：若以后有人把无效配置重新加回来，集合不再等于四键契约，
 * 测试会失败。若确实要引入新字段，应先在 {@code src/main} 补上运行时读取点和测试，再同步登记本守卫。</p>
 */
@DisplayName("jairouter.persistence 只保留四个运行时读取键（issue #2080）")
class StatePersistenceConfigTreeGuardTest {

    private static final String PREFIX = "jairouter.persistence.";
    private static final Set<String> LIVE_KEYS = Set.of(
            PREFIX + "redis.enabled",
            PREFIX + "file.enabled",
            PREFIX + "file.path",
            PREFIX + "recovery.enabled"
    );

    @Test
    @DisplayName("真实 yml 里的 jairouter.persistence 叶子键恰好等于当前生效契约")
    void survivingKeysMatchRuntimeContract() {
        Set<String> actual = propertyNamesStartingWith(loadAllYml(), PREFIX);

        assertEquals(LIVE_KEYS, actual,
                "jairouter.persistence 只能出现四个有运行时读取方的键；新增配置前请先补消费方"
                        + "并同步更新本测试。实际命中：" + actual);
    }

    @Test
    @DisplayName("扫描器已加载到真实 yml，而不是因资源为空而假性通过")
    void scannerLoadsRealYaml() {
        // loadAllYml() 内已断言资源数 > 5；这里再断言至少能枚举到一个与持久化相关的真实键。
        StandardEnvironment environment = loadAllYml();
        assertFalse(propertyNamesStartingWith(environment, PREFIX).isEmpty(),
                "yml 资源解析应当产出可枚举的 jairouter.persistence 属性");
    }

    private static Set<String> propertyNamesStartingWith(final StandardEnvironment environment,
                                                         final String prefix) {
        Set<String> names = new TreeSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource)) {
                continue;
            }
            for (String name : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
                if (name.startsWith(prefix)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * 读取 classpath 上的真实 yml。注意：Maven 资源插件不会删除「源文件已删」的旧产物，
     * 本地排查异常命中时先 clean，CI 为干净构建。
     */
    private static StandardEnvironment loadAllYml() {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();

        List<Resource> resources = new ArrayList<>();
        try {
            PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
            resources.addAll(Arrays.asList(resolver.getResources("classpath*:application*.yml")));
            resources.addAll(Arrays.asList(resolver.getResources("classpath*:config/**/*.yml")));
        } catch (IOException e) {
            throw new IllegalStateException("枚举 classpath 上的 yml 失败", e);
        }

        assertFalse(resources.size() <= 5,
                "应当枚举到多个 yml（含 config/ 下的模块配置），实际 " + resources.size() + " 个");

        for (Resource resource : resources) {
            try {
                loader.load(resource.getFilename(), resource).forEach(sources::addFirst);
            } catch (IOException e) {
                throw new IllegalStateException("读取 " + resource.getDescription() + " 失败", e);
            }
        }
        return environment;
    }
}
