package org.unreal.modelrouter.config.core.validator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1637 / #1638 守卫：{@code store.type} 与
 * {@code management.endpoint.health.show-details} 只能由一个随包 yml 定义。
 *
 * <p>背景：这两个键曾分别出现在多个模块 yml 中且取值不同（{@code store.type} 三处两值
 * jpa/h2；{@code show-details} 一处 {@code always}、一处 {@code when-authorized}）。
 * {@code application.yml} 的 {@code spring.config.import} 是「后导入者优先」，
 * 读者按模块注释去改早导入的那份，改的是一个不生效的文件 —— 静默失效。</p>
 *
 * <p>断言写成「定义者集合恰好等于期望文件」而不是「包含于」：多一个文件重新复制一份会红，
 * 唯一那份被删掉（没人再定义该键）也会红。</p>
 */
@DisplayName("#1637/#1638 配置键单一定义守卫")
class ConfigSingleSourceGuardTest {

    private static final Path RESOURCES_ROOT = Path.of("src/main/resources");
    private static final Path CONFIG_ROOT = RESOURCES_ROOT.resolve("config");

    @Test
    @DisplayName("store.type 只在 config-service/core.yml 定义")
    void storeTypeHasSingleDefinition() {
        assertEquals(List.of("config/config-service/core.yml"), filesDefining(List.of("store", "type")));
    }

    @Test
    @DisplayName("management.endpoint.health.show-details 只在 monitoring-base.yml 定义")
    void healthShowDetailsHasSingleDefinition() {
        assertEquals(List.of("config/base/monitoring-base.yml"),
                filesDefining(List.of("management", "endpoint", "health", "show-details")));
    }

    @Test
    @DisplayName("守卫本身不是空转：至少能看到同样存在的 store.path")
    void scannerActuallySeesExistingKey() {
        assertEquals(List.of("config/config-service/core.yml"), filesDefining(List.of("store", "path")));
    }

    private static List<String> filesDefining(final List<String> path) {
        final List<String> owners = new ArrayList<>();
        for (Path file : shippedYamlFiles()) {
            final Object root = load(file);
            if (hasPath(root, path)) {
                owners.add(RESOURCES_ROOT.relativize(file).toString().replace('\\', '/'));
            }
        }
        owners.sort(String::compareTo);
        return owners;
    }

    private static boolean hasPath(final Object node, final List<String> path) {
        Object current = node;
        for (String segment : path) {
            if (!(current instanceof Map<?, ?> map)) {
                return false;
            }
            current = map.get(segment);
            if (current == null) {
                return false;
            }
        }
        return true;
    }

    private static List<Path> shippedYamlFiles() {
        try (Stream<Path> stream = Files.walk(CONFIG_ROOT)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".yml"))
                    .toList();
        } catch (IOException ex) {
            throw new IllegalStateException("无法枚举 " + CONFIG_ROOT, ex);
        }
    }

    private static Object load(final Path file) {
        final Yaml yaml = new Yaml();
        try (InputStream in = Files.newInputStream(file)) {
            final Object value = yaml.load(in);
            assertNotNull(value, file + " 不应为空");
            return value;
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取 " + file, ex);
        }
    }

    @Test
    @DisplayName("扫描面覆盖全部模块 yml（防止目录挪动后空转）")
    void scansAllModules() {
        assertTrue(shippedYamlFiles().size() > 20,
                "应扫描到全部随包 yml，实际 " + shippedYamlFiles().size() + " 个");
    }
}
