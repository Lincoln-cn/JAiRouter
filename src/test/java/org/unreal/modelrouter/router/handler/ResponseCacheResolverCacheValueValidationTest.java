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
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2109：旧版本写入的 Map.toString() 文本不能以 JSON 字符串形式回放。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ResponseCacheResolver 非法缓存文本防护")
class ResponseCacheResolverCacheValueValidationTest {

    @Mock
    private ResponseCacheService responseCacheService;

    @Mock
    private SemanticCacheService semanticCacheService;

    private ResponseCacheResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new ResponseCacheResolver(responseCacheService, new ObjectMapper(), semanticCacheService);
    }

    @Test
    @DisplayName("#2109 精确缓存命中值为非法 JSON 文本时按未命中处理")
    void invalidExactCacheValueIsTreatedAsMiss() {
        final MockServerWebExchange exchange = exchange();
        exchange.getRequest().getAttributes().put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, "key-1");
        when(responseCacheService.lookup("key-1", "chat", "gpt-4"))
                .thenReturn(Optional.of("{id=chatcmpl-bad, choices=[]}"));

        assertNull(resolver.readCached(exchange.getRequest(), ServiceType.chat, "gpt-4", exchange));
    }

    @Test
    @DisplayName("#2109 语义缓存命中值为非法 JSON 文本时按未命中处理")
    void invalidSemanticCacheValueIsTreatedAsMiss() {
        final MockServerWebExchange exchange = exchange();
        exchange.getRequest().getAttributes().put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, "key-1");
        exchange.getRequest().getAttributes().put(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE, "semantic request");
        exchange.getRequest().getAttributes().put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE, "tenant:key-1");
        when(responseCacheService.lookup("key-1", "chat", "gpt-4")).thenReturn(Optional.empty());
        when(semanticCacheService.isEnabled()).thenReturn(true);
        when(semanticCacheService.find("tenant:key-1", "semantic request"))
                .thenReturn(Optional.of("{id=chatcmpl-bad, choices=[]}"));

        assertNull(resolver.readCached(exchange.getRequest(), ServiceType.chat, "gpt-4", exchange));
        verify(semanticCacheService).find("tenant:key-1", "semantic request");
    }

    private static MockServerWebExchange exchange() {
        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        exchange.getAttributes().put(ServiceRequestHandler.NATIVE_RESPONSE_ATTRIBUTE, Boolean.TRUE);
        return exchange;
    }
}
