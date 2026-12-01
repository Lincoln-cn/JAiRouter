package org.unreal.modelrouter.router.loadbalancer.monitor;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.unreal.modelrouter.auth.security.websocket.JwtAuthenticatingWebSocketService;
import org.unreal.modelrouter.auth.security.websocket.JwtSubProtocolHandshakeInterceptor;

import java.util.Map;

/**
 * 路由监控 WebSocket 配置
 *
 * @author JAiRouter Team
 * @since 2.7.0
 */
@Configuration
@RequiredArgsConstructor
public class RoutingMonitorWebSocketConfig {

    private final RoutingMonitorWebSocketHandler routingMonitorWebSocketHandler;

    @Bean
    public HandlerMapping routingMonitorWebSocketMapping() {
        Map<String, Object> map = Map.of(
                "/ws/routing-monitor", routingMonitorWebSocketHandler
        );

        SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
        mapping.setUrlMap(map);
        mapping.setOrder(-1); // 高优先级
        return mapping;
    }

    /**
     * WebSocket 握手适配器 —— load-balancer 与 circuit-breaker 两个 monitor handler 的映射
     * （{@code /ws/routing-monitor} 与 {@code /ws/circuit-breaker-monitor}）共享这个 adapter bean
     * 完成握手，故在此挂接子协议 JWT 校验即同时覆盖两个 handler。
     *
     * <p>WebFlux 侧没有 servlet 版 {@code WebSocketHandlerRegistration.addInterceptors(...)}
     * （本项目无 servlet websocket 依赖），握手拦截的挂接点是 {@link WebSocketService}
     * （issue #1292）：JWT 校验通过才委派 {@link HandshakeWebSocketService}，失败 401 终止。</p>
     */
    @Bean
    public WebSocketHandlerAdapter webSocketHandlerAdapter(
            final ObjectProvider<JwtSubProtocolHandshakeInterceptor> handshakeInterceptors) {
        WebSocketService service = new HandshakeWebSocketService();
        final JwtSubProtocolHandshakeInterceptor interceptor = handshakeInterceptors.getIfAvailable();
        if (interceptor != null) {
            service = new JwtAuthenticatingWebSocketService(service, interceptor);
        }
        return new WebSocketHandlerAdapter(service);
    }
}
