package org.unreal.modelrouter.common.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AdminConsoleAvailabilityFilter} 单测（issue #1653 第 11 条）。
 */
@DisplayName("管理端开关关闭时 /admin 返回 404")
class AdminConsoleAvailabilityFilterTest {

    private final AdminConsoleAvailabilityFilter filter = new AdminConsoleAvailabilityFilter();

    @Test
    @DisplayName("/admin 与 /admin/** 返回 404 且不再进入后续链路")
    void adminPathsReturn404() {
        for (String path : new String[]{"/admin", "/admin/", "/admin/index.html", "/admin/assets/app.js"}) {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
            AtomicBoolean chained = new AtomicBoolean(false);
            WebFilterChain chain = ex -> {
                chained.set(true);
                return Mono.empty();
            };

            StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

            assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode(), path);
            assertFalse(chained.get(), path + " 不应继续进入后续链路");
        }
    }

    @Test
    @DisplayName("其它路径原样放行")
    void otherPathsPassThrough() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/chat/completions"));
        AtomicBoolean chained = new AtomicBoolean(false);
        WebFilterChain chain = ex -> {
            chained.set(true);
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertTrue(chained.get());
        assertEquals(null, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("前缀相近但不属于 /admin 的路径（如 /administrator）不被误杀")
    void lookalikePathsPassThrough() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/administrator"));
        AtomicBoolean chained = new AtomicBoolean(false);

        StepVerifier.create(filter.filter(exchange, ex -> {
            chained.set(true);
            return Mono.empty();
        })).verifyComplete();

        assertTrue(chained.get());
    }
}
