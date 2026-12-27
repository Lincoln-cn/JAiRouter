package org.unreal.modelrouter.common.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.JacksonConfig;
import org.unreal.modelrouter.router.capability.Capability;
import org.unreal.modelrouter.router.capability.CapabilityInference;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@DisplayName("V1 OpenAI 兼容入口图片输入解析与校验")
class ChatVisionInputDeserializationTest {

    private static final ObjectMapper MAPPER = new JacksonConfig().objectMapper();
    private static final String IMAGE_SECRET = "U0VDUkVUX0lNQUdF";
    private static final String URL_SECRET = "SIGNED_SECRET";
    private static final String PNG = "data:image/png;base64,aGVsbG8=";
    private static final String JPEG = "data:image/jpeg;base64,QUJD";
    private static final String WEBP = "data:image/webp;base64,QUJDRA==";
    private static final String GIF = "data:image/gif;base64,QUJDREU=";
    private static final String SIGNED_URL = "https://img.example.test/a.png?token=SIGNED_SECRET&size=2";

    private static ChatDTO.Request read(final String json) {
        return MAPPER.readValue(json, ChatDTO.Request.class);
    }

    private static String request(final String messageJson) {
        return "{\"model\":\"vision-model\",\"messages\":[" + messageJson + "]}";
    }

    private static String message(final String role, final String contentJson) {
        return "{\"role\":\"" + role + "\",\"content\":" + contentJson + "}";
    }

    private static String userRequest(final String contentJson) {
        return request(message("user", contentJson));
    }

    private static Map<String, Object> textPart(final String text) {
        return Map.of("type", "text", "text", text);
    }

    private static Map<String, Object> imagePart(final String url, final String detail) {
        final Map<String, Object> imageUrl = detail == null
                ? Map.of("url", url)
                : Map.of("url", url, "detail", detail);
        return Map.of("type", "image_url", "image_url", imageUrl);
    }

    private static void assertRejected(final String json, final String expected, final String... forbidden) {
        final Throwable thrown = catchThrowable(() -> read(json));
        assertThat(thrown).as("应拒绝非法请求: %s", json).isNotNull();
        Throwable root = thrown;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        assertThat(root).hasMessageContaining(expected);
        for (final String secret : forbidden) {
            assertThat(root.getMessage()).doesNotContain(secret);
        }
    }

    @Test
    @DisplayName("V1-DTO-001: 纯文本保留既有顶层字段、options 与 messages 视图，wireMessages 为 null")
    void pureTextRequestPreservesExistingFieldsAndLeavesWireNull() {
        final ChatDTO.Request request = read("""
                {
                  "model": "text-model",
                  "messages": [
                    {"role": "system", "content": "be concise"},
                    {"role": "user", "name": "alice", "content": "hello"}
                  ],
                  "stream": true,
                  "max_tokens": 321,
                  "temperature": 0.4,
                  "top_p": 0.9,
                  "top_k": 40,
                  "frequency_penalty": 0.1,
                  "presence_penalty": 0.2,
                  "stop": ["END", "STOP"],
                  "user": "u-1",
                  "stream_options": {"include_usage": true},
                  "tools": [{"type": "function", "function": {"name": "lookup"}}],
                  "tool_choice": "auto",
                  "options": {"n": 2, "seed": 7}
                }
                """);

        assertThat(request.model()).isEqualTo("text-model");
        assertThat(request.messages()).containsExactly(
                new ChatDTO.Message("system", "be concise", null),
                new ChatDTO.Message("user", "hello", "alice"));
        assertThat(request.stream()).isTrue();
        assertThat(request.maxTokens()).isEqualTo(321);
        assertThat(request.temperature()).isEqualTo(0.4);
        assertThat(request.topP()).isEqualTo(0.9);
        assertThat(request.topK()).isEqualTo(40);
        assertThat(request.frequencyPenalty()).isEqualTo(0.1);
        assertThat(request.presencePenalty()).isEqualTo(0.2);
        assertThat(request.stop()).isEqualTo(List.of("END", "STOP"));
        assertThat(request.user()).isEqualTo("u-1");
        assertThat(request.includeUsage()).isTrue();
        assertThat(request.tools()).hasSize(1);
        assertThat(request.toolChoice()).isEqualTo("auto");
        assertThat(request.options().getN()).isEqualTo(2);
        assertThat(request.options().getSeed()).isEqualTo(7);
        assertThat(request.wireMessages()).isNull();
    }

    @Test
    @DisplayName("V1-DTO-002: 仅 text 块的数组归一为换行拼接的文本视图，不生成 wireMessages")
    void textOnlyArrayJoinsTextAndLeavesWireNull() {
        final ChatDTO.Request request = read(userRequest(
                "[{\"type\":\"text\",\"text\":\"first\"},{\"type\":\"text\",\"text\":\"second\"}]"));

        assertThat(request.messages().get(0).content()).isEqualTo("first\nsecond");
        assertThat(request.wireMessages()).isNull();
    }

