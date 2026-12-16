package org.unreal.modelrouter.router.handler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.router.cache.CachedStreamingResponse;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticAdmissionPolicy;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 缓存回放响应头（issue #1287(a)）.
 *
 * <p>缺陷：三条回放分支（流式 SSE / 原生面 JSON / 控制台面 RouterResponse）只设
 * Content-Type，没有 Cache-Control / Vary / X-Cache —— 客户端与 CDN 无法区分
 * 「缓存命中」与「新鲜响应」，且中间层可能缓存不该缓存的鉴权响应。</p>
 *
 * <p>修复后语义：① {@code X-Cache: HIT} 区分命中与新鲜响应；② {@code Cache-Control:
 * no-store} —— 响应须鉴权，绝不使用 {@code public}；本仓库 CacheStore 不暴露剩余
 * TTL，拿不到「剩余可缓存时长」，按最安全口径禁用中间层存储（若未来暴露剩余 TTL，
 * 可升级为 {@code private, max-age=<剩余 TTL>}）；③ {@code Vary: Accept-Encoding}
 * 与缓存判定维度对齐。</p>
 */
@DisplayName("缓存回放响应头（#1287(a)）")
class ReplayCacheHeadersTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ResponseCacheResolver resolver(final ResponseCacheService cacheService) {
        return new ResponseCacheResolver(
                cacheService,
                objectMapper,
                mock(SemanticCacheService.class),
                mock(SemanticAdmissionPolicy.class),
                null);
    }

    /** 三条回放分支共用的头断言。 */
    private void assertReplayHeaders(final ResponseEntity<?> response, final MediaType contentType) {
        assertThat(response).isNotNull();
        assertThat(response.getHeaders().getContentType()).isEqualTo(contentType);
        assertThat(response.getHeaders().getFirst("X-Cache")).isEqualTo("HIT");
        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).doesNotContain("public");
        assertThat(response.getHeaders().getFirst(HttpHeaders.VARY)).isEqualTo("Accept-Encoding");
    }

    @Test
    @DisplayName("RCH-001 流式缓存回放：X-Cache HIT + Cache-Control no-store（无 public）+ Vary")
    void streamingReplayCarriesCacheHeaders() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final ResponseEntity<?> response = resolver.buildStreamingCacheResponse(
                new CachedStreamingResponse(
                        List.of("{\"content\":\"hi\"}", "[DONE]"), null, null, null, null, "stop", true),
                false);

        assertReplayHeaders(response, MediaType.TEXT_EVENT_STREAM);
    }

    @Test
    @DisplayName("RCH-002 原生面缓存回放：X-Cache HIT + Cache-Control no-store（无 public）+ Vary")
    void nativeReplayCarriesCacheHeaders() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final ResponseEntity<?> response = resolver.buildNativeCacheResponse(Map.of("id", "x"));

        assertReplayHeaders(response, MediaType.APPLICATION_JSON);
    }

    @Test
    @DisplayName("RCH-003 控制台面 RouterResponse 回放（readCached 命中）：同样带齐回放头")
    void routerResponseReplayCarriesCacheHeaders() {
        final ResponseCacheService cacheService = mock(ResponseCacheService.class);
        lenient().when(cacheService.lookup(anyString(), anyString(), anyString()))
                .thenReturn(Optional.of(Map.of("choices", "cached")));
        final ResponseCacheResolver resolver = resolver(cacheService);

        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, "rch-key-1");
        final ServerHttpRequest httpRequest = mock(ServerHttpRequest.class);
        lenient().when(httpRequest.getAttributes()).thenReturn(attributes);
        final ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").build());

        final ResponseEntity<?> response = resolver.readCached(
                httpRequest, ServiceType.chat, "model-1", exchange);

        assertReplayHeaders(response, MediaType.APPLICATION_JSON);
    }

    @Test
    @DisplayName("RCH-004 语义命中包成 SSE 回放：同样带齐回放头")
    void semanticStreamReplayCarriesCacheHeaders() {
        final ResponseCacheResolver resolver = resolver(mock(ResponseCacheService.class));

        final ResponseEntity<?> response = resolver.replaySemanticAsStream(Map.of("id", "x"));

        assertReplayHeaders(response, MediaType.TEXT_EVENT_STREAM);
    }
}
