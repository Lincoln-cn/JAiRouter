package org.unreal.modelrouter.monitor.monitoring.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link SecurityMetrics} 启动计数守卫（issue #1405）。
 *
 * <p>缺陷形态（issue 描述）：构造器里对 {@code authenticationAttempts} 做了一次
 * {@code increment()}，导致 {@code jairouter.security.authentication.attempts} 在没有任何
 * 认证发生时就为 1（「启动即 1」的虚增）。
 *
 * <p>本测试守住两件事：
 * <ol>
 *   <li><b>构造后计数为 0</b> —— 构造器只登记、不自增；</li>
 *   <li><b>真实记账走 recordXxx()</b> —— 成功 / 失败 / JWT 校验的计数写进带 tag 的分片计数器。
 *       注意必须用 {@code counters()} 求和而不是 {@code counter()}：同名的无 tag 基础计数器
 *       恒为 0，{@code counter()} 可能取到它而遮蔽分片的真实计数。</li>
 * </ol>
 */
class SecurityMetricsStartupCountTest {

    private SimpleMeterRegistry registry;
    private SecurityMetrics securityMetrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        securityMetrics = new SecurityMetrics(registry);
    }

    /**
     * 对指标名下所有分片（含无 tag 基础计数器）求和。
     */
    private double counterSum(final String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    @Test
    @DisplayName("构造 SecurityMetrics 后认证尝试计数为 0（构造器不自增，#1405）")
    void startupDoesNotCountAuthenticationAttempt() {
        assertEquals(0.0, counterSum("jairouter.security.authentication.attempts"),
                "构造器不得自增认证尝试计数，否则启动后 attempts 即为 1 的虚增值");
    }

    @Test
    @DisplayName("recordAuthenticationSuccess 记入带 auth_type 的分片，分片求和为 1")
    void recordAuthenticationSuccessCountsShard() {
        securityMetrics.recordAuthenticationSuccess("jwt");
        assertEquals(1.0, counterSum("jairouter.security.authentication.successes"),
                "认证成功应记入带 auth_type 分片，而不是被恒 0 的基础计数器遮蔽");
    }

    @Test
    @DisplayName("recordJwtValidation 记入带 result 的分片，分片求和为 1")
    void recordJwtValidationCountsShard() {
        securityMetrics.recordJwtValidation(true);
        assertEquals(1.0, counterSum("jairouter.security.jwt.validations"),
                "JWT 校验应记入带 result 分片，而不是被恒 0 的基础计数器遮蔽");
    }
}
