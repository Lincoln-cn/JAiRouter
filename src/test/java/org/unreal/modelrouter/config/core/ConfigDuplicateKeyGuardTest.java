package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 配置文件单源守卫（#1639）.
 *
 * <p>{@code spring.config.import} 的语义是「后导入者优先」。同一个键被两个文件定义时，
 * 改先导入的那个文件不会生效 —— 这是静默失效：值今天相同，运维改完看不出问题，
 * 只有等到两边不一致才会发现谁覆盖了谁（#676 的 jwt 持久化重复定义、#1639 的 44 个键
 * 都是这样踩到的）。</p>
 *
 * <p>本守卫扫描 classpath 上所有 {@code config/**}{@code /*.yml}，按「完整属性名」分组，
 * 断言同一个键只出现在一个文件里。{@code application-*.yml} 是 profile 覆盖，天然允许
 * 同名键，不参与本守卫。</p>
 *
 * <p><b>按规范名分组（#1721）</b>：{@link YamlPropertySourceLoader} 给出的属性名是字面写法，
 * 而 Spring 绑定做宽松匹配（{@code retentionDays} / {@code retention-days} / {@code retention_days}
 * 落到同一个字段）。按字面名分组会把这类重复判成两个键 —— 本守卫因此先把每段驼峰归一为
 * kebab 再比较。</p>
 */
class ConfigDuplicateKeyGuardTest {

    private static final String[] CONFIG_PATTERNS = {
            "classpath*:config/**/*.yml",
            "classpath*:config/**/*.yaml"
    };

    @Test
    @DisplayName("同一配置键不得出现在多个配置文件（后导入者会整体覆盖）")
    void noKeyDefinedInMoreThanOneFile() throws Exception {
        final Map<String, List<String>> owners = new LinkedHashMap<>();
        final PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        final YamlPropertySourceLoader loader = new YamlPropertySourceLoader();

        for (String pattern : CONFIG_PATTERNS) {
            for (Resource resource : resolver.getResources(pattern)) {
                final String filename = resource.getFilename();
                if (filename == null || filename.startsWith("application-")) {
                    continue;
                }
                for (PropertySource<?> source : loader.load(filename, resource)) {
                    if (!(source instanceof org.springframework.core.env.EnumerablePropertySource<?> enumerable)) {
                        continue;
                    }
                    for (String name : enumerable.getPropertyNames()) {
                        owners.computeIfAbsent(canonicalName(name), ignored -> new ArrayList<>()).add(filename);
                    }
                }
            }
        }

        assertThat(owners).as("至少要扫到配置文件，否则守卫在空转").isNotEmpty();

        final List<String> duplicates = owners.entrySet().stream()
                .filter(entry -> entry.getValue().size() > 1)
                .map(entry -> entry.getKey() + " -> " + entry.getValue())
                .sorted()
                .toList();

        assertThat(duplicates)
                .as("""
                        同一配置键被多个文件定义，后导入者优先，改前面的文件不会生效。
                        请收敛为单一定义（保留在逻辑归属的模块文件里），再更新本守卫。
                        发现重复：%s
                        """, duplicates)
                .isEmpty();
    }

    /**
     * 把宽松写法归一到 Spring 绑定时使用的规范名（kebab-case）。
     *
     * <p>{@code ConfigurationPropertyName.adapt} 在这里不可用 —— 实测它会把点号一起吞掉
     * （{@code jairouter.security.audit.retentionDays} 归一成 {@code jairoutersecurityauditretentiondays}），
     * 反而让所有键都「看起来不同」。这里按宽松绑定规则自己归一：下划线视为连字符、驼峰处断开、统一小写。</p>
     */
    static String canonicalName(final String name) {
        final StringBuilder out = new StringBuilder(name.length() + 8);
        boolean pendingSeparator = false;
        for (int i = 0; i < name.length(); i++) {
            final char c = name.charAt(i);
            if (c == '-' || c == '_') {
                pendingSeparator = out.length() > 0;
                continue;
            }
            if (Character.isUpperCase(c)) {
                final char prev = i > 0 ? name.charAt(i - 1) : '\0';
                if (out.length() > 0 && (Character.isLowerCase(prev) || Character.isDigit(prev))) {
                    out.append('-');
                }
                out.append(Character.toLowerCase(c));
                pendingSeparator = false;
                continue;
            }
            if (pendingSeparator) {
                out.append('-');
                pendingSeparator = false;
            }
            out.append(c);
        }
        return out.toString();
    }
}