    @Test
    @DisplayName("V1-DTO-003: data URL 接受 png/jpeg/webp/gif 四种白名单 mime")
    void acceptsFourSupportedDataImageMimeTypes() {
        final List<String> urls = List.of(
                "data:image/png;base64,aGVsbG8=",
                "data:image/jpeg;base64,QUJD",
                "data:image/webp;base64,QUJDRA==",
                "data:image/gif;base64,QUJDREU=");

        for (final String url : urls) {
            final ChatDTO.Request request = read(userRequest("[{\"type\":\"image_url\","
                    + "\"image_url\":{\"url\":\"" + url + "\"}}]"));

            assertThat(request.wireMessages()).containsExactly(
                    Map.of("role", "user", "content", List.of(imagePart(url, null))));
            assertThat(request.messages().get(0).content()).isEmpty();
        }
    }

    @Test
    @DisplayName("V1-DTO-004: http/https 图片只透传字符串，不重写查询串")
    void acceptsHttpImageUrlsVerbatim() {
        final List<String> urls = List.of(
                "http://img.example.test/a.png",
                "https://img.example.test/a.png?token=SIGNED_SECRET&size=2");

        for (final String url : urls) {
            final ChatDTO.Request request = read(userRequest("[{\"type\":\"image_url\","
                    + "\"image_url\":{\"url\":\"" + url + "\"}}]"));

            assertThat(request.wireMessages()).containsExactly(
                    Map.of("role", "user", "content", List.of(imagePart(url, null))));
        }
    }

    @Test
    @DisplayName("V1-DTO-005: 多消息图文混排保序；detail 原样透传/缺省不补；纯文本消息在 wire 保持字符串")
    void mixedMessagesPreserveOrderAndDetails() {
        final ChatDTO.Request request = read("""
                {
                  "model": "vision-model",
                  "messages": [
                    {"role": "system", "name": "policy", "content": "rules"},
                    {"role": "user", "name": "alice", "content": [
                      {"type": "text", "text": "first"},
                      {"type": "image_url", "image_url": {"url": "data:image/png;base64,aGVsbG8=", "detail": "high"}},
                      {"type": "image_url", "image_url": {"url": "https://img.example.test/a.png?token=SIGNED_SECRET&size=2", "detail": "auto"}}
                    ]},
                    {"role": "assistant", "content": "ack"},
                    {"role": "user", "content": [
                      {"type": "image_url", "image_url": {"url": "data:image/gif;base64,QUJDREU="}},
                      {"type": "text", "text": "second"},
                      {"type": "text", "text": "more"},
                      {"type": "image_url", "image_url": {"url": "data:image/webp;base64,QUJDRA==", "detail": "low"}}
                    ]}
                  ]
                }
                """);

        assertThat(request.messages()).extracting(ChatDTO.Message::content)
                .containsExactly("rules", "first", "ack", "second\nmore");
        assertThat(request.wireMessages()).containsExactly(
                Map.of("role", "system", "name", "policy", "content", "rules"),
                Map.of("role", "user", "name", "alice", "content", List.of(
                        textPart("first"),
                        imagePart(PNG, "high"),
                        imagePart(SIGNED_URL, "auto"))),
                Map.of("role", "assistant", "content", "ack"),
                Map.of("role", "user", "content", List.of(
                        imagePart(GIF, null),
                        textPart("second"),
                        textPart("more"),
                        imagePart(WEBP, "low"))));
    }

    @Test
    @DisplayName("V1-DTO-006: 纯图消息文本视图为空串，wire 仍保留完整图片块")
    void imageOnlyMessageProducesEmptyTextView() {
        final ChatDTO.Request request = read(userRequest(
                "[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + JPEG + "\"}}]"));

        assertThat(request.messages().get(0).content()).isEmpty();
        assertThat(request.wireMessages()).containsExactly(
                Map.of("role", "user", "content", List.of(imagePart(JPEG, null))));
    }

    @Test
    @DisplayName("V1-DTO-007: tools 与图片共存时保留 tools 并推断 TOOLS+VISION")
    void toolsDefinitionAndImageCoexist() {
        final ChatDTO.Request request = read("""
                {
                  "model": "vision-model",
                  "messages": [{"role": "user", "content": [
                    {"type": "text", "text": "看图后调用工具"},
                    {"type": "image_url", "image_url": {"url": "data:image/png;base64,aGVsbG8="}}
                  ]}],
                  "tools": [{"type": "function", "function": {"name": "lookup"}}],
                  "tool_choice": "auto"
                }
                """);

        assertThat(request.tools()).hasSize(1);
        assertThat(request.toolChoice()).isEqualTo("auto");
        assertThat(request.wireMessages()).hasSize(1);
        final Set<Capability> required = CapabilityInference.infer(ServiceType.chat, request);
        assertThat(required).containsExactly(Capability.TOOLS, Capability.VISION);
    }

