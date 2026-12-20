package org.unreal.modelrouter.monitor.tracing.wrapper;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.ratelimit.RateLimitConfig;
import org.unreal.modelrouter.router.ratelimit.RateLimitContext;
import org.unreal.modelrouter.router.ratelimit.RateLimiter;
import org.unreal.modelrouter.router.ratelimit.ScopedRateLimiterWrapper;
import org.unreal.modelrouter.router.ratelimit.impl.TokenBucketRateLimiter;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2015：追踪事件与结构化日志里的 {@code remaining_capacity} 必须来自底层限流器的运行态剩余额度，
 * 而不是固定写配置容量；底层无法给出准确值（返回 -1）时不输出该字段。
 */
@ExtendWith(MockitoExtension.class)
class RateLimiterTracingRemainingCapacityTest {

    @Mock
    private TracingContext tracingContext;

    @Mock
    private Span span;

    @Mock
    private StructuredLogger structuredLogger;

    @BeforeEach
    void setUp() {
        when(tracingContext.isActive()).thenReturn(true);
        when(tracingContext.getCurrentSpan()).thenReturn(span);
        when(tracingContext.createChildSpan(anyString(), any(SpanKind.class), any(Span.class))).thenReturn(span);
        TracingContextHolder.setCurrentContext(tracingContext);
    }

    @AfterEach
    void tearDown() {
        TracingContextHolder.clearCurrentContext();
    }

    private static RateLimitConfig tokenBucketConfig(final long capacity) {
        return RateLimitConfig.builder()
                .algorithm("token-bucket")
                .capacity(capacity)
                .rate(0L)
                .scope("service")
                .build();
    }

    private static RateLimitContext context() {
        return new RateLimitContext(ModelServiceRegistry.ServiceType.chat, "gpt-4o", "10.0.0.1", 1, null, null);
    }

    @Test
    @DisplayName("允许与拒绝事件/日志的 remaining_capacity 反映令牌桶运行态而非配置容量")
    void remainingCapacityReflectsTokenBucketRuntimeState() {
        RateLimitConfig config = tokenBucketConfig(2L);
        RateLimiterTracingWrapper wrapper = new RateLimiterTracingWrapper(new TokenBucketRateLimiter(config), structuredLogger);

        assertTrue(wrapper.tryAcquire(context()));
        assertTrue(wrapper.tryAcquire(context()));
        assertFalse(wrapper.tryAcquire(context()));

        // 第 1 次允许后剩余 1，第 2 次允许后剩余 0；拒绝时剩余 0，而不是配置容量 2。
        verify(tracingContext, atLeastOnce()).addEvent(eq("rl.request_allowed"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(1L).equals(attrs.get("remaining_capacity"))));
        verify(tracingContext, atLeastOnce()).addEvent(eq("rl.request_allowed"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(0L).equals(attrs.get("remaining_capacity"))));
        verify(tracingContext, never()).addEvent(eq("rl.request_allowed"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(2L).equals(attrs.get("remaining_capacity"))));
        verify(tracingContext).addEvent(eq("rl.request_rejected"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(0L).equals(attrs.get("remaining_capacity"))));
        verify(tracingContext, never()).addEvent(eq("rl.request_rejected"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(2L).equals(attrs.get("remaining_capacity"))));

        verify(structuredLogger).logBusinessEvent(eq("rate_limit_allowed"),
                argThat((Map<String, Object> data) -> Long.valueOf(1L).equals(data.get("remaining_capacity"))),
                eq(tracingContext));
        verify(structuredLogger, atLeastOnce()).logBusinessEvent(eq("rate_limit_allowed"),
                argThat((Map<String, Object> data) -> Long.valueOf(0L).equals(data.get("remaining_capacity"))),
                eq(tracingContext));
        verify(structuredLogger).logBusinessEvent(eq("rate_limit_rejected"),
                argThat((Map<String, Object> data) -> Long.valueOf(0L).equals(data.get("remaining_capacity"))),
                eq(tracingContext));
        verify(structuredLogger, never()).logBusinessEvent(eq("rate_limit_rejected"),
                argThat((Map<String, Object> data) -> Long.valueOf(2L).equals(data.get("remaining_capacity"))),
                eq(tracingContext));
    }

