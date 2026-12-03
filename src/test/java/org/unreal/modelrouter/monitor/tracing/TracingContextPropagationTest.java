package org.unreal.modelrouter.monitor.tracing;

import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ThreadLocalAccessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.slf4j.MDC;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditEntity;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditRepository;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditServiceImpl;
import org.unreal.modelrouter.common.filter.RequestIdWebFilter;
import org.unreal.modelrouter.common.util.JacksonHelper;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Reactor 跨线程上下文传播的守卫（issue #1392）。
 *
 * <p>守护的事实：请求入口写下的 traceId（{@code TracingContextHolder} 的 ThreadLocal 与 MDC）
 * 必须在 {@code Schedulers.boundedElastic()} 上仍可读 —— 异步审计落库
 * （{@code config_change_audit_log.trace_id}）与日志 {@code %X{traceId:-}} 都靠它。</p>
 *
 * <p>修法 = 三件套：{@code io.micrometer:context-propagation} 依赖（否则
 * {@code contextCapture()} 是 no-op）+ {@code Hooks.enableAutomaticContextPropagation()} +
 * 两个 {@code ThreadLocalAccessor}（{@link TracingContextThreadLocalAccessor} 与
 * {@link MdcThreadLocalAccessor}，经 {@code META-INF/services} 自动注册）。三者缺一即回归。</p>
 *
 * <p>测试不起 Spring 上下文，因此 {@code @BeforeAll} 里自己打开 Hooks（与
 * {@code ModelRouterApplication.main} 里的调用等价、幂等）。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.2
 */
@DisplayName("Reactor 跨线程上下文传播（#1392）")
class TracingContextPropagationTest {

    @BeforeAll
    static void enableAutomaticContextPropagation() {
        Hooks.enableAutomaticContextPropagation();
    }

    @AfterEach
    void cleanUp() {
        TracingContextHolder.setCurrentContext(null);
        MDC.remove(RequestIdWebFilter.MDC_TRACE_ID_KEY);
    }

    // ==================== 装配自检（反空转） ====================

    @Test
    @DisplayName("两个 ThreadLocalAccessor 都已进 ContextRegistry（ServiceLoader 真的装载了）")
    void accessorsAreRegistered() {
        final List<String> keys = ContextRegistry.getInstance().getThreadLocalAccessors().stream()
                .map(ThreadLocalAccessor::key)
                .map(String::valueOf)
                .toList();

        assertTrue(keys.contains(TracingContextThreadLocalAccessor.KEY),
                "TracingContextHolder 的 accessor 未注册，跨线程传播会静默失效；已注册 key=" + keys);
        assertTrue(keys.contains("cp.slf4j"),
                "MDC 的 accessor 未注册（context-propagation 自带的 Slf4jThreadLocalAccessor 走不了 "
                        + "ServiceLoader），%X{traceId} 在异步线程会显示 -；已注册 key=" + keys);
    }

    // ==================== 传播：ThreadLocal ====================

    @Test
    @DisplayName("TracingContextHolder 的 ThreadLocal 跨 boundedElastic 仍可读")
    void tracingContextSurvivesBoundedElastic() {
        TracingContextHolder.setCurrentContext(contextWithTraceId("trace-hop-1"));

        StepVerifier.create(
                        Mono.fromCallable(TracingContextHolder::getCurrentTraceId)
                                .subscribeOn(Schedulers.boundedElastic())
                                .publishOn(Schedulers.boundedElastic())
                                .contextCapture())
                .expectNext("trace-hop-1")
                .verifyComplete();
    }

    @Test
    @DisplayName("MDC 的 traceId 跨 boundedElastic 仍可读（日志 %X{traceId:-} 不再显示 -）")
    void mdcTraceIdSurvivesBoundedElastic() {
        MDC.put(RequestIdWebFilter.MDC_TRACE_ID_KEY, "trace-hop-2");

        StepVerifier.create(
                        Mono.fromCallable(() -> MDC.get(RequestIdWebFilter.MDC_TRACE_ID_KEY))
                                .subscribeOn(Schedulers.boundedElastic())
                                .publishOn(Schedulers.boundedElastic())
                                .contextCapture())
                .expectNext("trace-hop-2")
                .verifyComplete();
    }

    @Test
    @DisplayName("RequestIdWebFilter 的 contextCapture 让下游在 boundedElastic 上仍能读到 traceId")
    void filterContextCaptureReachesBoundedElastic() {
        final AtomicReference<String> asyncMdc = new AtomicReference<>();
        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/config/services")
                        .header(TracingConstants.Headers.X_REQUEST_ID, "req-async-1")
                        .build());

