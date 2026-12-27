package org.unreal.modelrouter.router.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * V5a：图片请求的精确缓存键回归。
 */
@DisplayName("视觉请求精确缓存键")
class VisionExactCacheKeyTest {

    private static final String TENANT = "tenant-vision";

    @Test
    @DisplayName("同图请求生成同一个精确缓存键")
    void identicalImageRequestsShareExactKey() {
        final String key1 = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat,
                imageRequest("data:image/png;base64,QUJDREVG"));
        final String key2 = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat,
                imageRequest("data:image/png;base64,QUJDREVG"));

        assertEquals(key1, key2);
    }

    @Test
    @DisplayName("不同图片内容生成不同精确缓存键")
    void differentImagePayloadsHaveDifferentExactKeys() {
        final String key1 = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat,
                imageRequest("data:image/png;base64,QUJDREVG"));
        final String key2 = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat,
                imageRequest("data:image/png;base64,QUJDREVH"));

        assertNotEquals(key1, key2);
    }

    @Test
    @DisplayName("仅图片 URL query 不同也生成不同精确缓存键")
    void differentImageUrlQueriesHaveDifferentExactKeys() {
        final String key1 = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat,
                imageRequest("https://images.example.com/cat.png?token=one"));
        final String key2 = ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat,
                imageRequest("https://images.example.com/cat.png?token=two"));

        assertNotEquals(key1, key2);
    }

    @Test
    @DisplayName("纯文本请求的精确缓存键仍随消息内容变化")
    void plainTextRequestsKeepLegacyKeyBehavior() {
        final ChatDTO.Request first = plainRequest("first");
        final ChatDTO.Request same = plainRequest("first");
        final ChatDTO.Request different = plainRequest("second");

        assertEquals(ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, first),
                ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, same));
        assertNotEquals(ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, first),
                ResponseCacheKeyBuilder.build(TENANT, ServiceType.chat, different));
    }

    private static ChatDTO.Request plainRequest(final String content) {
        final ChatDTO.Options options = ChatDTO.Options.builder().build();
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", content, null)),
                false, 128, 0.0, null, null, null, null, null, null, options, null, null, null);
    }

    private static ChatDTO.Request imageRequest(final String url) {
        final ChatDTO.Options options = ChatDTO.Options.builder()
                .wireMessages(List.of(Map.of("role", "user", "content", List.of(
                        Map.of("type", "text", "text", "what is in this image?"),
                        Map.of("type", "image_url", "image_url", Map.of("url", url))))))
                .build();
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "what is in this image?", null)),
                false, 128, 0.0, null, null, null, null, null, null, options, null, null, null);
    }
}
