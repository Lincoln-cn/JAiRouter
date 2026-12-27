package org.unreal.modelrouter.router.adapter.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * v3.12 V3：Claude 出口把 OpenAI wire content 中的 image_url 转成 Anthropic image 块。
 */
@DisplayName("v3.12 V3 Claude 视觉输入转换")
class ClaudeAdapterVisionTest {

    private ObjectMapper objectMapper;
    private ClaudeAdapter adapter;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        final AdapterContext context = Mockito.mock(AdapterContext.class);
        when(context.getObjectMapper()).thenReturn(objectMapper);
        final RequestProcessingSupport requestSupport = Mockito.mock(RequestProcessingSupport.class);
        final ResponseTransformer responseTransformer = Mockito.mock(ResponseTransformer.class);
        lenient().when(requestSupport.getResponseTransformer()).thenReturn(responseTransformer);
        lenient().when(responseTransformer.adaptModelName(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        adapter = new ClaudeAdapter(context,
                requestSupport,
                Mockito.mock(ResilienceSupport.class),
                Mockito.mock(OpenAiRequestTransformer.class),
                Mockito.mock(OpenAiResponseTransformer.class));
    }

    private ChatDTO.Request requestWithWireMessages(final List<Map<String, Object>> wireMessages) {
        final ChatDTO.Options options = ChatDTO.Options.builder()
                .wireMessages(wireMessages)
                .build();
        return new ChatDTO.Request("claude-3-opus-20240229",
                List.of(new ChatDTO.Message("user", "fallback-text", null)),
                false, 1000, null, null, null, null, null, null, null, options,
                null, null, null);
    }

    private JsonNode transform(final List<Map<String, Object>> wireMessages) {
        final Object result = adapter.transformRequest(requestWithWireMessages(wireMessages), "claude");
        return objectMapper.valueToTree(result);
    }

    private static List<Map<String, Object>> userContent(final Object content) {
        return List.of(Map.of("role", "user", "content", content));
    }

    private static Map<String, Object> textPart(final String text) {
        return Map.of("type", "text", "text", text);
    }

    private static Map<String, Object> imageUrlPart(final String url) {
        return Map.of("type", "image_url", "image_url", Map.of("url", url, "detail", "high"));
    }

    @Test
    @DisplayName("data URL 图片转换为 Anthropic base64 image，detail 被丢弃")
    void dataUrlImageBecomesAnthropicBase64Image() {
        final JsonNode json = transform(userContent(List.of(
                textPart("describe this"), imageUrlPart("data:image/png;base64,iVBORw0KGgo="))));

        final JsonNode content = json.get("messages").get(0).get("content");
        assertThat(content.isArray()).isTrue();
        assertThat(content.size()).isEqualTo(2);
        assertThat(content.get(0).get("type").asText()).isEqualTo("text");
        assertThat(content.get(0).get("text").asText()).isEqualTo("describe this");

        final JsonNode image = content.get(1);
        assertThat(image.get("type").asText()).isEqualTo("image");
        assertThat(image.has("detail")).isFalse();
        assertThat(image.get("source").get("type").asText()).isEqualTo("base64");
        assertThat(image.get("source").get("media_type").asText()).isEqualTo("image/png");
        assertThat(image.get("source").get("data").asText()).isEqualTo("iVBORw0KGgo=");
    }

    @Test
    @DisplayName("png/jpeg/webp/gif 四种允许的 MIME 都转换为 base64 image")
    void allAllowedDataMimeTypesAreSupported() {
        for (final String mediaType : List.of("image/png", "image/jpeg", "image/webp", "image/gif")) {
            final JsonNode json = transform(userContent(
                    List.of(imageUrlPart("data:" + mediaType + ";base64,iVBORw0KGgo="))));

            final JsonNode source = json.get("messages").get(0).get("content").get(0).get("source");
            assertThat(source.get("type").asText()).isEqualTo("base64");
            assertThat(source.get("media_type").asText()).isEqualTo(mediaType);
            assertThat(source.get("data").asText()).isEqualTo("iVBORw0KGgo=");
        }
    }

    @Test
    @DisplayName("data URL 允许首尾空白、大写媒体类型与 base64 中空白，输出保持规范")
    void dataUrlNormalizesWhitespaceAndMimeCase() {
        final JsonNode json = transform(userContent(
                List.of(imageUrlPart("  data:image/JPEG;base64, iVBORw0K\n Ggo=  "))));

        final JsonNode source = json.get("messages").get(0).get("content").get(0).get("source");
        assertThat(source.get("type").asText()).isEqualTo("base64");
        assertThat(source.get("media_type").asText()).isEqualTo("image/jpeg");
        assertThat(source.get("data").asText()).isEqualTo("iVBORw0KGgo=");
    }

    @Test
    @DisplayName("http/https 图片 URL 原样映射为 Anthropic url source（不解引用、不泄露为 data）")
    void httpAndHttpsUrlsBecomeAnthropicUrlSource() {
        for (final String url : List.of("https://images.example.test/a.png?x=1", "http://images.example.test/b.jpg")) {
            final JsonNode json = transform(userContent(List.of(imageUrlPart(url))));

            final JsonNode image = json.get("messages").get(0).get("content").get(0);
            assertThat(image.get("type").asText()).isEqualTo("image");
            assertThat(image.has("detail")).isFalse();
            final JsonNode source = image.get("source");
            assertThat(source.get("type").asText()).isEqualTo("url");
            assertThat(source.get("url").asText()).isEqualTo(url);
            assertThat(source.has("media_type")).isFalse();
            assertThat(source.has("data")).isFalse();
        }
    }

    @Test
    @DisplayName("text / image_url 混合内容保持原始块顺序")
    void mixedBlocksPreserveOrder() {
        final JsonNode json = transform(userContent(List.of(
                textPart("first"),
                imageUrlPart("https://images.example.test/mid.png"),
                textPart("last"))));

        final JsonNode content = json.get("messages").get(0).get("content");
        assertThat(content.size()).isEqualTo(3);
        assertThat(content.get(0).get("type").asText()).isEqualTo("text");
        assertThat(content.get(0).get("text").asText()).isEqualTo("first");
        assertThat(content.get(1).get("type").asText()).isEqualTo("image");
        assertThat(content.get(1).get("source").get("url").asText()).isEqualTo("https://images.example.test/mid.png");
        assertThat(content.get(2).get("type").asText()).isEqualTo("text");
        assertThat(content.get(2).get("text").asText()).isEqualTo("last");
    }

    @Test
    @DisplayName("多个 user 消息里的图片各自转换，wire 内容优先于扁平 fallback")
    void multipleMessagesConvertTheirImagesAndPreferWireContent() {
        final List<Map<String, Object>> wireMessages = List.of(
                Map.of("role", "user", "content", List.of(imageUrlPart("data:image/gif;base64,iVBORw0KGgo="))),
                Map.of("role", "assistant", "content", List.of(textPart("我已看过图片"))),
                Map.of("role", "user", "content", List.of(textPart("继续"), imageUrlPart("https://images.example.test/x.webp"))));

        final JsonNode json = transform(wireMessages);

        final JsonNode messages = json.get("messages");
        assertThat(messages.size()).isEqualTo(3);
        assertThat(messages.get(0).get("content").get(0).get("type").asText()).isEqualTo("image");
        assertThat(messages.get(0).get("content").get(0).get("source").get("media_type").asText())
                .isEqualTo("image/gif");
        assertThat(messages.get(1).get("content").get(0).get("text").asText()).isEqualTo("我已看过图片");
        assertThat(messages.get(2).get("content").get(1).get("source").get("url").asText())
                .isEqualTo("https://images.example.test/x.webp");
        assertThat(json.toString()).doesNotContain("fallback-text");
    }

    @Test
    @DisplayName("wire 里合法的 text 对象被规范化为仅含 type/text 的块（不复制额外字段）")
    void textObjectIsCanonicalized() {
        final Map<String, Object> text = new LinkedHashMap<>();
        text.put("type", "text");
        text.put("text", "hello");
        text.put("extra", "do-not-forward");
        final JsonNode json = transform(userContent(List.of(text)));

        final JsonNode block = json.get("messages").get(0).get("content").get(0);
        assertThat(block.get("type").asText()).isEqualTo("text");
        assertThat(block.get("text").asText()).isEqualTo("hello");
        assertThat(block.has("extra")).isFalse();
    }

    @Test
    @DisplayName("工具会话 wireMessages（assistant.tool_calls + tool_result）行为不受影响")
    void toolConversationRegressionStaysIntact() {
        final Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", "");
        assistant.put("tool_calls", List.of(Map.of(
                "id", "call_1",
                "type", "function",
                "function", Map.of("name", "get_weather", "arguments", "{\"city\":\"Shanghai\"}"))));
        final JsonNode json = transform(List.of(
                Map.of("role", "user", "content", "上海天气"),
                assistant,
                Map.of("role", "tool", "tool_call_id", "call_1", "content", "晴 25 度")));

        final JsonNode messages = json.get("messages");
        assertThat(messages.size()).isEqualTo(3);
        assertThat(messages.get(1).get("content").get(0).get("type").asText()).isEqualTo("tool_use");
        assertThat(messages.get(2).get("content").get(0).get("type").asText()).isEqualTo("tool_result");
    }

    @Test
    @DisplayName("非法图片输入抛出明确请求错误，且异常消息不回显原始 data/URL/密钥")
    void invalidInputsAreRejectedWithoutLeakingRawValues() {
        final Throwable thrown = catchThrowable(() -> transform(userContent(
                List.of(imageUrlPart("data:image/png;base64,@@@SECRET-PAYLOAD@@@")))));

        assertThat(thrown).isInstanceOf(IllegalArgumentException.class);
        assertThat(thrown.getMessage())
                .isNotBlank()
                .doesNotContain("SECRET-PAYLOAD")
                .doesNotContain("@@@@");
    }

    static Stream<Arguments> invalidImageParts() {
        final Map<String, Object> missingUrl = new LinkedHashMap<>();
        missingUrl.put("type", "image_url");
        missingUrl.put("image_url", Map.of("detail", "high"));
        final Map<String, Object> textOnlyUrl = new LinkedHashMap<>();
        textOnlyUrl.put("type", "image_url");
        textOnlyUrl.put("image_url", Map.of("url", 123));

        return Stream.of(
                Arguments.of("image_url 字段缺失", Map.of("type", "image_url")),
                Arguments.of("url 缺失", missingUrl),
                Arguments.of("image_url 不是对象", Map.of("type", "image_url", "image_url",
                        "data:image/png;base64,iVBORw0KGgo=")),
                Arguments.of("url 非字符串", textOnlyUrl),
                Arguments.of("ftp scheme", imageUrlPart("ftp://example.test/secret.png")),
                Arguments.of("file scheme", imageUrlPart("file:///etc/passwd")),
                Arguments.of("javascript scheme", imageUrlPart("javascript:alert(1)")),
                Arguments.of("空白 URL", imageUrlPart("   ")),
                Arguments.of("http 无 host", imageUrlPart("https://")),
                Arguments.of("data 缺逗号", imageUrlPart("data:image/png;base64")),
                Arguments.of("data 非 base64", imageUrlPart("data:image/png,abc")),
                Arguments.of("data 不支持的 MIME", imageUrlPart("data:image/svg+xml;base64,AAAA")),
                Arguments.of("data 非图片 MIME", imageUrlPart("data:text/plain;base64,aGk=")),
                Arguments.of("data base64 空", imageUrlPart("data:image/png;base64,   ")),
                Arguments.of("data base64 非法字符", imageUrlPart("data:image/png;base64,not@base64!")),
                Arguments.of("data base64 非法长度", imageUrlPart("data:image/png;base64,A")),
                Arguments.of("未知 part 类型", Map.of("type", "input_audio", "input_audio", Map.of("data", "x"))),
                Arguments.of("缺少 part 类型", Map.of("text", "hello")),
                Arguments.of("text 缺 text 字段", Map.of("type", "text")),
                Arguments.of("text 字段非字符串", Map.of("type", "text", "text", 12)));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("invalidImageParts")
    @DisplayName("畸形或不支持的 content part 必须被拒绝，不原样追加到 Claude 请求")
    void malformedOrUnsupportedPartsAreRejected(final String name, final Object part) {
        final Throwable thrown = catchThrowable(() -> transform(userContent(List.of(part))));

        assertThat(thrown).as(name).isInstanceOf(IllegalArgumentException.class);
        assertThat(thrown.getMessage()).as(name).isNotBlank();
    }

    @Test
    @DisplayName("合法图片后面的未知 part 同样失败（不能静默丢块后继续）")
    void unknownPartAfterValidImageStillRejected() {
        final List<Object> parts = new ArrayList<>();
        parts.add(textPart("hi"));
        parts.add(imageUrlPart("https://images.example.test/ok.png"));
        parts.add(Map.of("type", "video_url", "video_url", Map.of("url", "https://v.example.test/a.mp4")));

        final Throwable thrown = catchThrowable(() -> transform(userContent(parts)));

        assertThat(thrown).isInstanceOf(IllegalArgumentException.class);
        assertThat(thrown.getMessage()).doesNotContain("a.mp4");
    }
}
