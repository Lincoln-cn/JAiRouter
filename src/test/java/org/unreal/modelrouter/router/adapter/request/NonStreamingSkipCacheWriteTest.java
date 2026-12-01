package org.unreal.modelrouter.router.adapter.request;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #1285：写侧跳过缓存的条件。
 *
 * <p>只有 handler 明确打过 {@code RULE_SKIPS_CACHE_ATTRIBUTE} 的请求才跳过缓存写入；
 * 未打标记、标记为 false、请求为 null 时一律照常写缓存——避免把「跳过」误扩成「所有请求都不写」。</p>
 */
class NonStreamingSkipCacheWriteTest {

    @Test
    @DisplayName("带跳过标记的请求 → 不写缓存")
    void markedRequest_skipsCacheWrite() {
        ServerWebExchange exchange = exchangeWith(Boolean.TRUE);
        assertTrue(NonStreamingRequestProcessor.skipsCacheWrite(exchange.getRequest()));
    }

    @Test
    @DisplayName("标记为 false 或缺失 → 照常写缓存")
    void unmarkedRequest_writesCache() {
        assertFalse(NonStreamingRequestProcessor.skipsCacheWrite(
                exchangeWith(Boolean.FALSE).getRequest()),
                "显式 false 不得被当成跳过");
        assertFalse(NonStreamingRequestProcessor.skipsCacheWrite(
                exchangeWith(null).getRequest()),
                "无标记不得被当成跳过");
    }

    @Test
    @DisplayName("null 请求 → 不跳过")
    void nullRequest_doesNotSkip() {
        assertFalse(NonStreamingRequestProcessor.skipsCacheWrite(null));
    }

    private static ServerWebExchange exchangeWith(final Boolean marker) {
        ServerWebExchange exchange = MockServerWebExchange
                .from(MockServerHttpRequest.post("/api/v1/chat/completions").build());
        if (marker != null) {
            exchange.getAttributes().put(ServiceRequestHandler.RULE_SKIPS_CACHE_ATTRIBUTE, marker);
        }
        return exchange;
    }
}
