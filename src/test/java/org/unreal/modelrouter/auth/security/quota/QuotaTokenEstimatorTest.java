package org.unreal.modelrouter.auth.security.quota;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.dto.EmbeddingDTO;
import org.unreal.modelrouter.common.dto.RerankDTO;

import java.util.List;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link QuotaTokenEstimator} 请求侧估算测试（v3.1 PR-2）。
 *
 * @author JAiRouter Team
 * @since 3.1.0
 */
@DisplayName("QuotaTokenEstimator 请求侧估算测试")
class QuotaTokenEstimatorTest {

    @Test
    @DisplayName("chat：全部 message content 参与估算（4 英文 / 2 中文 字符每 token）")
    void chat_shouldEstimateFromMessages() {
        final ChatDTO.Request request = new ChatDTO.Request("gpt-4",
            List.of(new ChatDTO.Message("user", "abcdefgh", null),
                new ChatDTO.Message("assistant", "你好", null)),
            false, 256, 0.0, null, null, null, null, null, null, null);

        // 8 英文 → 2；2 中文 → 1
        assertEquals(3L, QuotaTokenEstimator.estimate(request));
    }

    @Test
    @DisplayName("chat：无 messages 时返回 0")
    void chatWithoutMessages_shouldReturnZero() {
        final ChatDTO.Request request = new ChatDTO.Request("gpt-4", null,
            false, null, null, null, null, null, null, null, null, null);

        assertEquals(0L, QuotaTokenEstimator.estimate(request));
    }

    @Test
    @DisplayName("embedding：input 为字符串或字符串数组均参与估算")
    void embedding_shouldEstimateFromInput() {
        final EmbeddingDTO.Request single = new EmbeddingDTO.Request("bge", "abcdefgh", null, null, null, null);
        final EmbeddingDTO.Request multiple = new EmbeddingDTO.Request("bge",
            List.of("abcd", "abcd"), null, null, null, null);

        assertEquals(2L, QuotaTokenEstimator.estimate(single));
        assertEquals(2L, QuotaTokenEstimator.estimate(multiple));
    }

    @Test
    @DisplayName("rerank：query + documents 参与估算")
    void rerank_shouldEstimateFromQueryAndDocuments() {
        final RerankDTO.Request request = new RerankDTO.Request("bge-reranker", "query",
            List.of("document"), null, null, null);

        // "querydocument" = 13 字符 → ceil(13/4) = 4
        assertEquals(4L, QuotaTokenEstimator.estimate(request));
    }

    @Test
    @DisplayName("不可估算的输入（null / 未知 DTO / 非文本 input）返回 0")
    void unknownInput_shouldReturnZero() {
        assertEquals(0L, QuotaTokenEstimator.estimate(null));
        assertEquals(0L, QuotaTokenEstimator.estimate("not-a-dto"));
        assertEquals(0L, QuotaTokenEstimator.estimate(
            new EmbeddingDTO.Request("bge", 1234, null, null, null, null)));
    }

    @Test
    @DisplayName("空白字符不计入估算")
    void whitespace_shouldBeIgnored() {
        assertEquals(0L, QuotaTokenEstimator.estimateFromText("   \n\t"));
        assertEquals(2L, QuotaTokenEstimator.estimateFromText("abcdefgh"));
    }

    @Test
    @DisplayName("chat：wireMessages 的 tool_calls 参与估算，估出值大于仅文本请求（#1390）")
    void chatWithToolCalls_shouldExceedPlainText() {
        final Map<String, Object> userMessage = Map.of("role", "user", "content", "你好");
        final Map<String, Object> toolCallMessage = Map.of(
            "role", "assistant",
            "tool_calls", List.of(Map.of(
                "type", "function",
                "function", Map.of(
                    "name", "get_weather",
                    "arguments", "{\"city\":\"Beijing Beijing Beijing\"}"))));
        final ChatDTO.Options plainOptions = ChatDTO.Options.builder()
            .wireMessages(List.of(userMessage)).build();
        final ChatDTO.Options toolOptions = ChatDTO.Options.builder()
            .wireMessages(List.of(userMessage, toolCallMessage)).build();

        final long plain = QuotaTokenEstimator.estimate(new ChatDTO.Request("gpt-4",
            null, false, null, null, null, null, null, null, null, null, plainOptions));
        final long withToolCalls = QuotaTokenEstimator.estimate(new ChatDTO.Request("gpt-4",
            null, false, null, null, null, null, null, null, null, null, toolOptions));

        assertTrue(withToolCalls > plain,
            "含 tool_calls 的请求估算值必须大于仅文本请求（#1390）：plain=" + plain + " withToolCalls=" + withToolCalls);
    }

