package org.unreal.modelrouter.monitor.tracing.filter;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.monitor.tracing.TracingService;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import org.unreal.modelrouter.monitor.tracing.performance.TracingPerformanceMonitor;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@DisplayName("#2139 追踪过滤器 http 开关与忽略路径")
class TracingWebFilterConfigTest {

    private final TracingService tracingService = mock(TracingService.class);
    private final StructuredLogger structuredLogger = mock(StructuredLogger.class);
    private final TracingPerformanceMonitor performanceMonitor = mock(TracingPerformanceMonitor.class);
    private final WebFilterChain chain = mock(WebFilterChain.class);
    private final TracingConfiguration config = new TracingConfiguration();
    private TracingWebFilter filter;

    @BeforeEach
    void setUp() {
        filter = new TracingWebFilter(tracingService, structuredLogger, performanceMonitor);
        ReflectionTestUtils.setField(filter, "tracingConfiguration", config);
        when(chain.filter(any())).thenReturn(Mono.empty());
    }

    @Test
    void skipsTracingWhenHttpComponentDisabled() {
        config.getComponents().getHttp().setEnabled(false);
        MockServerWebExchange exchange =
            MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/chat/completions").build());

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        verify(chain).filter(exchange);
        verify(tracingService, never()).createRootSpan(any());
    }

    @Test
    void skipsTracingForConfiguredExcludedPath() {
        config.getComponents().getHttp().setExcludedPaths(List.of("/api/v1/chat/**"));
        MockServerWebExchange exchange =
            MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/chat/completions").build());

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        verify(chain).filter(exchange);
        verify(tracingService, never()).createRootSpan(any());
    }

    @Test
    void tracesRequestOutsideExcludedPathsWhenHttpCaptureEnabled() {
        config.getComponents().getHttp().setExcludedPaths(List.of("/api/v1/chat/**"));
        when(tracingService.createRootSpan(any(ServerWebExchange.class))).thenReturn(Mono.empty());
        MockServerWebExchange exchange =
            MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/embed").build());

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        verify(chain).filter(exchange);
        verify(tracingService).createRootSpan(exchange);
    }
}