    @Test
    @DisplayName("底层返回 -1（未知）时事件与日志不输出 remaining_capacity")
    void unknownRemainingCapacityIsOmitted() {
        RateLimiter delegate = mock(RateLimiter.class);
        RateLimitConfig config = RateLimitConfig.builder()
                .algorithm("redis-sliding-window")
                .capacity(5L)
                .rate(5L)
                .scope("service")
                .build();
        when(delegate.getConfig()).thenReturn(config);
        when(delegate.getRemainingCapacity()).thenReturn(-1L);
        when(delegate.tryAcquire(any(RateLimitContext.class))).thenReturn(true, false);
        RateLimiterTracingWrapper wrapper = new RateLimiterTracingWrapper(delegate, structuredLogger);

        assertTrue(wrapper.tryAcquire(context()));
        assertFalse(wrapper.tryAcquire(context()));

        verify(tracingContext).addEvent(eq("rl.request_allowed"),
                argThat((Map<String, Object> attrs) -> !attrs.containsKey("remaining_capacity")));
        verify(tracingContext).addEvent(eq("rl.request_rejected"),
                argThat((Map<String, Object> attrs) -> !attrs.containsKey("remaining_capacity")));
        verify(structuredLogger).logBusinessEvent(eq("rate_limit_allowed"),
                argThat((Map<String, Object> data) -> !data.containsKey("remaining_capacity")),
                eq(tracingContext));
        verify(structuredLogger).logBusinessEvent(eq("rate_limit_rejected"),
                argThat((Map<String, Object> data) -> !data.containsKey("remaining_capacity")),
                eq(tracingContext));
    }

    @Test
    @DisplayName("ScopedRateLimiterWrapper 嵌套装配下 remaining_capacity 取作用域内真实剩余值")
    void scopedWrapperNestingUsesRuntimeCapacity() {
        RateLimitConfig config = RateLimitConfig.builder()
                .algorithm("token-bucket")
                .capacity(1L)
                .rate(0L)
                .scope("service")
                .build();
        // 与 ComponentFactory.createScopedRateLimiter 的装配顺序一致：
        // 外层追踪包装器 -> ScopedRateLimiterWrapper -> 内层追踪包装器(具体算法)
        ScopedRateLimiterWrapper scoped = new ScopedRateLimiterWrapper(config,
                c -> new RateLimiterTracingWrapper(new TokenBucketRateLimiter(c), structuredLogger));
        RateLimiterTracingWrapper outer = new RateLimiterTracingWrapper(scoped, structuredLogger);

        assertTrue(outer.tryAcquire(context()));
        assertEquals(0L, outer.getRemainingCapacity(), "外层读到的应是作用域内令牌桶的剩余值");
        assertFalse(outer.tryAcquire(context()));

        verify(tracingContext, atLeastOnce()).addEvent(eq("rl.request_allowed"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(0L).equals(attrs.get("remaining_capacity"))));
        verify(tracingContext, never()).addEvent(eq("rl.request_allowed"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(1L).equals(attrs.get("remaining_capacity"))));
        verify(tracingContext, atLeastOnce()).addEvent(eq("rl.request_rejected"),
                argThat((Map<String, Object> attrs) -> Long.valueOf(0L).equals(attrs.get("remaining_capacity"))));
        verify(structuredLogger, atLeastOnce()).logBusinessEvent(eq("rate_limit_allowed"),
                argThat((Map<String, Object> data) -> Long.valueOf(0L).equals(data.get("remaining_capacity"))),
                eq(tracingContext));
        verify(structuredLogger, atLeastOnce()).logBusinessEvent(eq("rate_limit_rejected"),
                argThat((Map<String, Object> data) -> Long.valueOf(0L).equals(data.get("remaining_capacity"))),
                eq(tracingContext));
    }
}
