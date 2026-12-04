package org.unreal.modelrouter.common.exceptionhandler;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.unreal.modelrouter.router.adapter.UpstreamResponseFormatException;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * issue #1435 + #1352: 502 + UPSTREAM_RESPONSE_INVALID 的协议面渲染——
 * /api/** 面走 RouterResponse 形状，/v1/** 面走 {@link V1ErrorBodyMapper} 协议形状；
 * 两个面都<b>不得回显上游响应内容</b>（异常 message 携带的内部细节同样不得透出）。
 */
class UpstreamFormatErrorRenderingTest {

    /** 伪装成「不小心带进异常 message 的上游内容」，断言它不许出现在错误体里 */
    private static final String LEAK_MARKER = "secret-waf-body-#725";

    private String render(final String path, final UpstreamResponseFormatException ex) {
        final MockServerWebExchange exchange =
                MockServerWebExchange.from(MockServerHttpRequest.get(path));
        new ReactiveGlobalExceptionHandler(null)
                .handle(exchange, ex)
                .block(Duration.ofSeconds(5));
        assertEquals(HttpStatus.BAD_GATEWAY, exchange.getResponse().getStatusCode(),
                "响应格式错误固定 502（#1435）");
        final String body = exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(5));
        assertNotNull(body);
        return body;
    }

    @Test
    void apiSurfaceRenders502WithDedicatedCodeWithoutUpstreamContent() {
        final String body = render("/api/v1/chat/completions",
                new UpstreamResponseFormatException("无法解析下游服务响应: " + LEAK_MARKER));

        assertTrue(body.contains("UPSTREAM_RESPONSE_INVALID"), body);
        assertTrue(body.contains("无法解析下游服务响应"), body);
        assertFalse(body.contains(LEAK_MARKER), "/api 面不得回显上游内容（#1352）：" + body);
    }

    @Test
    void v1SurfaceRendersApiErrorWithoutUpstreamContent() {
        final String body = render("/v1/chat/completions",
                new UpstreamResponseFormatException("无法解析下游服务响应: " + LEAK_MARKER));

        assertTrue(body.contains("api_error"), body);
        assertTrue(body.contains("UPSTREAM_RESPONSE_INVALID"), body);
        assertFalse(body.contains(LEAK_MARKER), "/v1 协议面不得回显上游内容（#1352）：" + body);
    }
}
