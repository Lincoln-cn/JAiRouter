package org.unreal.modelrouter.router.cache;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.dto.EmbeddingDTO;
import org.unreal.modelrouter.common.dto.RerankDTO;
import org.unreal.modelrouter.config.core.ResponseCacheProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * #1730: 响应缓存的租户隔离粒度测试.
 *
 * <p>守住四件事：① 缺省 {@code optional} 与改动前的键逐字节一致；② {@code optional} 下不同
 * {@code user} 不串键；③ {@code strict} 缺 {@code user} 时不写不读（键为 null）；
 * ④ {@code off} 忽略 {@code user}。另测未知值回落与配置绑定。
 */
@DisplayName("响应缓存 user 隔离粒度测试（#1730）")
@SuppressWarnings("checkstyle:MethodName")
class ResponseCacheUserIsolationTest {

    private static final String TENANT = "tenant-a";
    private static final String MODEL = "gpt-4";

    private ResponseCacheProperties properties;
    private CacheStore cacheStore;
    private ResponseCacheService service;

    @BeforeEach
    void setUp() {
        properties = new ResponseCacheProperties();
        properties.setEnabled(true);
        cacheStore = mock(CacheStore.class);
        service = new ResponseCacheService(cacheStore, properties, null);
    }

    @Test
    @DisplayName("缺省、空白、未知值都等价于 optional，且与旧三参键一致")
    void defaultScopeEqualsLegacyKey() {
        ChatDTO.Request request = chat("你好", "user-a");
        String optional = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, request,
                ResponseCacheKeyBuilder.ISOLATION_OPTIONAL);

