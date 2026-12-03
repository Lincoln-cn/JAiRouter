package org.unreal.modelrouter.router.circuitbreaker.monitor;

import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.monitor.monitoring.metrics.WebSocketSessionMetrics;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.unreal.modelrouter.common.cluster.ClusterEventBus;
import org.unreal.modelrouter.common.util.InstanceIdentity;
import org.unreal.modelrouter.common.ws.WsControlAuthorization;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 熔断器监控 WebSocket 处理器
 * 实时推送熔断器事件到前端
 *
 * @author JAiRouter Team
 * @since 2.7.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CircuitBreakerMonitorWebSocketHandler implements WebSocketHandler {

    /** 跨副本广播通道名（#164） */
    private static final String EVENT_CHANNEL = "circuit-breaker-monitor";

    private final CircuitBreakerMonitorService monitorService;
    private final ObjectMapper objectMapper;
    private final ClusterEventBus clusterEventBus;

    /** #947：WS 活跃会话计数；为 null 时退化为不计数（测试装配） */
    @Autowired(required = false)
    private WebSocketSessionMetrics webSocketSessionMetrics;

    /** 监控事件：有界多播缓冲（256），溢出由 emit 失败路径丢弃，避免无界内存增长 */
    private final Sinks.Many<String> eventSink = Sinks.many().multicast()
            .onBackpressureBuffer(256, false);

    /** issue #1382: 推送回调是共享的（推同一个 eventSink），只注册一次，避免每事件被重复推送 */
    private final AtomicBoolean callbackRegistered = new AtomicBoolean(false);

    public void registerEventCallback() {
        if (!callbackRegistered.compareAndSet(false, true)) {
            return;
        }
        monitorService.getEventRecorder().addCallback(event -> {
            try {
                String json = objectMapper.writeValueAsString(event);
                Sinks.EmitResult result = eventSink.tryEmitNext(json);
                if (result.isFailure()) {
                    log.debug("Failed to emit circuit breaker event: {}", result);
                }
                // 同时广播给其它副本（#164）；单副本部署下为无操作
                clusterEventBus.publish(EVENT_CHANNEL, json);
            } catch (Exception e) {
                log.warn("Failed to serialize circuit breaker event: {}", e.getMessage());
            }
        });
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        log.info("WebSocket client connected to circuit breaker monitor: {}", session.getId());

        // #916：控制消息只允许平台管理员。主体只在握手时解析一次并缓存，
        // 逐条消息再解析既浪费又容易在事件循环里误用阻塞 API。
        final Mono<Boolean> adminCaller = ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(WsControlAuthorization::hasAdminAuthority)
                .defaultIfEmpty(false)
                .cache();

        registerEventCallback();

        Mono<String> initialState = Mono.fromCallable(() -> {
            try {
                InitialState state = new InitialState(
                        "connected",
                        monitorService.getStatusSummary()
                );
                return objectMapper.writeValueAsString(state);
            } catch (Exception e) {
                return "{\"type\":\"error\",\"message\":\"Failed to serialize initial state\"}";
            }
        });

        Flux<String> heartbeat = Flux.interval(Duration.ofSeconds(30))
                .map(seq -> "{\"type\":\"heartbeat\",\"seq\":" + seq + "}");

        // 事件流 = 本副本事件 + 其它副本广播来的事件（广播侧已过滤回环，不会重复）。
        // 两类事件都补出来源副本标识，前端/运维才能判断某条事件来自哪个副本（#181）。
        final Flux<String> localEvents = eventSink.asFlux()
                .map(json -> ClusterEventBus.withSourceInstance(
                        json, InstanceIdentity.id(), objectMapper));
        final Flux<String> remoteEvents = clusterEventBus.subscribe(EVENT_CHANNEL)
                .map(event -> ClusterEventBus.withSourceInstance(
                        event.payload(), event.sourceInstance(), objectMapper));
        Flux<String> eventStream = Flux.merge(localEvents, remoteEvents)
                .onBackpressureLatest();

        Flux<String> output = Flux.concat(
                initialState.flux(),
                Flux.merge(heartbeat, eventStream)
        );

        final Mono<Void> sessionStream = adminCaller.flatMap(admin -> session.send(
                output.map(session::textMessage)
        ).and(
                session.receive()
                        .doOnNext(message -> {
                            String payload = message.getPayloadAsText();
                            log.debug("Received from client: {}", payload);
                            handleClientMessage(session, admin, payload);
                        })
                        .doOnError(e -> log.warn("WebSocket error: {}", e.getMessage()))
                        .doOnTerminate(() -> log.info("WebSocket client disconnected: {}", session.getId()))
        ));

        return webSocketSessionMetrics == null
                ? sessionStream
                : webSocketSessionMetrics.track(sessionStream, "circuit-breaker-monitor");
    }

    // package-private：供同包单测直接驱动控制消息（#916）
    void handleClientMessage(WebSocketSession session, boolean adminCaller, String payload) {
        try {
            ClientMessage message = objectMapper.readValue(payload, ClientMessage.class);

            // #916：推送对所有人开放，但暂停/恢复是写操作，只允许平台管理员
            if (WsControlAuthorization.isControlMessage(message.type())
                    && !adminCaller) {
                log.warn("拒绝非管理员的熔断监控控制消息: session={}, type={}", session.getId(), message.type());
                return;
            }

            switch (message.type()) {
                case "pause" -> monitorService.pause();
                case "resume" -> monitorService.resume();
                default -> log.debug("Unknown message type: {}", message.type());
            }
        } catch (Exception e) {
            log.warn("Failed to parse client message: {}", e.getMessage());
        }
    }


    public record InitialState(String type, CircuitBreakerMonitorService.MonitorStatusSummary status) {}

    public record ClientMessage(String type) {}
}