    @Test
    @DisplayName("chat：wireMessages 的 1 张图片多出固定图片 token，base64/URL 不计作文本（#1390）")
    void chatWithImage_shouldAddImageTokens() {
        final Map<String, Object> textOnly = Map.of("role", "user",
            "content", List.of(Map.of("type", "text", "text", "你好")));
        final Map<String, Object> textAndImage = Map.of("role", "user",
            "content", List.of(
                Map.of("type", "text", "text", "你好"),
                Map.of("type", "image_url",
                    "image_url", Map.of("url", "data:image/png;base64,AAAAAAAABBBBBBBBCCCCCCCC"))));
        final ChatDTO.Options textOptions = ChatDTO.Options.builder()
            .wireMessages(List.of(textOnly)).build();
        final ChatDTO.Options imageOptions = ChatDTO.Options.builder()
            .wireMessages(List.of(textAndImage)).build();

        final long textTokens = QuotaTokenEstimator.estimate(new ChatDTO.Request("gpt-4",
            null, false, null, null, null, null, null, null, null, null, textOptions));
        final long imageTokens = QuotaTokenEstimator.estimate(new ChatDTO.Request("gpt-4",
            null, false, null, null, null, null, null, null, null, null, imageOptions));

        assertEquals(85L, imageTokens - textTokens,
            "含 1 张图片的请求必须多出固定 85 token/图，且 base64/URL 不得计成文本（#1390）");
    }

    @Test
    @DisplayName("chat：wireMessages 有值时即完整消息集，不再与 messages 文本视图叠加（#1390）")
    void chatWithWireMessages_shouldNotDoubleCountMessages() {
        final ChatDTO.Request request = new ChatDTO.Request("gpt-4",
            List.of(new ChatDTO.Message("user", "这段文本很长很长很长很长", null)),
            false, null, null, null, null, null, null, null, null,
            ChatDTO.Options.builder()
                .wireMessages(List.of(Map.of("role", "user", "content", "abcdefgh"))).build());

        // 8 英文 → 2 token；若与 messages 叠加会更大
        assertEquals(2L, QuotaTokenEstimator.estimate(request));
    }

    @Test
    @DisplayName("chat：多消息多图逐张计 85 token，超长 data URL 与 URL query 不计作文本（V5a）")
    void chatWithMultipleImages_shouldCountEachImageAndIgnoreLongPayloads() {
        final Map<String, Object> text = Map.of("role", "user",
            "content", List.of(Map.of("type", "text", "text", "你好")));
        final String hugeDataUrl = "data:image/png;base64," + "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo=".repeat(500);
        final String hugeUrl = "https://images.example.com/cat.png?token=" + "token".repeat(2000);
        final Map<String, Object> firstImage = Map.of("role", "user",
            "content", List.of(Map.of("type", "image_url", "image_url", Map.of("url", hugeDataUrl))));
        final Map<String, Object> secondImage = Map.of("role", "user",
            "content", List.of(Map.of("type", "input_image", "image_url", hugeUrl)));
        final ChatDTO.Options textOnly = ChatDTO.Options.builder().wireMessages(List.of(text)).build();
        final ChatDTO.Options multiImage = ChatDTO.Options.builder()
            .wireMessages(List.of(text, firstImage, secondImage)).build();

        final long baseline = QuotaTokenEstimator.estimate(new ChatDTO.Request("gpt-4",
            null, false, null, null, null, null, null, null, null, null, textOnly));
        final long withImages = QuotaTokenEstimator.estimate(new ChatDTO.Request("gpt-4",
            null, false, null, null, null, null, null, null, null, null, multiImage));
        final long streamingWithImages = QuotaTokenEstimator.estimate(new ChatDTO.Request("gpt-4",
            null, true, null, null, null, null, null, null, null, null, multiImage));

        assertEquals(170L, withImages - baseline,
            "每张图片固定 85 token；超长 base64 或 URL query 不得按字符计入");
        assertEquals(withImages, streamingWithImages,
            "流式/非流式共用同一估算口径，混合文本与多图不随 stream 标志变化");
    }
}
