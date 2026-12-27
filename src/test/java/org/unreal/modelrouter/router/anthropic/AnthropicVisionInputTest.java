package org.unreal.modelrouter.router.anthropic;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.exception.InvalidChatRequestException;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v3.12-V2：Anthropic 图片块的解析、归一化、边界拒绝与 wire 顺序.
 */
@DisplayName("V2 Anthropic 图片输入解析与归一化")
class AnthropicVisionInputTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String VALID_PNG = "QUJDREVGR0g=";
    private static final String VALID_JPEG = "QUJDREVGR0g=";
    private static final String LEAK_MARKER = "LEAK_SECRET";

    private AnthropicRequestTranslator translator;

    @BeforeEach
    void setUp() {
        translator = new AnthropicRequestTranslator();
    }

    @ParameterizedTest
    @ValueSource(strings = {"image/png", "image/jpeg", "image/webp", "image/gif"})
    @DisplayName("base64 source 按白名单 media_type 归一化为 data URL")
    void base64SourceNormalizedToDataUrlForAllowedMediaTypes(final String mediaType) throws Exception {
        final AnthropicMessagesRequest request = parse("""
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"text","text":"看图"},
                  {"type":"image","source":{"type":"base64","media_type":"%s","data":"%s"}}]}]}"""
                .formatted(mediaType, VALID_PNG));

        final AnthropicMessagesRequest.ContentBlock image = request.messages().get(0).content().get(1);
        assertEquals("image", image.type());
        assertNotNull(image.source());
        assertEquals("base64", image.source().type());
        assertEquals(mediaType, image.source().mediaType());
        assertEquals(VALID_PNG, image.source().data());

        final ChatDTO.Request chat = translator.toChatRequest(request);
        assertEquals("看图", chat.messages().get(0).content());
        final List<Map<String, Object>> parts = contentParts(chat, 0);
        assertEquals(2, parts.size());
        assertEquals("text", parts.get(0).get("type"));
        assertEquals("看图", parts.get(0).get("text"));
        assertEquals("image_url", parts.get(1).get("type"));
        assertEquals("data:" + mediaType + ";base64," + VALID_PNG, imageUrl(parts.get(1)).get("url"));
        assertFalse(imageUrl(parts.get(1)).containsKey("detail"), "Anthropic 无 detail，不应凭空添加");
    }

    @Test
    @DisplayName("url source 原样写入 OpenAI image_url，不在入口访问或改写地址")
    void urlSourcePreservedVerbatim() throws Exception {
        final String url = "https://images.example.com/a.png?size=large&token=keep-me";
        final ChatDTO.Request chat = chat("""
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"image","source":{"type":"url","url":"https://images.example.com/a.png?size=large&token=keep-me"}}]}]}""");

        final List<Map<String, Object>> parts = contentParts(chat, 0);
        assertEquals(1, parts.size());
        assertEquals("image_url", parts.get(0).get("type"));
        assertEquals(url, imageUrl(parts.get(0)).get("url"));
        assertEquals("", chat.messages().get(0).content(), "文本视图不包含图片内容");
    }

    @Test
    @DisplayName("多图与文本交错时 wire 逐块保持原始顺序，文本视图仍只拼接文本")
    void multiImageAndTextMixedPreserveOriginalOrder() throws Exception {
        final ChatDTO.Request chat = chat("""
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"text","text":"先看 "},
                  {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}},
                  {"type":"text","text":"再看 "},
                  {"type":"image","source":{"type":"url","url":"https://images.example.com/b.jpg?version=2"}},
                  {"type":"text","text":"比较"}]}]}"""
                .formatted(VALID_PNG));

        assertEquals("先看 再看 比较", chat.messages().get(0).content());
        final List<Map<String, Object>> parts = contentParts(chat, 0);
        assertEquals(5, parts.size());
        assertEquals(List.of("text", "image_url", "text", "image_url", "text"),
                parts.stream().map(part -> String.valueOf(part.get("type"))).toList());
        assertEquals("先看 ", parts.get(0).get("text"));
        assertEquals("data:image/png;base64," + VALID_PNG, imageUrl(parts.get(1)).get("url"));
        assertEquals("再看 ", parts.get(2).get("text"));
        assertEquals("https://images.example.com/b.jpg?version=2", imageUrl(parts.get(3)).get("url"));
        assertEquals("比较", parts.get(4).get("text"));
    }

    @Test
    @DisplayName("多个 user 消息含图时角色顺序不变，system 文本仍为独立首条消息")
    void multipleUserImageMessagesKeepRoleOrder() throws Exception {
        final ChatDTO.Request chat = chat("""
                {"model":"m","system":"规则",
                 "messages":[
                   {"role":"user","content":[
                     {"type":"text","text":"第一轮"},
                     {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}}]},
                   {"role":"assistant","content":[{"type":"text","text":"收到"}]},
                   {"role":"user","content":[
                     {"type":"image","source":{"type":"url","url":"https://images.example.com/second.png"}},
                     {"type":"text","text":"第二轮"}]}]}"""
                .formatted(VALID_PNG));

        final List<Map<String, Object>> wire = chat.wireMessages();
        assertNotNull(wire);
        assertEquals(4, wire.size());
        assertEquals("system", wire.get(0).get("role"));
        assertEquals("规则", wire.get(0).get("content"));
        assertEquals("user", wire.get(1).get("role"));
        assertInstanceOf(List.class, wire.get(1).get("content"));
        assertEquals("assistant", wire.get(2).get("role"));
        assertEquals("收到", wire.get(2).get("content"));
        assertEquals("user", wire.get(3).get("role"));
        assertEquals(List.of("image_url", "text"),
                contentParts(chat, 3).stream().map(part -> String.valueOf(part.get("type"))).toList());
        assertEquals("https://images.example.com/second.png",
                imageUrl(contentParts(chat, 3).get(0)).get("url"));
        assertEquals("第二轮", contentParts(chat, 3).get(1).get("text"));
        assertEquals(List.of("system", "user", "assistant", "user"),
                chat.messages().stream().map(ChatDTO.Message::role).toList());
        assertEquals(List.of("规则", "第一轮", "收到", "第二轮"),
                chat.messages().stream().map(ChatDTO.Message::content).toList());
    }

    @Test
    @DisplayName("tools 与图片同时存在时 options 同时保留 tools 与含图 wireMessages")
    void toolsAndImageCoexistInOptions() throws Exception {
        final ChatDTO.Request chat = chat("""
                {"model":"m","tools":[{"name":"lookup","input_schema":{"type":"object"}}],
                 "messages":[{"role":"user","content":[
                   {"type":"text","text":"查图"},
                   {"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"%s"}}]}]}"""
                .formatted(VALID_JPEG));

        assertNotNull(chat.options());
        assertEquals(1, chat.tools().size());
        assertEquals("lookup", ((Map<?, ?>) chat.tools().get(0).get("function")).get("name"));
        final List<Map<String, Object>> parts = contentParts(chat, 0);
        assertEquals(2, parts.size());
        assertEquals("data:image/jpeg;base64," + VALID_JPEG, imageUrl(parts.get(1)).get("url"));
    }

    @Test
    @DisplayName("纯文本请求仍不生成 options/wireMessages（旧行为不变）")
    void plainTextRequestKeepsNoWire() throws Exception {
        final ChatDTO.Request chat = chat("""
                {"model":"m","system":"s","messages":[{"role":"user","content":"只有文本"}]}""");

        assertNull(chat.options());
        assertNull(chat.wireMessages());
        assertEquals("只有文本", chat.messages().get(1).content());
    }

    @Test
    @DisplayName("纯图片消息文本视图为空串但 wire 保留图片，options 非空")
    void imageOnlyMessageKeepsEmptyTextViewAndImageWire() throws Exception {
        final ChatDTO.Request chat = chat("""
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}}]}]}"""
                .formatted(VALID_PNG));

        assertEquals(1, chat.messages().size());
        assertEquals("", chat.messages().get(0).content());
        assertNotNull(chat.options());
        assertEquals(1, contentParts(chat, 0).size());
        assertEquals("data:image/png;base64," + VALID_PNG, imageUrl(contentParts(chat, 0).get(0)).get("url"));
    }

    @Test
    @DisplayName("system 中的图片块被拒绝（400 语义且不回落为忽略）")
    void systemImageRejected() throws Exception {
        final AnthropicMessagesRequest request = parse("""
                {"model":"m","system":[
                  {"type":"text","text":"规则"},
                  {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}}],
                 "messages":[{"role":"user","content":"hi"}]}"""
                .formatted(VALID_PNG));

        final InvalidChatRequestException error = assertThrows(InvalidChatRequestException.class,
                () -> translator.toChatRequest(request));
        assertEquals("image parts are only supported in user messages", error.getMessage());
    }

    @Test
    @DisplayName("assistant 中的图片块被拒绝")
    void assistantImageRejected() throws Exception {
        final AnthropicMessagesRequest request = parse("""
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":[
                    {"type":"text","text":"看图"},
                    {"type":"image","source":{"type":"url","url":"https://images.example.com/a.png?token=%s"}}]}]}"""
                .formatted(LEAK_MARKER));

        final InvalidChatRequestException error = assertThrows(InvalidChatRequestException.class,
                () -> translator.toChatRequest(request, Boolean.TRUE));
        assertEquals("image parts are only supported in user messages", error.getMessage());
        assertFalse(error.getMessage().contains(LEAK_MARKER));
    }

    @Test
    @DisplayName("tool_result 内嵌 image 块被明确拒绝")
    void embeddedImageInsideToolResultRejected() throws Exception {
        final AnthropicMessagesRequest request = parse("""
                {"model":"m","messages":[
                  {"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":[
                    {"type":"text","text":"结果"},
                    {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}}]}]}]}"""
                .formatted(VALID_PNG));

        final InvalidChatRequestException error = assertThrows(InvalidChatRequestException.class,
                () -> translator.toChatRequest(request));
        assertEquals("image inside tool_result is not supported yet", error.getMessage());
    }

    @Test
    @DisplayName("user 消息可同时含顶层图片与 tool_result；tool 消息仍先于带图 user 内容且内容块保序")
    void userTopLevelImageWithToolResultKeepsToolFirstAndContentOrder() throws Exception {
        final ChatDTO.Request chat = chat("""
                {"model":"m","messages":[
                  {"role":"user","content":"q"},
                  {"role":"assistant","content":[
                    {"type":"text","text":"调用"},
                    {"type":"tool_use","id":"t1","name":"lookup","input":{}}]},
                  {"role":"user","content":[
                    {"type":"text","text":"结果前"},
                    {"type":"tool_result","tool_use_id":"t1","content":[{"type":"text","text":"ok"}]},
                    {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}},
                    {"type":"text","text":"结果后"}]}]}"""
                .formatted(VALID_PNG));

        final List<Map<String, Object>> wire = chat.wireMessages();
        assertEquals(4, wire.size());
        final Map<String, Object> assistant = wire.get(1);
        assertEquals("assistant", assistant.get("role"));
        assertEquals("调用", assistant.get("content"));
        assertInstanceOf(List.class, assistant.get("tool_calls"));
        assertEquals("tool", wire.get(2).get("role"));
        assertEquals("t1", wire.get(2).get("tool_call_id"));
        assertEquals("ok", wire.get(2).get("content"));
        assertEquals("user", wire.get(3).get("role"));
        final List<Map<String, Object>> parts = contentParts(chat, 3);
        assertEquals(List.of("text", "image_url", "text"),
                parts.stream().map(part -> String.valueOf(part.get("type"))).toList());
        assertEquals("结果前", parts.get(0).get("text"));
        assertEquals("data:image/png;base64," + VALID_PNG, imageUrl(parts.get(1)).get("url"));
        assertEquals("结果后", parts.get(2).get("text"));
    }

    @Test
    @DisplayName("图片块缺少 source 时抛出安全校验异常")
    void missingSourceRejected() {
        assertInvalidParse("""
                {"model":"m","messages":[{"role":"user","content":[{"type":"image"}]}]}""",
                "image source must be an object");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidImageSources")
    @DisplayName("非法 source 字段/类型/URL 抛出明确安全错误且不回显原文")
    void invalidImageSourcesRejectedSafely(final String scenario, final String sourceJson,
                                           final String expectedMessage) {
        final String json = """
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"image","source":%s}]}]}""".formatted(sourceJson);
        assertInvalidParse(json, expectedMessage);
    }

    private static Stream<Arguments> invalidImageSources() {
        return Stream.of(
                Arguments.of("source 不是对象", "\"https://images.example.com/LEAK_SECRET\"",
                        "image source must be an object"),
                Arguments.of("source 缺少 type", "{}", "image source type must be a non-empty string"),
                Arguments.of("source type 非字符串", "{\"type\":42,\"url\":\"https://x/LEAK_SECRET\"}",
                        "image source type must be a non-empty string"),
                Arguments.of("未知 source type 不回显载荷",
                        "{\"type\":\"file\",\"url\":\"https://x/LEAK_SECRET\"}",
                        "unsupported image source type"),
                Arguments.of("base64 缺少 media_type", "{\"type\":\"base64\",\"data\":\"QUJD\"}",
                        "image source media_type must be a non-empty string"),
                Arguments.of("base64 media_type 非字符串",
                        "{\"type\":\"base64\",\"media_type\":42,\"data\":\"QUJD\"}",
                        "image source media_type must be a non-empty string"),
                Arguments.of("base64 media_type 不在白名单",
                        "{\"type\":\"base64\",\"media_type\":\"image/svg+xml\",\"data\":\"QUJD\"}",
                        "unsupported image media type"),
                Arguments.of("base64 缺少 data",
                        "{\"type\":\"base64\",\"media_type\":\"image/png\"}",
                        "image source data must be a non-empty string"),
                Arguments.of("base64 data 为空串",
                        "{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"\"}",
                        "image source data must be a non-empty string"),
                Arguments.of("base64 data 非字符串",
                        "{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":123}",
                        "image source data must be a non-empty string"),
                Arguments.of("base64 data 含非法字符",
                        "{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"%%LEAK_SECRET%%\"}",
                        "invalid base64 data"),
                Arguments.of("base64 data 长度/padding 非法",
                        "{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"AAA\"}",
                        "invalid base64 data"),
                Arguments.of("url 缺少 url",
                        "{\"type\":\"url\"}",
                        "image source url must be a non-empty string"),
                Arguments.of("url 非 http(s) 或畸形",
                        "{\"type\":\"url\",\"url\":\"ftp://images.example.com/LEAK_SECRET.png?token=LEAK_SECRET\"}",
                        "image source url must be a valid absolute http(s) URL"),
                Arguments.of("url 相对路径",
                        "{\"type\":\"url\",\"url\":\"/images/LEAK_SECRET.png\"}",
                        "image source url must be a valid absolute http(s) URL"),
                Arguments.of("url 缺少 host",
                        "{\"type\":\"url\",\"url\":\"https:///LEAK_SECRET.png\"}",
                        "image source url must be a valid absolute http(s) URL")
        );
    }

    private ChatDTO.Request chat(final String json) throws Exception {
        return translator.toChatRequest(parse(json));
    }

    private static AnthropicMessagesRequest parse(final String json) throws Exception {
        return MAPPER.readValue(json, AnthropicMessagesRequest.class);
    }

    private static void assertInvalidParse(final String json, final String expectedMessage) {
        final Throwable failure = assertThrows(Throwable.class, () -> parse(json));
        final InvalidChatRequestException invalid = findCause(failure, InvalidChatRequestException.class);
        assertNotNull(invalid, () -> "应保留安全校验异常作为根因，实际: " + failure);
        assertEquals(expectedMessage, invalid.getMessage());
        assertFalse(invalid.getMessage().contains(LEAK_MARKER), "安全错误不得回显原载荷");
        assertFalse(invalid.getMessage().contains("%%"), "安全错误不得回显原始 base64");
    }

    private static <T extends Throwable> T findCause(final Throwable failure, final Class<T> type) {
        Throwable current = failure;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> contentParts(final ChatDTO.Request chat, final int wireIndex) {
        final Object content = chat.wireMessages().get(wireIndex).get("content");
        assertInstanceOf(List.class, content, "含图 wire 消息的 content 必须是 parts 数组");
        final List<?> raw = (List<?>) content;
        assertTrue(raw.stream().allMatch(Map.class::isInstance), "每个 wire part 必须是对象");
        return (List<Map<String, Object>>) raw;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> imageUrl(final Map<String, Object> part) {
        final Object imageUrl = part.get("image_url");
        assertInstanceOf(Map.class, imageUrl, "image_url 必须是对象");
        return (Map<String, Object>) imageUrl;
    }
}
