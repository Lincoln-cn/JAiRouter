package org.unreal.modelrouter.auth.security.websocket;

import lombok.RequiredArgsConstructor;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 在握手阶段先行 JWT 校验的 {@link WebSocketService} 装饰器（issue #1292）。
 *
 * <p>WebFlux 没有 servlet 版 {@code HandshakeInterceptor} / {@code WebSocketHandlerRegistration
 * .addInterceptors(...)}（本项目 pom 只有 {@code spring-boot-starter-webflux}，无 servlet
 * websocket 依赖），握手拦截在 WebFlux 侧的挂接点是 {@link WebSocketService}：
 * {@code WebSocketHandlerAdapter} 持有本服务，所有经该 adapter 的握手（load-balancer 与
 * circuit-breaker 两个 monitor handler 的映射共享同一个 adapter bean）都先过
 * {@code beforeHandshake} 校验，通过才委派给被装饰的 {@code HandshakeWebSocketService}。</p>
 */
@RequiredArgsConstructor
public class JwtAuthenticatingWebSocketService implements WebSocketService {

    private final WebSocketService delegate;
    private final JwtSubProtocolHandshakeInterceptor handshakeInterceptor;

    @Override
    public Mono<Void> handleRequest(final ServerWebExchange exchange, final WebSocketHandler handler) {
        return handshakeInterceptor.beforeHandshake(exchange, handler, exchange.getAttributes())
                .flatMap(allowed -> allowed
                        ? delegate.handleRequest(exchange, handler)
                        : exchange.getResponse().setComplete());
    }
}