        final WebFilterChain chain =
                e -> Mono.<Void>fromRunnable(() ->
                                asyncMdc.set(MDC.get(RequestIdWebFilter.MDC_TRACE_ID_KEY)))
                        .subscribeOn(Schedulers.boundedElastic());

        StepVerifier.create(new RequestIdWebFilter().filter(exchange, chain)).verifyComplete();

        assertEquals("req-async-1", asyncMdc.get(),
                "审计/调用历史在 boundedElastic 上读 MDC 拿不到值，trace_id 就会落空");
    }

    // ==================== 传播：审计落库（#1392 主症状） ====================

    @Test
    @DisplayName("审计在 boundedElastic 上落库时 trace_id 非空（MDC 路径）")
    void auditWriteOnBoundedElasticCarriesTraceIdFromMdc() {
        MDC.put(RequestIdWebFilter.MDC_TRACE_ID_KEY, "trace-audit-1");
        TracingContextHolder.setCurrentContext(contextWithTraceId("trace-audit-1"));

        final ConfigChangeAuditRepository repository = mock(ConfigChangeAuditRepository.class);
        final ConfigChangeAuditServiceImpl service =
                new ConfigChangeAuditServiceImpl(repository, JacksonHelper.getObjectMapper());

        StepVerifier.create(
                        Mono.fromRunnable(() -> service.recordConfigUpdate(
                                        "chat", "SERVICE_CONFIG", cfg("openai"), cfg("anthropic"),
                                        "admin", null, null))
                                .subscribeOn(Schedulers.boundedElastic())
                                .contextCapture())
                .verifyComplete();

        assertEquals("trace-audit-1", capturedTraceId(repository),
                "config_change_audit_log.trace_id 在异步路径恒 null 即 #1392 未修好");
    }

    @Test
    @DisplayName("MDC 为空时审计回落 TracingContextHolder（回落路径也要跨线程生效）")
    void auditWriteFallsBackToTracingContextAcrossThreads() {
        TracingContextHolder.setCurrentContext(contextWithTraceId("trace-audit-2"));

        final ConfigChangeAuditRepository repository = mock(ConfigChangeAuditRepository.class);
        final ConfigChangeAuditServiceImpl service =
                new ConfigChangeAuditServiceImpl(repository, JacksonHelper.getObjectMapper());

        StepVerifier.create(
                        Mono.fromRunnable(() -> service.recordConfigCreation(
                                        "chat", "SERVICE_CONFIG", cfg("openai"), "admin", null, null))
                                .subscribeOn(Schedulers.boundedElastic())
                                .contextCapture())
                .verifyComplete();

        assertEquals("trace-audit-2", capturedTraceId(repository),
                "MDC 取不到时必须回落 TracingContextHolder，且该回落同样要跨线程可见");
    }

    @Test
    @DisplayName("上下文真的没有时 trace_id 保持 null（取不到就 null 的语义不变）")
    void auditTraceIdStaysNullWhenNothingPropagated() {
        final ConfigChangeAuditRepository repository = mock(ConfigChangeAuditRepository.class);
        final ConfigChangeAuditServiceImpl service =
                new ConfigChangeAuditServiceImpl(repository, JacksonHelper.getObjectMapper());

        service.recordConfigDeletion("chat", "SERVICE_CONFIG", cfg("openai"), "admin", null, null);

        assertNull(capturedTraceId(repository),
                "没有任何上下文时应留空，不能编造一个 ID 塞进审计表");
    }

    // ==================== 工具 ====================

    private static String capturedTraceId(final ConfigChangeAuditRepository repository) {
        final ArgumentCaptor<ConfigChangeAuditEntity> captor =
                ArgumentCaptor.forClass(ConfigChangeAuditEntity.class);
        verify(repository).save(captor.capture());
        return captor.getValue().getTraceId();
    }

    private static Map<String, Object> cfg(final String adapter) {
        final Map<String, Object> config = new LinkedHashMap<>();
        config.put("adapter", adapter);
        return config;
    }

    private static TracingContext contextWithTraceId(final String traceId) {
        final TracingContext context = Mockito.mock(TracingContext.class);
        Mockito.when(context.getTraceId()).thenReturn(traceId);
        Mockito.when(context.isActive()).thenReturn(true);
        return context;
    }
}
