package org.unreal.modelrouter.router.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.dto.EmbeddingDTO;
import org.unreal.modelrouter.common.dto.RerankDTO;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v2.9.9: ResponseCacheKeyBuilder 单元测试
 *
 * <p>验证：键稳定 / 字段序无关 / 空白归一 / user 入键 / 租户隔离 /
 * cacheSalt 绕过 / embedding+rerank 键。
 */
@DisplayName("ResponseCacheKeyBuilder 测试")
class ResponseCacheKeyBuilderTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final String MODEL = "gpt-4";

    @Test
    @DisplayName("相同请求生成相同键")
    void sameRequestProducesSameKey() {
        ChatDTO.Request first = chatRequest("你好");
        ChatDTO.Request second = chatRequest("你好");

        assertEquals(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, first),
                ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, second));
    }

    @Test
    @DisplayName("字段序无关: options 为空与 options 全 null 键相同")
    void nullOptionsAndEmptyOptionsProduceSameKey() {
        ChatDTO.Request noOptions = chatRequest("hello");
        ChatDTO.Request emptyOptions = new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, null,
                ChatDTO.Options.builder().build());

        assertEquals(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, noOptions),
                ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, emptyOptions));
    }

    @Test
    @DisplayName("字符串空白归一: 消息内容首尾空白不影响键")
    void whitespaceNormalized() {
        ChatDTO.Request trimmed = chatRequest("你好");
        ChatDTO.Request padded = chatRequest("  你好  ");

        assertEquals(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, trimmed),
                ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, padded));
    }

    @Test
    @DisplayName("user 入键: 相同请求不同 user 键不同")
    void userIncludedInKey() {
        ChatDTO.Request noUser = chatRequest("hello");
        ChatDTO.Request withUser = new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, "alice", null);

        assertNotEquals(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, noUser),
                ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, withUser));
    }

    @Test
    @DisplayName("租户隔离: 不同租户相同请求键不同")
    void differentTenantsDifferentKeys() {
        ChatDTO.Request request = chatRequest("hello");

        assertNotEquals(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, request),
                ResponseCacheKeyBuilder.build(TENANT_B, ServiceType.chat, request));
    }

    @Test
    @DisplayName("cacheSalt 非空时整体返回 null 表示绕过缓存")
    void cacheSaltBypassesCache() {
        ChatDTO.Request salted = new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, null,
                ChatDTO.Options.builder().cacheSalt("rotation-1").build());

        assertNull(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, salted));
    }

    @Test
    @DisplayName("#1923: stream_options.include_usage=true 入键，与缺省/false 请求键不同")
    void includeUsageIncludedInKey() {
        ChatDTO.Request withoutUsage = chatRequest("hello");
        ChatDTO.Request explicitFalse = new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, null, null,
                new ChatDTO.Request.StreamOptions(false));
        ChatDTO.Request withUsage = new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, null, null,
                new ChatDTO.Request.StreamOptions(true));

        String withoutUsageKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, withoutUsage);
        String explicitFalseKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, explicitFalse);
        String withUsageKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, withUsage);

        assertEquals(withoutUsageKey, explicitFalseKey, "缺省与显式 false 应同键（保持旧键兼容）");
        assertNotEquals(withoutUsageKey, withUsageKey, "include_usage=true 必须与缺省区分");
    }

    @Test
    @DisplayName("模型不同键不同")
    void differentModelsDifferentKeys() {
        ChatDTO.Request gpt4 = chatRequest("hello");
        ChatDTO.Request gpt35 = new ChatDTO.Request("gpt-3.5-turbo",
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, null, null);

        assertNotEquals(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, gpt4),
                ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, gpt35));
    }

    @Test
    @DisplayName("#1824: 模型名含 ':' 时前缀不互相误匹配，'%' 也一并转义")
    void modelWithColonDoesNotSharePrefix() {
        ChatDTO.Request base = chatRequest("hello");
        ChatDTO.Request colonModel = new ChatDTO.Request("gpt-4:latest",
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, null, null);

        String baseKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, base);
        String colonKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, colonModel);
        String basePrefix = ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, "gpt-4");
        String colonPrefix = ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, "gpt-4:latest");

        assertNotNull(baseKey);
        assertNotNull(colonKey);
        assertFalse(colonKey.startsWith(basePrefix),
                "按 gpt-4 失效不应命中 gpt-4:latest: " + colonKey);
        assertTrue(colonKey.startsWith(colonPrefix));
        assertTrue(colonPrefix.contains("gpt-4%3Alatest"));
        assertFalse(baseKey.startsWith(colonPrefix));
        assertNotEquals(ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, "a:b"),
                ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, "a%3Ab"),
                "转义需可逆，字面 %3A 与 ':' 不能撞前缀");
    }

    @Test
    @DisplayName("embedding 键: 稳定、input 顺序敏感、encodingFormat 入键")
    void embeddingKeyBehavior() {
        EmbeddingDTO.Request first = embeddingRequest("text-embedding-3-small",
                List.of("doc a", "doc b"), "float");
        EmbeddingDTO.Request same = embeddingRequest("text-embedding-3-small",
                List.of("doc a", "doc b"), "float");
        EmbeddingDTO.Request reversed = embeddingRequest("text-embedding-3-small",
                List.of("doc b", "doc a"), "float");
        EmbeddingDTO.Request base64 = embeddingRequest("text-embedding-3-small",
                List.of("doc a", "doc b"), "base64");

        String keyFirst = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.embedding, first);
        assertEquals(keyFirst, ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.embedding, same));
        assertNotEquals(keyFirst, ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.embedding, reversed));
        assertNotEquals(keyFirst, ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.embedding, base64));
    }

    @Test
    @DisplayName("embedding cacheSalt 非空时返回 null")
    void embeddingCacheSaltBypassesCache() {
        EmbeddingDTO.Request salted = new EmbeddingDTO.Request("text-embedding-3-small",
                "hello", null, null, null,
                EmbeddingDTO.Options.builder().cacheSalt("salt").build());

        assertNull(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.embedding, salted));
    }

    @Test
    @DisplayName("rerank 键: 稳定且 query/documents/topN/returnDocuments 参与")
    void rerankKeyBehavior() {
        RerankDTO.Request first = rerankRequest("rerank-model", "什么是缓存",
                List.of("缓存说明A", "缓存说明B"), 3, false);
        RerankDTO.Request same = rerankRequest("rerank-model", "什么是缓存",
                List.of("缓存说明A", "缓存说明B"), 3, false);
        RerankDTO.Request differentQuery = rerankRequest("rerank-model", "另一个问题",
                List.of("缓存说明A", "缓存说明B"), 3, false);
        RerankDTO.Request differentTopN = rerankRequest("rerank-model", "什么是缓存",
                List.of("缓存说明A", "缓存说明B"), 5, false);
        RerankDTO.Request returnDocs = rerankRequest("rerank-model", "什么是缓存",
                List.of("缓存说明A", "缓存说明B"), 3, true);

        String keyFirst = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.rerank, first);
        assertEquals(keyFirst, ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.rerank, same));
        assertNotEquals(keyFirst, ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.rerank, differentQuery));
        assertNotEquals(keyFirst, ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.rerank, differentTopN));
        assertNotEquals(keyFirst, ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.rerank, returnDocs));
    }

    @Test
    @DisplayName("P0 之外服务类型与 DTO 形态不匹配返回 null")
    void unsupportedServiceTypeReturnsNull() {
        ChatDTO.Request request = chatRequest("hello");

        assertNull(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.tts, request));
        assertNull(ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, "not-a-dto"));
    }

    @Test
    @DisplayName("键为三段式 rc:{serviceType}:{model}:{sha256} 且不含明文内容")
    void keyIsThreeSegmentFormat() {
        ChatDTO.Request request = chatRequest("sensitive-content-不缓存明文");
        String key = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, request);

        assertNotNull(key);
        assertTrue(key.startsWith("rc:chat:" + MODEL + ":"),
                "键应以 rc:chat:gpt-4: 开头，实际=" + key);
        // 提取 sha256 段
        String prefix = "rc:chat:" + MODEL + ":";
        String sha = key.substring(prefix.length());
        assertEquals(64, sha.length());
        assertTrue(sha.matches("[0-9a-f]{64}"), "SHA-256 段应为 64 位十六进制");
        assertTrue(!key.contains("sensitive-content"));
    }

    @Test
    @DisplayName("buildPrefix 生成正确前缀")
    void buildPrefixProducesCorrectPrefix() {
        assertEquals("rc:chat:", ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, null));
        assertEquals("rc:chat:gpt-4:", ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, "gpt-4"));
        assertEquals("rc:embedding:", ResponseCacheKeyBuilder.buildPrefix(ServiceType.embedding, null));
        assertEquals("rc:rerank:model-x:", ResponseCacheKeyBuilder.buildPrefix(ServiceType.rerank, "model-x"));
    }

    @Test
    @DisplayName("键前缀可用于按服务/模型失效")
    void keyPrefixMatchesForInvalidation() {
        ChatDTO.Request request = chatRequest("hello");
        String key = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat, request);

        assertNotNull(key);
        assertTrue(key.startsWith(ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, null)),
                "键应匹配服务类型前缀");
        assertTrue(key.startsWith(ResponseCacheKeyBuilder.buildPrefix(ServiceType.chat, MODEL)),
                "键应匹配服务类型+模型前缀");
    }

    @Test
    @DisplayName("#722: include_stop_str_in_output / ignore_eos 改变输出形状，必须换键")
    void outputChangingOptionsArePartOfKey() {
        String baselineKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder().build()));
        String keepStopString = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder().includeStopStrInOutput(true).build()));
        String dropStopString = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder().includeStopStrInOutput(false).build()));
        String ignoreEos = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder().ignoreEos(true).build()));
        String respectEos = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder().ignoreEos(false).build()));

        assertNotEquals(baselineKey, keepStopString, "include_stop_str_in_output 未入键");
        assertNotEquals(keepStopString, dropStopString, "include_stop_str_in_output 真假共用一键");
        assertNotEquals(baselineKey, ignoreEos, "ignore_eos 未入键");
        assertNotEquals(ignoreEos, respectEos, "ignore_eos 真假共用一键");
    }

    @Test
    @DisplayName("#722: 元数据字段（requestId/priority/prefixCacheHash/enablePrefixCaching）不入键")
    void metadataOptionsAreNotPartOfKey() {
        String baselineKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder().build()));
        String metadataKey = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder()
                        .requestId("req-1")
                        .priority(7)
                        .prefixCacheHash("hash-1")
                        .enablePrefixCaching(true)
                        .build()));

        assertEquals(baselineKey, metadataKey);
    }

    @Test
    @DisplayName("#722 守卫: Options 的每个非元数据字段都必须参与缓存键")
    void everyNonMetadataOptionsFieldIsPartOfKey() throws IllegalAccessException {
        Set<String> metadata = Set.of("priority", "requestId", "cacheSalt",
                "prefixCacheHash", "enablePrefixCaching");
        String baseline = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                requestWithOptions(ChatDTO.Options.builder().build()));
        List<String> missing = new ArrayList<>();
        for (Field field : ChatDTO.Options.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    || Modifier.isTransient(field.getModifiers())
                    || metadata.contains(field.getName())) {
                continue;
            }
            ChatDTO.Options options = ChatDTO.Options.builder().build();
            field.setAccessible(true);
            field.set(options, sampleValue(field.getType()));
            String key = ResponseCacheKeyBuilder.build(TENANT_A, ServiceType.chat,
                    requestWithOptions(options));
            if (baseline.equals(key)) {
                missing.add(field.getName());
            }
        }
        assertTrue(missing.isEmpty(),
                "以下 Options 字段未参与缓存键（新增字段请补进 putChatOptions）: " + missing);
    }

    private Object sampleValue(final Class<?> type) {
        if (type == Boolean.class || type == boolean.class) {
            return Boolean.TRUE;
        }
        if (type == Integer.class || type == int.class) {
            return 7;
        }
        if (type == Double.class || type == double.class) {
            return 0.5d;
        }
        if (type == String.class) {
            return "guard-sample";
        }
        if (List.class.isAssignableFrom(type)) {
            return List.of("guard-sample");
        }
        if (Map.class.isAssignableFrom(type)) {
            return Map.of("guardKey", "guard-sample");
        }
        return "guard-sample";
    }

    private ChatDTO.Request requestWithOptions(final ChatDTO.Options options) {
        return new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 100, 0.0, null, null, null, null, null, null, options);
    }

    private ChatDTO.Request chatRequest(final String content) {
        return new ChatDTO.Request(MODEL,
                List.of(new ChatDTO.Message("user", content, null)),
                false, 100, 0.0, null, null, null, null, null, null, null);
    }

    private EmbeddingDTO.Request embeddingRequest(final String model, final Object input,
                                                  final String encodingFormat) {
        return new EmbeddingDTO.Request(model, input, encodingFormat, null, null, null);
    }

    private RerankDTO.Request rerankRequest(final String model, final String query,
                                            final List<String> documents, final Integer topN,
                                            final Boolean returnDocuments) {
        return new RerankDTO.Request(model, query, documents, topN, returnDocuments, null);
    }
}