    @Test
    @DisplayName("V1-DTO-007b: 仅图片数组经 V4 推断只产生 VISION，不依赖 tools")
    void imageOnlyRequestInfersVisionFromNormalizedWireMessages() {
        final ChatDTO.Request request = read(userRequest(
                "[{\"type\":\"text\",\"text\":\"看图\"},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + PNG + "\"}}]"));

        assertThat(CapabilityInference.infer(ServiceType.chat, request))
                .containsExactly(Capability.VISION);
    }

    @Test
    @DisplayName("V1-DTO-008: base64 data 允许设计口径内的空白字符")
    void acceptsWhitespaceInsideBase64Data() {
        final String url = "data:image/png;base64,QUJD\\nREU=";
        final ChatDTO.Request request = read(userRequest("[{\"type\":\"image_url\","
                + "\"image_url\":{\"url\":\"" + url + "\"}}]"));

        assertThat(request.wireMessages()).containsExactly(
                Map.of("role", "user", "content", List.of(imagePart("data:image/png;base64,QUJD\nREU=", null))));
    }

    @Test
    @DisplayName("V1-DTO-010: system 消息不允许图片块")
    void rejectsImageInSystemMessage() {
        assertRejected(request(message("system", "[{\"type\":\"image_url\",\"image_url\":"
                        + "{\"url\":\"" + SIGNED_URL + "\"}}]")),
                "image parts are only supported in user messages", "SIGNED_SECRET", "img.example.test");
    }

    @Test
    @DisplayName("V1-DTO-011: assistant 消息不允许图片块")
    void rejectsImageInAssistantMessage() {
        assertRejected(request(message("assistant", "[{\"type\":\"text\",\"text\":\"ok\"},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64," + IMAGE_SECRET + "\"}}]")),
                "image parts are only supported in user messages", IMAGE_SECRET);
    }

    @Test
    @DisplayName("V1-DTO-012: tool 消息不允许图片块")
    void rejectsImageInToolMessage() {
        assertRejected(request(message("tool", "[{\"type\":\"image_url\",\"image_url\":"
                        + "{\"url\":\"https://img.example.test/a.png?token=" + URL_SECRET + "\"}}]")),
                "image parts are only supported in user messages", URL_SECRET, "img.example.test");
    }

    @Test
    @DisplayName("V1-DTO-013: input_audio/file/video_url 与未知 part 只报类型，不回显载荷")
    void rejectsUnknownContentPartTypes() {
        for (final String type : List.of("input_audio", "file", "video_url", "audio_url", "unknown_part")) {
            final String content = "[{\"type\":\"" + type + "\",\"" + type + "\":{\"data\":\"" + IMAGE_SECRET + "\"}}]";
            assertRejected(userRequest(content),
                    "unsupported content part type: " + type, IMAGE_SECRET);
        }
    }

    @Test
    @DisplayName("V1-DTO-014: type 本身携带秘密样载荷时不回显")
    void rejectsUnsafePartTypeWithoutEchoingIt() {
        final String unsafeType = "data:image/png;base64," + IMAGE_SECRET;
        assertRejected(userRequest("[{\"type\":\"" + unsafeType + "\",\"data\":\"" + IMAGE_SECRET + "\"}]"),
                "unsupported content part type", IMAGE_SECRET);
    }

    @Test
    @DisplayName("V1-DTO-015: content 数组元素必须是对象")
    void rejectsNonObjectContentPart() {
        assertRejected(userRequest("[\"plain string\"]"), "content part must be an object");
    }

    @Test
    @DisplayName("V1-DTO-016: part 缺少 type 或 type 非非空字符串")
    void rejectsMissingOrInvalidPartType() {
        assertRejected(userRequest("[{\"text\":\"no type\"}]"), "content part type must be a non-empty string");
        assertRejected(userRequest("[{\"type\":42,\"text\":\"x\"}]"), "content part type must be a non-empty string");
        assertRejected(userRequest("[{\"type\":\"\"}]"), "content part type must be a non-empty string");
    }

    @Test
    @DisplayName("V1-DTO-017: text part 缺少有效 text 字段或 text 为空串")
    void rejectsMissingOrBlankTextPart() {
        assertRejected(userRequest("[{\"type\":\"text\"}]"), "text content part requires a non-empty string");
        assertRejected(userRequest("[{\"type\":\"text\",\"text\":5}]"), "text content part requires a non-empty string");
        assertRejected(userRequest("[{\"type\":\"text\",\"text\":\"\"}]"), "text content part requires a non-empty string");
    }

