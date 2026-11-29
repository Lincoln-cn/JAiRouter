package org.unreal.modelrouter.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 「配置键挂在错误前缀下 / 根本没有消费方」的回归守卫（issue #1261）。
 *
 * <p>起因：三处配置写在那里看着很正常，实际上改了完全不生效 ——
 * ① 根级 {@code webclient.*} 没有任何 {@code ${webclient...}} 引用（真正生效的是
 * {@code jairouter.webclient.*}）；② {@code health-checks.memory/redis.enabled} 只门控两个
 * 从未被注入的服务；③ dev 的 {@code admin-api-rate-limit} 挂在 {@code jairouter.security} 下，
 * 而唯一消费方读的是 {@code jairouter.auth.*}。三者都已在 #1261 中修正，本类把结论钉住。</p>
 *
 * <p>这类缺陷读代码看不出来（Spring 默认 {@code ignoreUnknownFields=true}，多余键不报错），
 * 只有把真实 yml 解出来按路径断言才能守住。</p>
 */
class ConfigKeyPrefixGuardTest {

    private static final Path RESOURCES = Path.of("src/main/resources");

    private static Map<String, Object> load(final Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            return new Yaml().load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Path> allYaml() throws IOException {
        try (Stream<Path> stream = Files.walk(RESOURCES)) {
            return stream.filter(p -> p.toString().endsWith(".yml")).toList();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(final Map<String, Object> doc, final String... path) {
        Object current = doc;
        for (String key : path) {
            assertNotNull(current, "路径 " + String.join(".", path) + " 中途为空，缺键：" + key);
            assertTrue(current instanceof Map, "路径 " + String.join(".", path) + " 在 " + key + " 处不是映射");
            current = ((Map<String, Object>) current).get(key);
        }
        assertNotNull(current, "缺键：" + String.join(".", path));
        assertTrue(current instanceof Map, "键 " + String.join(".", path) + " 不是映射");
        return (Map<String, Object>) current;
    }

    @Test
    @DisplayName("CFG-1261-001 任何 yml 都不得再有根级 webclient 键（没有代码消费）")
    void noRootLevelWebclientKeyAnywhere() throws IOException {
        final List<String> offenders = new ArrayList<>();
        int scanned = 0;
        for (Path path : allYaml()) {
            final Map<String, Object> root = load(path);
            if (root == null) {
                continue;
            }
            scanned++;
            if (root.containsKey("webclient")) {
                offenders.add(path.toString());
            }
        }

        // 反空转：扫描器必须真的读到了东西，否则「找不到就等于通过」会静默成立。
        assertTrue(scanned >= 5, "应扫描到多个 yml 文件，实际只有 " + scanned + " 个");
        assertEquals(List.of(), offenders,
                "根级 webclient.* 没有任何代码消费，改它不会生效；生效的是 jairouter.webclient.*（#1261）");
    }

    @Test
    @DisplayName("CFG-1261-002 health-checks 下不得再有 memory / redis 子键（只门控过死 bean）")
    void healthChecksHasNoDeadSubKeys() {
        final Map<String, Object> doc = load(
                RESOURCES.resolve("config/monitor/persistence-monitoring-base.yml"));
        final Map<String, Object> healthChecks = section(doc,
                "jairouter", "security", "monitoring", "jwt-persistence", "health-checks");

        assertTrue(healthChecks.containsKey("enabled"),
                "health-checks.enabled 仍被 JwtPersistenceHealthIndicator 消费，不能一起删");
        assertTrue(healthChecks.containsKey("check-interval"),
                "health-checks.check-interval 仍被 StorageHealthMetricsService 的 @Scheduled 消费");
        assertEquals(null, healthChecks.get("memory"),
                "memory.enabled 只门控过 MemoryUsageHealthService（零注入，已删），不应再出现（#1261）");
        assertEquals(null, healthChecks.get("redis"),
                "redis.enabled 只门控过 RedisConnectionHealthService（零注入，已删），不应再出现（#1261）");
    }

    @Test
    @DisplayName("CFG-1261-003 dev 的管理面限流必须挂在 jairouter.auth 下（消费方读这个前缀）")
    void devRateLimitLivesUnderAuthPrefix() {
        final Map<String, Object> doc = load(RESOURCES.resolve("application-dev.yml"));

        final Map<String, Object> auth = section(doc, "jairouter", "auth");
        assertNotNull(auth.get("admin-api-rate-limit"),
                "AdminApiRateLimiter 读的是 jairouter.auth.admin-api-rate-limit.*，dev 的放宽必须挂在这里");

        final Map<String, Object> security = section(doc, "jairouter", "security");
        assertEquals(null, security.get("admin-api-rate-limit"),
                "挂在 jairouter.security 下时消费方读不到，dev/CI 的放宽从未生效过（#1261）");
    }
}
