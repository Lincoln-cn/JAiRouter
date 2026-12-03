package org.unreal.modelrouter.router.ratelimit.impl;

import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.ratelimit.RateLimitConfig;
import org.unreal.modelrouter.router.ratelimit.RateLimitContext;

import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issue #1384：滑动窗口限流必须用 {@link System#nanoTime()} 时间基准（可注入时钟），
 * 墙钟（currentTimeMillis）被 NTP 前跳会让窗口瞬时放行超发。
 * <p>
 * A/B：把实现改回 {@code System.currentTimeMillis()}，注入时钟不再起作用，
 * rollsWindowForward 用例转红。
 */
class SlidingWindowRateLimiterClockTest {

    private static final long T0 = 10_000_000_000L;

    private static final class MutableClock implements LongSupplier {
        private long nanos;

        MutableClock(final long startNanos) {
            this.nanos = startNanos;
        }

        @Override
        public long getAsLong() {
            return nanos;
        }

        void advance(final long deltaNanos) {
            nanos += deltaNanos;
        }

        void set(final long newNanos) {
            nanos = newNanos;
        }
    }

    private RateLimitConfig config(final long ratePerSecond) {
        return new RateLimitConfig("sliding-window", ratePerSecond, ratePerSecond, "global");
    }

    private RateLimitContext context() {
        return new RateLimitContext(ModelServiceRegistry.ServiceType.chat, "gpt-4", "203.0.113.7", 1, null, null);
    }

    @Test
    void injectedClock_rollsWindowForward() {
        final MutableClock clock = new MutableClock(T0);
        final SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(config(2), clock);

        assertThat(limiter.tryAcquire(context())).isTrue();
        assertThat(limiter.tryAcquire(context())).isTrue();
        assertThat(limiter.tryAcquire(context()))
                .as("窗口内填满后必须拒绝")
                .isFalse();

        clock.advance(1_000_000_001L);
        assertThat(limiter.tryAcquire(context()))
                .as("注入时钟推进超过 1 秒窗口后必须放行（#1384: 时钟基准可注入）")
                .isTrue();
    }

    @Test
    void clockRollback_doesNotClearWindow() {
        final MutableClock clock = new MutableClock(T0);
        final SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(config(1), clock);

        assertThat(limiter.tryAcquire(context())).isTrue();
        assertThat(limiter.tryAcquire(context())).isFalse();

        clock.set(T0 - 500_000_000L);
        assertThat(limiter.tryAcquire(context()))
                .as("时钟回拨 500ms 不得清空窗口造成瞬时放行（#1384）")
                .isFalse();
    }

    @Test
    void basicLimit_enforcedWithinWindow() {
        final MutableClock clock = new MutableClock(T0);
        final SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(config(2), clock);

        assertThat(limiter.tryAcquire(context())).isTrue();
        assertThat(limiter.tryAcquire(context())).isTrue();
        assertThat(limiter.getRemainingCapacity()).isZero();
        assertThat(limiter.tryAcquire(context())).isFalse();

        clock.advance(1_000_000_001L);
        assertThat(limiter.getRemainingCapacity()).isEqualTo(2);
        assertThat(limiter.tryAcquire(context())).isTrue();
    }
}
