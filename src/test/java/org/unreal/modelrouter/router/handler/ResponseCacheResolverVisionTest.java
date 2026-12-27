package org.unreal.modelrouter.router.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V5a：视觉请求在读侧也不生成或读取语义缓存文本；纯文本对照保持原有行为。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ResponseCacheResolver 视觉请求语义缓存门禁")
class ResponseCacheResolverVisionTest {

    private static final String CALLER_ID = "key-1";
    private static final String RAW_IMAGE_DATA = "data:image/png;base64,QUJDREVG";

    @Mock
    private ResponseCacheService responseCacheService;

    @Mock
    private SemanticCacheService semanticCacheService;

    private ResponseCacheResolver resolver;

    @BeforeEach
    void setUp() {
        when(responseCacheService.isEnabled()).thenReturn(true);
        when(responseCacheService.buildKey(anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn("exact-vision-key");
        when(semanticCacheService.isEnabled()).thenReturn(true);
        resolver = new ResponseCacheResolver(responseCacheService, new ObjectMapper(), semanticCacheService);
    }

    @Test
    @DisplayName("视觉请求仍生成精确缓存键，但不产生任何语义缓存属性")
    void visionPrepareKeySkipsSemanticAttributes() {
        final MockServerWebExchange exchange = exchangeWith(visionRequest());
        final var httpRequest = exchange.getRequest();

        resolver.prepareKey(exchange, httpRequest, CALLER_ID, ServiceEndpoint.CHAT);

        assertThat(httpRequest.getAttributes())
                .containsKey(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE)
                .doesNotContainKeys(
                        ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE,
                        ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE,
                        ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE,
                        ServiceRequestHandler.SEMANTIC_STREAM_ATTRIBUTE);
    }

    @Test
    @DisplayName("视觉请求即使已有语义文本属性也不命中语义缓存")
    void visionReadCachedNeverQueriesSemanticCache() {
        final MockServerWebExchange exchange = exchangeWith(visionRequest());
        final var httpRequest = exchange.getRequest();
        httpRequest.getAttributes().put(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE,
                "{\"messages\":[{\"content\":[{\"type\":\"image_url\",\"image_url\":{\"url\":\""
                        + RAW_IMAGE_DATA + "\"}}]}]}");
        httpRequest.getAttributes().put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE, "tenant:key-1");
        when(semanticCacheService.find(anyString(), anyString())).thenReturn(Optional.of("semantic hit"));

        final var result = resolver.readCached(httpRequest, ServiceType.chat, "gpt-4", exchange);

        assertNull(result);
        verify(semanticCacheService, never()).find(anyString(), anyString());
    }

    @Test
    @DisplayName("纯文本对照仍生成语义文本并允许读取")
    void plainTextControlStillUsesSemanticCache() {
        final Map<String, Object> plain = Map.of(
                "model", "qwen3:4b",
                "messages", List.of(Map.of("role", "user", "content", "法国的首都是哪里")));
        final MockServerWebExchange exchange = exchangeWith(plain);
        final var httpRequest = exchange.getRequest();

        resolver.prepareKey(exchange, httpRequest, CALLER_ID, ServiceEndpoint.CHAT);

        assertThat(httpRequest.getAttributes())
                .containsKey(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE)
                .containsKey(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE)
                .containsKey(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE);
    }

    private static MockServerWebExchange exchangeWith(final Object requestDto) {
        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, requestDto);
        return exchange;
    }

    private static ChatDTO.Request visionRequest() {
        final List<Map<String, Object>> wireMessages = List.of(Map.of(
                "role", "user",
                "content", List.of(Map.of(
                        "type", "image_url", "image_url", Map.of("url", RAW_IMAGE_DATA)))));
        final ChatDTO.Options options = ChatDTO.Options.builder().wireMessages(wireMessages).build();
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "describe this image", null)),
                false, 128, 0.7, null, null, null, null, null, null, options, null, null, null);
    }
}
