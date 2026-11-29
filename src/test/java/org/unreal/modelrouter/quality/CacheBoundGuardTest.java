package org.unreal.modelrouter.quality;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 有界缓存与「配置真的被消费」的守卫（#1267）。
 *
 * <p>这两个缓存原先的问题属于「不会报错、只会慢慢长」一类：进程内的 Map 没有上限时，
 * 只有长期运行并反复改写配置才会暴露，任何单次请求的测试都看不出问题。
 * 因此这里守的是**结构**（有界 + 配置化 + 真有消费方），而不是某个运行期数值。</p>
 *
 * @since 3.9.3
 */
@DisplayName("#1267 有界缓存与配置消费守卫")
class CacheBoundGuardTest {

    private static final Path WEB_CLIENT_CACHE =
            Path.of("src/main/java/org/unreal/modelrouter/router/model/WebClientCacheManager.java");
    private static final Path CLIENT_IP_CACHE =
            Path.of("src/main/java/org/unreal/modelrouter/router/ratelimit/ClientIpRateLimiterCache.java");
    private static final Path RATE_LIMIT_MANAGER =
            Path.of("src/main/java/org/unreal/modelrouter/router/ratelimit/RateLimitManager.java");
    private static final Path RATE_LIMIT_YML =
            Path.of("src/main/resources/config/router/ratelimit.yml");

    @Test
    @DisplayName("CRB-1267-001 WebClient 缓存必须有界，不能退回无上限 Map")
    void webClientCacheIsBounded() throws IOException {
        final String source = Files.readString(WEB_CLIENT_CACHE, StandardCharsets.UTF_8);

        assertThat(source)
                .as("WebClient 缓存的键来自可反复改写的实例地址，必须同时有容量上限与过期，"
                        + "否则长期运行只增不减（#1267）")
                .contains("Caffeine.newBuilder()")
                .contains("maximumSize(")
                .contains("expireAfterAccess(");

        assertThat(source.contains("new ConcurrentHashMap<>()") && source.contains("Map<String, WebClient>"))
                .as("WebClient 缓存不得退回无上限的 ConcurrentHashMap（#1267）")
                .isFalse();
    }

    @Test
    @DisplayName("CRB-1267-002 客户端 IP 限流缓存的容量与过期时间来自配置")
    void clientIpCacheIsConfigurable() throws IOException {
        final String cacheSource = Files.readString(CLIENT_IP_CACHE, StandardCharsets.UTF_8);
        final String managerSource = Files.readString(RATE_LIMIT_MANAGER, StandardCharsets.UTF_8);

        assertThat(cacheSource)
                .as("必须提供带参构造器，否则容量与过期时间又变回硬编码（#1267）")
                .contains("ClientIpRateLimiterCache(final int maxSize, final int expireMinutes)")
                .contains("maximumSize(maxSize)")
                .contains("expireAfterAccess(expireMinutes");

        assertThat(managerSource)
                .as("配置项必须有真实的消费方，否则「可配置」是假的（#1267）")
                .contains("jairouter.ratelimit.client-ip-cache.max-size")
                .contains("jairouter.ratelimit.client-ip-cache.expire-minutes")
                .contains("initClientIpCache");
    }

    @Test
    @DisplayName("CRB-1267-003 限流 yml 里确实有这两个键且为正整数")
    @SuppressWarnings("unchecked")
    void rateLimitYamlDeclaresClientIpCache() throws IOException {
        final Object parsed;
        try (final Reader reader = Files.newBufferedReader(RATE_LIMIT_YML, StandardCharsets.UTF_8)) {
            parsed = new Yaml().load(reader);
        }
        assertThat(parsed).isInstanceOf(Map.class);

        final Map<String, Object> root = (Map<String, Object>) parsed;
        final Map<String, Object> jairouter = (Map<String, Object>) root.get("jairouter");
        final Map<String, Object> ratelimit = (Map<String, Object>) jairouter.get("ratelimit");
        final Map<String, Object> clientIpCache = (Map<String, Object>) ratelimit.get("client-ip-cache");

        assertThat(clientIpCache)
                .as("ratelimit.yml 必须声明 client-ip-cache 段（#1267）")
                .isNotNull();
        assertThat(clientIpCache.get("max-size")).as("max-size 必须是正整数").isInstanceOf(Integer.class);
        assertThat((Integer) clientIpCache.get("max-size")).isPositive();
        assertThat(clientIpCache.get("expire-minutes")).as("expire-minutes 必须是正整数").isInstanceOf(Integer.class);
        assertThat((Integer) clientIpCache.get("expire-minutes")).isPositive();
    }

    @Test
    @DisplayName("CRB-1267-004 反空转：三个源文件都能被读到且内容足够长")
    void scannerActuallyReadsSources() throws IOException {
        for (final Path path : List.of(WEB_CLIENT_CACHE, CLIENT_IP_CACHE, RATE_LIMIT_MANAGER)) {
            final String source = Files.readString(path, StandardCharsets.UTF_8);
            assertThat(source.length())
                    .as("%s 应该被完整读到，否则上面的断言会在空内容上通过", path)
                    .isGreaterThan(1_000);
        }
        assertThat(Files.readString(WEB_CLIENT_CACHE, StandardCharsets.UTF_8))
                .isNotEqualTo(Files.readString(CLIENT_IP_CACHE, StandardCharsets.UTF_8));
    }
}
