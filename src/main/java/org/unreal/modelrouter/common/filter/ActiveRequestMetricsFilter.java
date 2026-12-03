package org.unreal.modelrouter.common.filter;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 在途 HTTP 请求数埋点过滤器（issue #1404）。
 *
 * <p>仪表盘概览的 {@code http.activeRequests} 读点此前**没有任何注册点**，{@code getGaugeValue}
 * 恒返回 {@code null}，前端该面板长期空白。本过滤器补上这条埋点：进入过滤器即 +1，
 * 请求终止（完成 / 出错 / 取消）即 −1，二者之差就是「当前正在处理的请求数」。</p>
 *
 * <p><b>为什么用 {@code doFinally} 而不是 {@code doOnComplete}</b>：WebFlux 的 {@code Mono<Void>}
 * 只以 complete 结束，但业务链可能以 {@code onError}（认证 401、上游 5xx）或 cancel（客户端断开、
 * 流式中断）终止；{@code doFinally(SignalType)} 覆盖 complete / error / cancel **三种**终止，
 * 缺任一条都会让计数只增不减（泄漏，读数单调上升）。测试
 * {@code ActiveRequestMetricsFilterTest} 对 error / cancel 两种终止各有一条用例守着。</p>
 *
 * <p><b>排除 {@code /actuator}}</b>：自检请求（{@code /actuator/health}、{@code /actuator/prometheus}
 * 等）由监控系统自己发起且频率高，计入会让「业务在途请求」读数被自检流量污染；
 * 埋点的读者（{@code DashboardMetricsController}）也是业务口径。只排除该前缀，其余路径
 * （含 {@code /v1/**}、{@code /api/**}、静态资源）一律计入。</p>
 *
 * <p><b>顺序</b>：{@link Ordered#HIGHEST_PRECEDENCE}，排在最外层，保证认证 401、参数校验 400、
 * 上游 5xx 等任何提前终止都在计数之内。与 {@code CachedBodyWebFilter} 同为最高优先级：
 * 二者互不依赖（本过滤器不读请求体、也不改写交换），谁先执行都不影响计数语义。</p>
 *
 * @author JAiRouter Team
 * @since 3.5.4
 */
@Slf4j
public class ActiveRequestMetricsFilter implements WebFilter, Ordered {

    /**
     * 注册名与 {@code DashboardMetricsController.METRIC_HTTP_SERVER_REQUESTS_ACTIVE} 逐字一致。
     *
     * <p>{@code DashboardMetricsControllerMetricsNameTest#everyMeterConstantMatchesItsRegistrationSource}
     * 会拿读点常量名到本文件里找带引号的字面量，改动任一侧必须同步另一侧（#1371）。</p>
     */
    static final String METRIC_ACTIVE_REQUESTS = "jairouter.http.server.requests.active";

    /** actuator 自检端点前缀：{@code /actuator} 本身与 {@code /actuator/**} 都不计入 */
    private static final String ACTUATOR_PREFIX = "/actuator";

    /** 在途请求数：进 +1，终止 −1 */
    private final AtomicInteger activeRequests = new AtomicInteger();

    /**
     * @param meterRegistry meter 注册表；为 {@code null} 时不注册 gauge（纯单测场景），计数仍生效
     */
    public ActiveRequestMetricsFilter(final MeterRegistry meterRegistry) {
        if (meterRegistry != null) {
            Gauge.builder(METRIC_ACTIVE_REQUESTS, activeRequests, AtomicInteger::doubleValue)
                    .description("当前正在处理的 HTTP 请求数（含未完成的流式响应）")
                    .register(meterRegistry);
        }
    }

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final WebFilterChain chain) {
        if (isExcluded(exchange)) {
            return chain.filter(exchange);
        }
        activeRequests.incrementAndGet();
        // doFinally 覆盖 complete / error / cancel 三种终止，见类 javadoc
        return chain.filter(exchange)
                .doFinally(signal -> activeRequests.decrementAndGet());
    }

    /**
     * 是否不计入埋点：仅排除 actuator 自检端点。
     */
    private boolean isExcluded(final ServerWebExchange exchange) {
        String path = exchange.getRequest().getPath().value();
        return path.equals(ACTUATOR_PREFIX) || path.startsWith(ACTUATOR_PREFIX + "/");
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
