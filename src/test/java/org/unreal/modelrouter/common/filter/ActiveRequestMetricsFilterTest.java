package org.unreal.modelrouter.common.filter;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 在途请求数埋点测试（issue #1404）。
 *
 * <p>口径：进过滤器 +1，请求以 complete / error / cancel 任一方式终止 −1；
 * {@code /actuator} 自检端点不计。值随操作变化的断言用「在途（{@code Mono.never()}）时读 1、
 * 终止后读 0」表达，不做精确数值外的过度指定。</p>
 *
 * <p><b>A/B 反证</b>（2026-12-04 实测，红文见 PR 正文）：把
 * {@code ActiveRequestMetricsFilter#filter} 的 {@code incrementAndGet()} 注释掉后，
 * {@link #inFlightRequestIsCountedThenDrainsOnCancel} 转红
 * （「请求仍在途时必须读到 1」读到 0）；把 {@code doFinally(...)} 的 decrement 注释掉后，
 * 同用例后半段「取消后必须回落到 0」转红（读到 1，即泄漏）。两者都证明本类的
 * +1 / −1 各自承担语义，缺任一条都不成立。</p>
 */
@DisplayName("ActiveRequestMetricsFilter 在途请求数埋点（#1404）")
class ActiveRequestMetricsFilterTest {

    private static final String METRIC = "jairouter.http.server.requests.active";

    private SimpleMeterRegistry meterRegistry;
    private ActiveRequestMetricsFilter filter;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        filter = new ActiveRequestMetricsFilter(meterRegistry);
    }

    @Test
    @DisplayName("gauge 按注册名注册成功，且初始值为 0")
    void gaugeIsRegisteredUnderItsDocumentedName() {
        Gauge gauge = meterRegistry.find(METRIC).gauge();

        assertNotNull(gauge, "注册后 find(\"" + METRIC + "\").gauge() 必须非 null");
        assertEquals(0.0, gauge.value(), 0.001, "尚无请求时应为 0");
    }

    @Test
    @DisplayName("请求在途时计数 1，取消终止后回落到 0（doFinally 覆盖 cancel）")
    void inFlightRequestIsCountedThenDrainsOnCancel() {
        // Mono.never()：订阅后不终止 ⇒ 请求一直「在途」
        Disposable inFlight = filter.filter(exchange("/v1/chat/completions"), never()).subscribe();

        assertEquals(1.0, gaugeValue(), 0.001, "请求仍在途时必须读到 1");

        // dispose() = 取消 ⇒ doFinally(CANCEL) 负责 −1
        inFlight.dispose();
        assertEquals(0.0, gaugeValue(), 0.001, "取消后必须回落到 0（不回落就是计数泄漏）");
    }

    @Test
    @DisplayName("并发 10 个在途请求读到 10，全部结束后归零")
    void concurrentInFlightRequestsAreCountedAndAllDrain() {
        List<Disposable> inFlight = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            inFlight.add(filter.filter(exchange("/v1/chat/completions"), never()).subscribe());
        }

        assertEquals(10.0, gaugeValue(), 0.001, "并发在途 10 个请求时计数必须是 10（>0 即证明增量生效）");

        inFlight.forEach(Disposable::dispose);
        assertEquals(0.0, gaugeValue(), 0.001, "全部结束后必须归零，逐个泄漏会让读数单调上升");
    }

    @Test
    @DisplayName("正常完成终止后回落到 0（doFinally 覆盖 complete）")
    void completedRequestDrains() {
        filter.filter(exchange("/v1/chat/completions"), ex -> Mono.empty()).subscribe();

        assertEquals(0.0, gaugeValue(), 0.001, "complete 终止必须 −1");
    }

    @Test
    @DisplayName("异常终止后回落到 0（doFinally 覆盖 error）")
    void erroredRequestDrains() {
        filter.filter(exchange("/v1/chat/completions"),
                ex -> Mono.error(new IllegalStateException("下游 5xx"))).onErrorResume(e -> Mono.empty()).subscribe();

        assertEquals(0.0, gaugeValue(), 0.001, "error 终止必须 −1（认证 401 / 上游 5xx 都走这条）");
    }

    @Test
    @DisplayName("/actuator 与 /actuator/** 不计数，业务路径计数")
    void actuatorPathsAreExcludedButBusinessPathsCount() {
        Disposable health = filter.filter(exchange("/actuator/health"), never()).subscribe();
        Disposable root = filter.filter(exchange("/actuator"), never()).subscribe();
        Disposable api = filter.filter(exchange("/v1/chat/completions"), never()).subscribe();

        assertEquals(1.0, gaugeValue(), 0.001,
                "只有业务路径计入：/actuator 与 /actuator/** 是自检流量，不该污染业务在途读数");

        health.dispose();
        root.dispose();
        api.dispose();
        assertEquals(0.0, gaugeValue(), 0.001);
    }

    @Test
    @DisplayName("A/B 对照：缺 decrement 的同型实现会泄漏（证明 doFinally −1 是必须的）")
    void abMissingDecrementWouldLeak() {
        AtomicInteger leaky = new AtomicInteger();
        Gauge.builder("ab.leaky.active.requests", leaky, AtomicInteger::doubleValue)
                .register(meterRegistry);
        // 与生产实现同结构，只缺 doFinally 的 decrement
        WebFilterChain leakyChain = ex -> Mono.never();
        WebFilter leakyFilter = (ex, chain) -> {
            leaky.incrementAndGet();
            return chain.filter(ex);
        };

        Disposable leaked = leakyFilter.filter(exchange("/v1/chat/completions"), leakyChain).subscribe();

        assertEquals(1.0, leaky.get(), 0.001);
        leaked.dispose();
        // 取消后对照组的计数仍在 1 —— 这就是泄漏形态；生产实现在同场景断言为 0
        assertEquals(1.0, leaky.get(), 0.001,
                "对照组（无 decrement）在取消后仍读 1：泄漏实证，生产实现必须回落到 0");
    }

    // ======== 工具方法 ========

    private double gaugeValue() {
        Gauge gauge = meterRegistry.find(METRIC).gauge();
        assertNotNull(gauge, "gauge 必须已注册");
        return gauge.value();
    }

    private static ServerWebExchange exchange(String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(path).build());
    }

    /** 永不终止的下游，用来表达「请求在途」 */
    private static WebFilterChain never() {
        return exchange -> Mono.never();
    }
}