        assertEquals(optional, ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, request));
        assertEquals(optional, ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, request, null));
        assertEquals(optional, ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, request, "   "));
        assertEquals(optional, ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, request, "tenant"));
    }

    @Test
    @DisplayName("optional 下不同 user 不串键，缺 user 与带 user 也不同")
    void optionalSeparatesUsers() {
        String userA = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "user-a"),
                ResponseCacheKeyBuilder.ISOLATION_OPTIONAL);
        String userB = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "user-b"),
                ResponseCacheKeyBuilder.ISOLATION_OPTIONAL);
        String noUser = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", null),
                ResponseCacheKeyBuilder.ISOLATION_OPTIONAL);

        assertNotNull(userA);
        assertNotEquals(userA, userB);
        assertNotEquals(userA, noUser);
    }

    @Test
    @DisplayName("strict 下缺 user 返回 null（不写不读），带 user 正常建键")
    void strictRequiresUser() {
        assertNull(ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", null),
                ResponseCacheKeyBuilder.ISOLATION_STRICT));
        assertNull(ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "  "),
                ResponseCacheKeyBuilder.ISOLATION_STRICT));
        assertEquals(
                ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "user-a"),
                        ResponseCacheKeyBuilder.ISOLATION_OPTIONAL),
                ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "user-a"),
                        ResponseCacheKeyBuilder.ISOLATION_STRICT));
    }

    @Test
    @DisplayName("off 下忽略 user，同租户键共享")
    void offIgnoresUser() {
        String userA = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "user-a"),
                ResponseCacheKeyBuilder.ISOLATION_OFF);
        String userB = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "user-b"),
                ResponseCacheKeyBuilder.ISOLATION_OFF);
        String noUser = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", null),
                ResponseCacheKeyBuilder.ISOLATION_OFF);

        assertNotNull(userA);
        assertEquals(userA, userB);
        assertEquals(userA, noUser);
    }

    @Test
    @DisplayName("embedding 的 user 段同样受隔离档位控制")
    void embeddingRespectsIsolation() {
        EmbeddingDTO.Request request = embedding("text-embedding-3-small", "user-a");
        String optional = ResponseCacheKeyBuilder.build(TENANT, ServiceType.embedding, request,
                ResponseCacheKeyBuilder.ISOLATION_OPTIONAL);

        assertNotNull(optional);
        // strict 下带 user 与 optional 同键（同一实现路径）
        assertEquals(optional, ResponseCacheKeyBuilder.build(TENANT, ServiceType.embedding, request,
                ResponseCacheKeyBuilder.ISOLATION_STRICT));
        // off 忽略 user：键与 optional 不同，且不同 user 之间相同
        String off = ResponseCacheKeyBuilder.build(TENANT, ServiceType.embedding, request,
                ResponseCacheKeyBuilder.ISOLATION_OFF);
        assertNotEquals(optional, off);
        assertEquals(off, ResponseCacheKeyBuilder.build(TENANT, ServiceType.embedding,
                embedding("text-embedding-3-small", "user-b"), ResponseCacheKeyBuilder.ISOLATION_OFF));
    }

    @Test
    @DisplayName("隔离档位归一：大小写不敏感，非法值回落 optional")
    void normalizeIsolation() {
        assertEquals(ResponseCacheKeyBuilder.ISOLATION_STRICT, ResponseCacheKeyBuilder.normalizeIsolation("STRICT"));
        assertEquals(ResponseCacheKeyBuilder.ISOLATION_OFF, ResponseCacheKeyBuilder.normalizeIsolation(" Off "));
        assertEquals(ResponseCacheKeyBuilder.ISOLATION_OPTIONAL, ResponseCacheKeyBuilder.normalizeIsolation("tenant"));
        assertEquals(ResponseCacheKeyBuilder.ISOLATION_OPTIONAL, ResponseCacheKeyBuilder.normalizeIsolation(null));
    }

    @Test
    @DisplayName("#1824: rerank 无 user 字段：strict 恒无键，optional/off 共享同键")
    void rerankRespectsIsolation() {
        RerankDTO.Request request = new RerankDTO.Request("rerank-model", "问题",
                List.of("文档A", "文档B"), 2, false, null);

        String optional = ResponseCacheKeyBuilder.build(TENANT, ServiceType.rerank, request,
                ResponseCacheKeyBuilder.ISOLATION_OPTIONAL);
        String off = ResponseCacheKeyBuilder.build(TENANT, ServiceType.rerank, request,
                ResponseCacheKeyBuilder.ISOLATION_OFF);
        String strict = ResponseCacheKeyBuilder.build(TENANT, ServiceType.rerank, request,
                ResponseCacheKeyBuilder.ISOLATION_STRICT);

        assertNotNull(optional);
        assertEquals(optional, off);
        assertNull(strict, "rerank 请求无 user 字段，strict 下不能建键");
    }

    @Test
    @DisplayName("strict 下缺 user：服务层不产生键，因此不写缓存")
    void strictWithoutUserSkipsStore() {
        properties.setUserIsolation(ResponseCacheKeyBuilder.ISOLATION_STRICT);
        ChatDTO.Request request = chat("你好", null);

        String key = service.buildKey(TENANT, ServiceType.chat, request);
        assertNull(key);

        service.store(key, Map.of("ok", true));
        verify(cacheStore, never()).put(anyString(), any(), any());
    }

    @Test
    @DisplayName("optional 下缺 user：服务层照常建键并写入")
    void optionalWithoutUserStores() {
        ChatDTO.Request request = chat("你好", null);
        String key = service.buildKey(TENANT, ServiceType.chat, request);

        assertNotNull(key);
        service.store(key, Map.of("ok", true));
        verify(cacheStore).put(anyString(), any(), any());
    }

    @Test
    @DisplayName("配置键 jairouter.response-cache.user-isolation 可绑定，缺省 optional")
    void userIsolationBindsFromConfiguration() {
        ResponseCacheProperties defaults = new Binder(
                new MapConfigurationPropertySource(Map.of())).bindOrCreate(
                "jairouter.response-cache", ResponseCacheProperties.class);
        assertEquals(ResponseCacheKeyBuilder.ISOLATION_OPTIONAL, defaults.getUserIsolation());

        ResponseCacheProperties bound = new Binder(
                new MapConfigurationPropertySource(Map.of("jairouter.response-cache.user-isolation", "strict")))
                .bindOrCreate("jairouter.response-cache", ResponseCacheProperties.class);
        assertEquals(ResponseCacheKeyBuilder.ISOLATION_STRICT, bound.getUserIsolation());
    }

    @Test
    @DisplayName("键形状是黄金键：rc:{service}:{model}:{64 位小写十六进制}，且不含明文租户/user")
    void keyShapeIsGolden() {
        String key = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, chat("你好", "user-a"),
                ResponseCacheKeyBuilder.ISOLATION_OPTIONAL);
        String prefix = ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, MODEL);

        assertNotNull(key);
        assertTrue(key.matches("rc:chat:gpt-4:[0-9a-f]{64}"), "键形状漂移: " + key);
        assertFalse(key.contains(TENANT), "租户键不应以明文出现在缓存键中: " + key);
        assertFalse(key.contains("user-a"), "user 应以哈希形式入键: " + key);
        assertEquals(prefix, key.substring(0, prefix.length()), "前缀必须可由 buildPrefix 复现: " + key);
    }

    private ChatDTO.Request chat(final String content, final String user) {
        return new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", content, null)),
                false, 100, 0.0, null, null, null, null, null, user, null);
    }

    private EmbeddingDTO.Request embedding(final String model, final String user) {
        return new EmbeddingDTO.Request(model, "你好", "float", null, user, null);
    }
}
