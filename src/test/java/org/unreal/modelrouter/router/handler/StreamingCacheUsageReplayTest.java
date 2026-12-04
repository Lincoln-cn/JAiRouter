package org.unreal.modelrouter.router.handler;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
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
 * 流式缓存回放的 usage 帧（issue #1385）.
 *
 * <p>缺陷：{@code ResponseCacheResolver#buildStreamingCacheResponse} 只回放 {@code chunks}，
 * 而直连路径（{@code StreamingRequestProcessor}）在 {@code stream_options.include_usage=true}
 * 时会在 {@code [DONE]} 之前补一帧 usage —— {@code CachedStreamingResponse} 已存
 * {@code promptTokens}/{@code completionTokens}/{@code totalTokens} 三字段但主代码零读取，
 * 命中缓存的客户端拿不到 usage。</p>
 *
 * <p>修复后语义：缓存带 usage 计数时按直连同样规则（usage 帧在 {@code [DONE]} 之前、
 * {@code choices} 为空数组、{@code total_tokens} 为空回落 {@code prompt + completion}）补帧；
 * 三字段全为空（后端从未提供 usage）时不补；补的帧只在回放响应流里，不写回缓存。</p>
 */
@DisplayName("流式缓存回放补 usage 帧（#1385）")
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

    @Test
    @DisplayName("SCR-001 缓存带三字段：[DONE] 之前补 usage 帧且数值一致")
    void usageFrameAppendedBeforeDoneWhenCountsPresent() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        "gpt-4o", 12L, 34L, 46L, "stop", true)));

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
    @DisplayName("SCR-002 三字段全为空：不补 usage 帧（后端从未提供 usage）")
    void noUsageFrameWhenAllCountsAbsent() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        "gpt-4o", null, null, null, "stop", true)));

        assertThat(data).hasSize(2);
        assertThat(data).noneMatch(frame -> frame.contains("\"usage\""));
    }

    @Test
    @DisplayName("SCR-003 部分字段非空也补帧：缺失者按 0 计")
    void usageFrameAppendedWhenAnyCountPresent() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        null, null, null, 10L, "stop", true)));

        assertThat(data).hasSize(3);
        assertThat(data.get(1)).contains("\"prompt_tokens\":0");
        assertThat(data.get(1)).contains("\"completion_tokens\":0");
        assertThat(data.get(1)).contains("\"total_tokens\":10");
    }

    @Test
    @DisplayName("SCR-004 total_tokens 缺失或 0：回落 prompt + completion（直连口径）")
    void totalTokensFallsBackToSum() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"),
                        "gpt-4o", 7L, 5L, null, "stop", true)));

        assertThat(data.get(1)).contains("\"total_tokens\":12");
    }

    @Test
    @DisplayName("SCR-005 缓存 chunks 没有终止帧：usage 帧追加到末尾")
    void usageFrameAppendedAtEndWhenNoDone() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final List<String> data = replayData(resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}"),
                        "gpt-4o", 1L, 2L, 3L, null, false)));

        assertThat(data).hasSize(2);
        assertThat(data.get(0)).contains("hi");
        assertThat(data.get(1)).contains("\"prompt_tokens\":1");
    }

    @Test
    @DisplayName("SCR-006 补的 usage 帧不写回缓存：chunks 原样、缓存门面零交互")
    void usageFrameIsNotWrittenBackToCache() {
        final ResponseCacheService cacheService = mock(ResponseCacheService.class);
        final ResponseCacheResolver resolver = resolver(cacheService);

        final List<String> chunks = List.of("{\"content\":\"hi\"}", "[DONE]");
        final CachedStreamingResponse cached = new CachedStreamingResponse(
                chunks, "gpt-4o", 12L, 34L, 46L, "stop", true);

        replayData(resolver.buildStreamingCacheResponse(cached));
        // record 不可变，回放后缓存对象里的 chunks 仍是原样（不含补的 usage 帧）
        assertThat(cached.chunks()).hasSize(2);
        assertThat(cached.chunks()).isEqualTo(chunks);
        // 回放是纯读：不该有任何缓存写入
        verifyNoInteractions(cacheService);
    }
}
