package org.unreal.modelrouter.router.handler;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.cache.CachedStreamingResponse;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticAdmissionPolicy;
import org.unreal.modelrouter.router.cache.SemanticCacheService;

import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 流式缓存回放的 usage 帧（issue #1385 / #1923）.
 *
 * <p>缺陷史：#1385 让回放「只要缓存带三计数就补 usage 帧」，但没有按请求的
 * {@code stream_options.include_usage} 决定是否补；#1923 收紧为与直连路径同口径 ——
 * 只有请求要求 usage 帧时才补（缓存 chunks 已带 usage 帧则不重复），
 * {@code include_usage=false}（缺省）原样回放缓存 chunks。</p>
 */
@DisplayName("流式缓存回放 usage 帧（#1385 / #1923）")
class StreamingCacheUsageReplayTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ResponseCacheResolver resolver(final ResponseCacheService cacheService) {
        return new ResponseCacheResolver(
                cacheService,
                objectMapper,
                mock(SemanticCacheService.class),
                mock(SemanticAdmissionPolicy.class),
                null);
    }

    @SuppressWarnings("unchecked")
    private List<String> replayData(final ResponseEntity<?> response) {
        assertThat(response).isNotNull();
        final Flux<ServerSentEvent<String>> flux = (Flux<ServerSentEvent<String>>) response.getBody();
        final List<ServerSentEvent<String>> events = flux.collectList().block();
        assertThat(events).isNotNull();
        return events.stream().map(ServerSentEvent::data).toList();
    }

    private static ChatDTO.Request requestWithIncludeUsage(final boolean includeUsage) {
        return new ChatDTO.Request(
                "gpt-4o",
                List.of(new ChatDTO.Message("user", "hi", null)),
                true, null, null, null, null, null, null, null, null, null,
                new ChatDTO.Request.StreamOptions(includeUsage));
    }

    private static ServerWebExchange exchangeWithDto(final ChatDTO.Request request) {
        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, request);
        return exchange;
    }

    @Test
    @DisplayName("SCR-001 include_usage=true 且缓存带三字段：[DONE] 之前补 usage 帧且数值一致")
    void usageFrameAppendedBeforeDoneWhenCountsPresent() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        "gpt-4o", 12L, 34L, 46L, "stop", true),
                true));

        assertThat(data).hasSize(3);
        assertThat(data.get(0)).contains("hi");
        assertThat(data.get(2)).isEqualTo("[DONE]");
        // usage 帧必须在 [DONE] 之前（OpenAI 语义）
        final String usageFrame = data.get(1);
        assertThat(usageFrame).contains("\"choices\":[]");
        assertThat(usageFrame).contains("\"prompt_tokens\":12");
        assertThat(usageFrame).contains("\"completion_tokens\":34");
        assertThat(usageFrame).contains("\"total_tokens\":46");
    }

    @Test
    @DisplayName("SCR-002 请求未要求 usage：即使缓存带三字段也不补（原样回放）")
    void noUsageFrameWhenNotRequested() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        "gpt-4o", 12L, 34L, 46L, "stop", true),
                false));

        assertThat(data).hasSize(2);
        assertThat(data).noneMatch(frame -> frame.contains("\"usage\""));
        assertThat(data.get(1)).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("SCR-003 include_usage=true 但三字段全为空：按 0 补帧（与直连路径一致）")
    void usageFrameAppendedWithZeroWhenAllCountsAbsent() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        "gpt-4o", null, null, null, "stop", true),
                true));

        assertThat(data).hasSize(3);
        assertThat(data.get(1)).contains("\"prompt_tokens\":0");
        assertThat(data.get(1)).contains("\"completion_tokens\":0");
        assertThat(data.get(1)).contains("\"total_tokens\":0");
        assertThat(data.get(2)).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("SCR-004 部分字段非空也补帧：缺失者按 0 计")
    void usageFrameAppendedWhenAnyCountPresent() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        null, null, null, 10L, "stop", true),
                true));

        assertThat(data).hasSize(3);
        assertThat(data.get(1)).contains("\"prompt_tokens\":0");
        assertThat(data.get(1)).contains("\"completion_tokens\":0");
        assertThat(data.get(1)).contains("\"total_tokens\":10");
    }

    @Test
    @DisplayName("SCR-005 total_tokens 缺失或 0：回落 prompt + completion（直连口径）")
    void totalTokensFallsBackToSum() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        "gpt-4o", 7L, 5L, null, "stop", true),
                true));

        assertThat(data.get(1)).contains("\"total_tokens\":12");
    }

    @Test
    @DisplayName("SCR-006 include_usage=true 且缓存 chunks 没有终止帧：补 usage 后补 [DONE]")
    void usageFrameAppendedBeforeSynthesizedDone() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}"),
                        "gpt-4o", 1L, 2L, 3L, null, false),
                true));

        assertThat(data).hasSize(3);
        assertThat(data.get(0)).contains("hi");
        assertThat(data.get(1)).contains("\"prompt_tokens\":1");
        assertThat(data.get(2)).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("SCR-007 缓存 chunks 已带 usage 帧：不重复补帧，[DONE] 只保留一个")
    void existingUsageFrameIsNotDuplicated() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));
        final String upstreamUsage =
                "{\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}}";

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}", upstreamUsage, "[DONE]"),
                        "gpt-4o", 5L, 2L, 7L, "stop", true),
                true));

        assertThat(data).hasSize(3);
        assertThat(data.get(0)).contains("\"content\":\"hi\"");
        assertThat(data.get(1)).isEqualTo(upstreamUsage);
        assertThat(data.get(2)).isEqualTo("[DONE]");
        assertThat(data.stream().filter(d -> d.contains("\"usage\"")).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("SCR-008 补的 usage 帧不写回缓存：chunks 原样、缓存门面零交互")
    void usageFrameIsNotWrittenBackToCache() {
        final ResponseCacheService cacheService = mock(ResponseCacheService.class);
        final ResponseCacheResolver resolver = resolver(cacheService);

        final List<String> chunks = List.of("{\"content\":\"hi\"}", "[DONE]");
        final CachedStreamingResponse cached = new CachedStreamingResponse(
                chunks, "gpt-4o", 12L, 34L, 46L, "stop", true);

        replayData(resolver.buildStreamingCacheResponse(cached, true));
        // record 不可变，回放后缓存对象里的 chunks 仍是原样（不含补的 usage 帧）
        assertThat(cached.chunks()).hasSize(2);
        assertThat(cached.chunks()).isEqualTo(chunks);
        // 回放是纯读：不该有任何缓存写入
        verifyNoInteractions(cacheService);
    }

    @Test
    @DisplayName("SCR-009 请求 DTO 带 include_usage=true：语义流式回放补 usage 帧")
    void semanticReplayHonorsDtoIncludeUsage() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));
        final CachedStreamingResponse cached = new CachedStreamingResponse(
                List.of("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}", "[DONE]"),
                "gpt-4o", 9L, 3L, 12L, "stop", true);
        final ServerWebExchange exchange = exchangeWithDto(requestWithIncludeUsage(true));

        final List<String> data = replayData(resolver.replaySemanticAsStream(
                cached, exchange, exchange.getRequest()));

        assertThat(data).hasSize(3);
        assertThat(data.get(1)).contains("\"prompt_tokens\":9");
        assertThat(data.get(1)).contains("\"total_tokens\":12");
        assertThat(data.get(2)).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("SCR-010 请求 DTO 未要求 usage：语义流式回放不补 usage 帧")
    void semanticReplayWithoutIncludeUsageLeavesChunksUntouched() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));
        final CachedStreamingResponse cached = new CachedStreamingResponse(
                List.of("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}", "[DONE]"),
                "gpt-4o", 9L, 3L, 12L, "stop", true);
        final ServerWebExchange exchange = exchangeWithDto(requestWithIncludeUsage(false));

        final List<String> data = replayData(resolver.replaySemanticAsStream(
                cached, exchange, exchange.getRequest()));

        assertThat(data).hasSize(2);
        assertThat(data).noneMatch(frame -> frame.contains("\"usage\""));
        assertThat(data.get(1)).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("SCR-011 请求 DTO 缺失时从请求文本 stream_options.include_usage 判定")
    void semanticReplayFallsBackToRequestText() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));
        final CachedStreamingResponse cached = new CachedStreamingResponse(
                List.of("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}", "[DONE]"),
                "gpt-4o", 4L, 1L, 5L, "stop", true);
        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        exchange.getAttributes().put(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE,
                "{\"model\":\"gpt-4o\",\"messages\":[],\"stream\":true,"
                        + "\"stream_options\":{\"include_usage\":true}}");

        final List<String> data = replayData(resolver.replaySemanticAsStream(
                cached, exchange, exchange.getRequest()));

        assertThat(data).hasSize(3);
        assertThat(data.get(1)).contains("\"usage\"");
        assertThat(data.get(1)).contains("\"total_tokens\":5");
        assertThat(data.get(2)).isEqualTo("[DONE]");
    }

    @Test
    @DisplayName("SCR-012 缓存记录里无 usage 帧且请求未要求：chunks 不改写")
    void replayWithoutIncludeUsageKeepsChunksReference() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));
        final List<String> chunks = List.of("{\"content\":\"hi\"}", "[DONE]");
        final CachedStreamingResponse cached = new CachedStreamingResponse(
                chunks, "gpt-4o", 1L, 2L, 3L, "stop", true);

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(cached, false));

        assertThat(data).isEqualTo(chunks);
    }
}
