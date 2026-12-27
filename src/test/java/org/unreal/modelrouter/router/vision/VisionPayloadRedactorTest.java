package org.unreal.modelrouter.router.vision;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.dto.ChatDTO;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V5a：视觉请求的记录副本脱敏测试。
 *
 * <p>只验证用于记录/历史的副本，不涉及转发给上游的原始请求。</p>
 */
@DisplayName("视觉请求记录副本脱敏")
class VisionPayloadRedactorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("OpenAI data URL：保留 mime 与长度，不保留 base64，不改原请求")
    void openAiDataUrlIsRedactedWithoutMutatingOriginal() throws Exception {
        final String raw = "data:image/png;base64,QUJDREVG";
        final ChatDTO.Request request = requestWithWire(List.of(
                wireMessage(Map.of("type", "image_url", "image_url", Map.of("url", raw)))));

        final String recorded = VisionPayloadRedactor.toRedactedJson(request, mapper);

        assertTrue(recorded.contains("describe this image"));
        assertTrue(recorded.contains("[image data:image/png;base64 8 chars]"));
        assertFalse(recorded.contains("QUJDREVG"));
        assertEquals(raw, originalImageUrl(request));
    }

    @Test
    @DisplayName("OpenAI http(s) URL：只保留 scheme/host/port/path")
    void openAiUrlDropsCredentialsQueryAndFragment() throws Exception {
        final String raw = "https://alice:topsecret@images.example.com:8443/cats/1.png"
                + "?token=TOKEN123#fragment-secret";
        final ChatDTO.Request request = requestWithWire(List.of(
                wireMessage(Map.of("type", "image_url", "image_url", Map.of("url", raw)))));

        final String recorded = VisionPayloadRedactor.toRedactedJson(request, mapper);

        assertTrue(recorded.contains("[image https://images.example.com:8443/cats/1.png]"));
        assertFalse(recorded.contains("alice"));
        assertFalse(recorded.contains("topsecret"));
        assertFalse(recorded.contains("TOKEN123"));
        assertFalse(recorded.contains("fragment-secret"));
        assertEquals(raw, originalImageUrl(request));
    }

    @Test
    @DisplayName("Claude base64 图片块：source.data 不落捕获副本")
    void claudeBase64ImageSourceIsRedactedWithoutMutatingOriginal() throws Exception {
        final Map<String, Object> source = new LinkedHashMap<>();
        source.put("type", "base64");
        source.put("media_type", "image/jpeg");
        source.put("data", "QUJDREVG");
        final Map<String, Object> image = new LinkedHashMap<>();
        image.put("type", "image");
        image.put("source", source);
        final Map<String, Object> transformed = Map.of("model", "claude-test",
                "messages", List.of(Map.of("role", "user", "content",
                        List.of(Map.of("type", "text", "text", "describe"),
                                image))));

        final String recorded = VisionPayloadRedactor.toRedactedJson(transformed, mapper);

        assertTrue(recorded.contains("[image data:image/jpeg;base64 8 chars]"));
        assertTrue(recorded.contains("describe"));
        assertFalse(recorded.contains("QUJDREVG"));
        assertEquals("QUJDREVG", source.get("data"));
    }

    @Test
    @DisplayName("Claude URL 图片块：token query 与 fragment 不进入记录")
    void claudeUrlImageSourceDropsSensitiveUrlParts() throws Exception {
        final Map<String, Object> transformed = Map.of("messages", List.of(Map.of(
                "role", "user", "content", List.of(Map.of(
                        "type", "image",
                        "source", Map.of("type", "url",
                                "url", "https://cdn.example.com/pic.jpg?token=SECRET#frag"))))));

        final String recorded = VisionPayloadRedactor.toRedactedJson(transformed, mapper);

        assertTrue(recorded.contains("[image https://cdn.example.com/pic.jpg]"));
        assertFalse(recorded.contains("SECRET"));
        assertFalse(recorded.contains("frag"));
    }

    @Test
    @DisplayName("OpenAI input_image 的字符串 URL 同样脱敏")
    void inputImageStringDataUrlIsRedacted() throws Exception {
        final ChatDTO.Request request = requestWithWire(List.of(
                wireMessage(Map.of("type", "input_image",
                        "image_url", "data:image/webp;base64,QUJDREVG"))));

        final String recorded = VisionPayloadRedactor.toRedactedJson(request, mapper);

        assertTrue(recorded.contains("[image data:image/webp;base64 8 chars]"));
        assertFalse(recorded.contains("QUJDREVG"));
    }

    @Test
    @DisplayName("畸形 data URL / 畸形 URL：永远不把剩余文本当作可记录内容")
    void malformedImageLocationsNeverLeakTail() throws Exception {
        final ChatDTO.Request dataRequest = requestWithWire(List.of(
                wireMessage(Map.of("type", "image_url",
                        "image_url", Map.of("url", "data:image/png;base64SECRETTAIL")))));
        final ChatDTO.Request urlRequest = requestWithWire(List.of(
                wireMessage(Map.of("type", "image_url",
                        "image_url", Map.of("url", "http://[bad?token=SECRETTAIL")))));

        final String dataRecorded = VisionPayloadRedactor.toRedactedJson(dataRequest, mapper);
        final String urlRecorded = VisionPayloadRedactor.toRedactedJson(urlRequest, mapper);

        assertTrue(dataRecorded.contains("[image data malformed]"));
        assertTrue(urlRecorded.contains("[image url]"));
        assertFalse(dataRecorded.contains("SECRETTAIL"));
        assertFalse(urlRecorded.contains("SECRETTAIL"));
    }

    @Test
    @DisplayName("纯文本请求的捕获副本保持原序列化结果（普通 URL 不被误改）")
    void plainTextPayloadIsUnchanged() throws Exception {
        final Map<String, Object> plain = new LinkedHashMap<>();
        plain.put("model", "gpt-4");
        plain.put("messages", List.of(Map.of("role", "user",
                "content", "see https://example.com/docs?page=2#intro")));
        plain.put("temperature", 0.2);

        assertEquals(mapper.writeValueAsString(plain),
                VisionPayloadRedactor.toRedactedJson(plain, mapper));
    }

    @Test
    @DisplayName("纯文本原始 JSON 字符串保持逐字不变")
    void plainRawJsonIsReturnedVerbatim() throws Exception {
        final String raw = "{ \"model\": \"gpt-4\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}] }";

        assertEquals(raw, VisionPayloadRedactor.toRedactedJson(raw, mapper));
    }

    @Test
    @DisplayName("恶意 MIME 不能越出占位符，记录只保留 image/*")
    void maliciousImageMediaTypesAreSanitized() throws Exception {
        final ChatDTO.Request dataRequest = requestWithWire(List.of(
                wireMessage(Map.of("type", "image_url",
                        "image_url", Map.of("url", "data:image/png]TOKEN123;base64,QUJD")))));
        final Map<String, Object> claudeImage = new LinkedHashMap<>();
        claudeImage.put("type", "image");
        claudeImage.put("source", Map.of("type", "base64",
                "media_type", "image/png;SECRET123", "data", "QUJD"));
        final Map<String, Object> transformed = Map.of("messages", List.of(Map.of(
                "role", "user", "content", List.of(claudeImage))));

        final String dataRecorded = VisionPayloadRedactor.toRedactedJson(dataRequest, mapper);
        final String claudeRecorded = VisionPayloadRedactor.toRedactedJson(transformed, mapper);

        assertTrue(dataRecorded.contains("[image data:image/*;base64 4 chars]"));
        assertTrue(claudeRecorded.contains("[image data:image/*;base64 4 chars]"));
        assertFalse(dataRecorded.contains("TOKEN123"));
        assertFalse(claudeRecorded.contains("SECRET123"));
    }

    @Test
    @DisplayName("仅 wireMessages 的 image_url 对象块判定为视觉请求")
    void visionRequestDetectionUsesStructuredWireImageOnly() {
        final ChatDTO.Request imageRequest = requestWithWire(List.of(
                wireMessage(Map.of("type", "image_url",
                        "image_url", Map.of("url", "https://example.com/a.png")))));
        final ChatDTO.Request textRequest = requestWithWire(List.of(
                wireMessage(Map.of("type", "text", "text", "image_url is only text"))));
        final ChatDTO.Request toolsOnly = new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "hi", null)),
                false, 128, 0.7, null, null, null, null, null, null, null, null,
                List.of(Map.of("type", "function",
                        "function", Map.of("name", "get_weather"))), null);

        assertTrue(VisionPayloadRedactor.isVisionRequest(imageRequest));
        assertFalse(VisionPayloadRedactor.isVisionRequest(textRequest));
        assertFalse(VisionPayloadRedactor.isVisionRequest(toolsOnly));
        assertFalse(VisionPayloadRedactor.isVisionRequest("not a dto"));
    }

    @Test
    @DisplayName("异常日志文本：有效与畸形的图片定位都只保留安全摘要")
    void sensitiveLogTextRedactsValidAndMalformedImageLocations() {
        final String raw = "bad request data:image/png;base64,QUJDREVG "
                + "https://cdn.example.com/a.png?token=TOPSECRET#frag "
                + "data:image/png;base64SECRETTAIL tail";

        final String redacted = VisionPayloadRedactor.redactSensitiveText(raw);

        assertTrue(redacted.contains("[image data:image/png;base64 8 chars]"));
        assertTrue(redacted.contains("[image https://cdn.example.com/a.png]"));
        assertTrue(redacted.contains("[image data malformed]"));
        assertTrue(redacted.contains("tail"));
        assertFalse(redacted.contains("QUJDREVG"));
        assertFalse(redacted.contains("TOPSECRET"));
        assertFalse(redacted.contains("frag"));
        assertFalse(redacted.contains("SECRETTAIL"));
    }

    @Test
    @DisplayName("异常日志文本：null、空串和无图片定位的普通文本保持原样")
    void sensitiveLogTextLeavesPlainTextUntouched() {
        assertNull(VisionPayloadRedactor.redactSensitiveText(null));
        assertEquals("", VisionPayloadRedactor.redactSensitiveText(""));
        assertEquals("field type mismatch", VisionPayloadRedactor.redactSensitiveText("field type mismatch"));
    }

    private static ChatDTO.Request requestWithWire(final List<Map<String, Object>> wireMessages) {
        final ChatDTO.Options options = ChatDTO.Options.builder().wireMessages(wireMessages).build();
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "describe this image", null)),
                false, 128, 0.7, null, null, null, null, null, null, options, null, null, null);
    }

    private static Map<String, Object> wireMessage(final Map<String, Object> part) {
        return Map.of("role", "user", "content", List.of(part));
    }

    @SuppressWarnings("unchecked")
    private static Object originalImageUrl(final ChatDTO.Request request) {
        final Map<String, Object> message = request.wireMessages().get(0);
        final List<Map<String, Object>> parts = (List<Map<String, Object>>) message.get("content");
        final Object imageUrl = parts.get(0).get("image_url");
        return imageUrl instanceof Map<?, ?> map ? map.get("url") : imageUrl;
    }
}