    @Test
    @DisplayName("V1-DTO-018: 空 content 数组被拒绝")
    void rejectsEmptyContentArray() {
        assertRejected(userRequest("[]"), "content must not be empty");
    }

    @Test
    @DisplayName("V1-DTO-019: content 既非字符串也非数组时被拒绝")
    void rejectsNonStringNonArrayContent() {
        assertRejected(userRequest("42"), "content must be a string or an array of content parts");
        assertRejected(userRequest("{\"type\":\"text\",\"text\":\"x\"}"),
                "content must be a string or an array of content parts");
    }

    @Test
    @DisplayName("V1-DTO-020: image_url 字段必须是对象")
    void rejectsImageUrlPartWithoutObjectImageUrl() {
        assertRejected(userRequest("[{\"type\":\"image_url\"}]"), "image_url must be an object");
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":\"data:image/png;base64," + IMAGE_SECRET + "\"}]"),
                "image_url must be an object", IMAGE_SECRET);
    }

    @Test
    @DisplayName("V1-DTO-021: image_url.url 必须是非空字符串")
    void rejectsMissingOrBlankImageUrl() {
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{}}]"), "image_url.url must be a non-empty string");
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"  \"}}]"),
                "image_url.url must be a non-empty string");
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":42}}]"),
                "image_url.url must be a non-empty string");
    }

    @Test
    @DisplayName("V1-DTO-022: data:image 不允许白名单外 mime，不回显数据")
    void rejectsUnsupportedDataImageMime() {
        final String svg = "data:image/svg+xml;base64," + IMAGE_SECRET;
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + svg + "\"}}]"),
                "unsupported image media type", IMAGE_SECRET, "svg+xml");
        final String bmp = "data:image/bmp;base64," + IMAGE_SECRET;
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + bmp + "\"}}]"),
                "unsupported image media type", IMAGE_SECRET);
    }

    @Test
    @DisplayName("V1-DTO-023: 非 data:image 白名单前缀的 data URL 被拒绝")
    void rejectsMalformedOrNonImageDataUrl() {
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64\"}}]"),
                "image_url.url must use a supported data:image base64 URL");
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:text/plain;base64," + IMAGE_SECRET + "\"}}]"),
                "image_url.url must use a supported data:image base64 URL", IMAGE_SECRET);
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,\"}}]"),
                "invalid base64 data");
    }

    @Test
    @DisplayName("V1-DTO-024: data URL 的 base64 语法非法（字符/长度/填充/空数据）时拒绝且不回显")
    void rejectsInvalidBase64Data() {
        final List<String> invalidData = List.of(
                IMAGE_SECRET + "!",
                "A",
                "QUJD=",
                "====",
                "QU=J",
                " \\n\\t ");
        for (final String data : invalidData) {
            final String url = "data:image/png;base64," + data;
            assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + url + "\"}}]"),
                    "invalid base64 data", IMAGE_SECRET);
        }
    }

    @Test
    @DisplayName("V1-DTO-025: http(s) URL 无 host/含空白/相对地址时拒绝且不回显")
    void rejectsMalformedHttpImageUrl() {
        final String noHost = "https:///photo.png?token=" + URL_SECRET;
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + noHost + "\"}}]"),
                "image_url.url must be a valid absolute http(s) URL", URL_SECRET);
        final String withSpace = "https://img.example.test/photo " + URL_SECRET + ".png";
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + withSpace + "\"}}]"),
                "image_url.url must be a valid absolute http(s) URL", URL_SECRET, "img.example.test");
        final String relative = "//img.example.test/photo.png?token=" + URL_SECRET;
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + relative + "\"}}]"),
                "image_url.url must use a supported data:image or http(s) URL", URL_SECRET, "img.example.test");
    }

    @Test
    @DisplayName("V1-DTO-026: 非 http(s) scheme 被拒绝且不回显")
    void rejectsUnsupportedUrlScheme() {
        final String url = "ftp://secret.example.test/photo.png?token=" + URL_SECRET;
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + url + "\"}}]"),
                "image_url.url must use a supported data:image or http(s) URL", URL_SECRET, "secret.example.test");
    }

    @Test
    @DisplayName("V1-DTO-027: detail 提供时须为字符串，原样透传；null 视为缺省")
    void validatesDetailShape() {
        assertRejected(userRequest("[{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + PNG + "\",\"detail\":42}}]"),
                "image_url.detail must be a string");
        final ChatDTO.Request request = read(userRequest("[{\"type\":\"image_url\",\"image_url\":"
                + "{\"url\":\"" + PNG + "\",\"detail\":null}}]"));
        assertThat(request.wireMessages()).containsExactly(
                Map.of("role", "user", "content", List.of(imagePart(PNG, null))));
    }
}
