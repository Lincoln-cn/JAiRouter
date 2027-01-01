package org.unreal.modelrouter.monitor.tracing.config;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 组件特定配置
 *
 * <p>子段与消费方（issue #224 / #2139 逐项核对过）：</p>
 * <ul>
 *   <li>{@code http.enabled} 与 {@code http.excluded-paths} 由 {@code TracingWebFilter} 真正读取：关闭后不再创建
 *       HTTP 追踪 span，命中的路径跳过追踪（issue #2139 接线）；</li>
 *   <li>{@code load-balancer} / {@code rate-limiter} / {@code circuit-breaker} 的 {@code enabled} 由
 *       {@code TracingWrapperFactory} 真正读取，是行为开关。</li>
 * </ul>
 *
 * <p><b>已删除（issue #2139）</b>：{@code http.capture-headers} / {@code http.capture-body}，
 * 以及三个组件的 {@code capture-strategy} / {@code capture-algorithm} / {@code capture-state} /
 * {@code capture-statistics} —— 它们只被 /actuator/info 回显，不改变采集行为；按「不能接线就删」的
 * 配置诚实性原则删除，不再保留可设置却无效果的中间态。HTTP 侧真正生效的请求头列表由
 * {@code logging.capture-headers} 控制。此前（#224）已删除 database/cache/messaging 子树与
 * 更细粒度的 capture-* 字段。需要真实能力时，**先实现消费方，再按字段实名加回来**。</p>
 */
@Data
public class TracingComponentConfig {
    private HttpConfig http = new HttpConfig();
    private LoadBalancerConfig loadBalancer = new LoadBalancerConfig();
    private RateLimiterConfig rateLimiter = new RateLimiterConfig();
    private CircuitBreakerConfig circuitBreaker = new CircuitBreakerConfig();

    /** HTTP 侧插桩配置：由 {@code TracingWebFilter} 消费（issue #2139）。 */
    @Data
    public static class HttpConfig {
        private boolean enabled = true;
        private List<String> excludedPaths = new ArrayList<>();
    }

    /** 由 {@code TracingWrapperFactory} 消费 enabled 开关 */
    @Data
    public static class LoadBalancerConfig {
        private boolean enabled = true;
    }

    @Data
    public static class RateLimiterConfig {
        private boolean enabled = true;
    }

    @Data
    public static class CircuitBreakerConfig {
        private boolean enabled = true;
    }
}
