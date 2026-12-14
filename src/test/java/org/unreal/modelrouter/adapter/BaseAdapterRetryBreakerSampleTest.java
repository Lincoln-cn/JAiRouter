package org.unreal.modelrouter.router.adapter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.unreal.modelrouter.common.util.ApplicationContextProvider;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.client.TracingWebClientFactory;
import org.unreal.modelrouter.persistence.repository.ModelCallStatsRepository;
import org.unreal.modelrouter.router.adapter.checker.CapabilityChecker;
import org.unreal.modelrouter.router.adapter.error.AdapterErrorHandler;
import org.unreal.modelrouter.router.adapter.error.ErrorResponseBuilder;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.adapter.retry.RetryPolicy;
import org.unreal.modelrouter.router.adapter.selector.InstanceSelector;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.tracing.AdapterTracingManager;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;

import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1286：重试的中间失败不得计入熔断样本。
 *
 * <p>缺陷形态：{@code BaseAdapter.processRequestWithRetry} 的失败回调对每次失败的尝试都
 * {@code recordCompleteCall(...)}，而 {@code willRetry} 的判定在其之后 ⇒ 「1 个请求重试 3 次」
 * 会记成 3 个独立的实例失败样本，熔断阈值（默认 5 / 60s）被重试倍数放大打穿。</p>
 *
 * <p>本测试走真实的 {@code processRequest → processRequestWithRetry → 重试} 链路，
 * 记账用真实 {@link AdapterMetricsRecorder}（INSTANCE_FAILURE → recordCallFailure 的分类逻辑真实生效），
 * 熔断样本转发到真实 {@link CircuitBreakerManager}（阈值默认 5），断言「熔断样本数」与「熔断状态」。</p>
 *
 * <p>夹具与 {@code BaseAdapterTimeoutRetryIdempotencyTest} 同款（#1277），判定用真实
 * {@link RetryPolicy}（spy 仅把重试延迟置 0）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BaseAdapter 中间重试失败不计入熔断样本（#1286）")
class BaseAdapterRetryBreakerSampleTest {

    private static final ModelServiceRegistry.ServiceType CHAT = ModelServiceRegistry.ServiceType.chat;
    private static final String MODEL = "test-model";
    private static final String INSTANCE_URL = "http://host-a:8080";

    private static final WebClientRequestException WRAPPED_READ_TIMEOUT = new WebClientRequestException(
            io.netty.handler.timeout.ReadTimeoutException.INSTANCE,
            HttpMethod.POST, URI.create("http://upstream:8080"), new HttpHeaders());

    private static final WebClientRequestException WRAPPED_CONNECT_REFUSED = new WebClientRequestException(
            new ConnectException("Connection refused"),
            HttpMethod.POST, URI.create("http://upstream:8080"), new HttpHeaders());

    @Mock
    private ModelServiceRegistry registry;
    @Mock
    private InstanceSelector instanceSelector;
    @Mock
    private AdapterErrorHandler errorHandler;
    @Mock
    private AdapterTracingManager tracingManager;
    @Mock
    private ErrorResponseBuilder errorResponseBuilder;
    @Mock
    private CapabilityChecker capabilityChecker;
    @Mock
    private TracingWebClientFactory tracingFactory;
    @Mock
    private WebClient webClient;
    @Mock
    private ServerHttpRequest httpRequest;
    @Mock
    private MetricsCollector metricsCollector;
    @Mock
    private ModelCallStatsRepository statsRepository;

    /** 真实熔断器：本测试的被测观测量（默认阈值 5、窗口 60s）。 */
    private CircuitBreakerManager circuitBreakerManager;
    /** 真实记账器：INSTANCE_FAILURE → registry.recordCallFailure 的分类逻辑真实生效。 */
    private AdapterMetricsRecorder metricsRecorder;
    /** 真实判定逻辑；仅 spy 覆盖重试延迟，避免测试真实等待 1s/2s。 */
    private RetryPolicy retryPolicy;

    private MockedStatic<ApplicationContextProvider> acpMock;
    private TestAdapter adapter;
    private ModelRouterProperties.ModelInstance instanceA;

    @BeforeEach
    void setUp() {
        circuitBreakerManager = new CircuitBreakerManager();
        metricsRecorder = new AdapterMetricsRecorder(metricsCollector, statsRepository, registry);
        // 复刻生产链路：ModelServiceRegistry 的熔断记账转发给真实 CircuitBreakerManager
        lenient().doAnswer(inv -> {
            ModelRouterProperties.ModelInstance inst = inv.getArgument(1);
            circuitBreakerManager.recordFailure(inst.getInstanceId(), inst.getBaseUrl());
            return null;
        }).when(registry).recordCallFailure(any(), any(), anyLong(), any(), any());
        lenient().doAnswer(inv -> {
            ModelRouterProperties.ModelInstance inst = inv.getArgument(1);
            circuitBreakerManager.recordSuccess(inst.getInstanceId(), inst.getBaseUrl());
            return null;
        }).when(registry).recordCallComplete(any(), any(), anyLong(), anyBoolean());

        // chat 口径：maxRetries=2 ⇒ 可重试错误最多 3 次尝试
        retryPolicy = createRetryPolicy(2);

        acpMock = mockStatic(ApplicationContextProvider.class);
        acpMock.when(() -> ApplicationContextProvider.getBean(TracingWebClientFactory.class))
                .thenReturn(tracingFactory);
        lenient().when(tracingFactory.createTracingWebClient(anyString())).thenReturn(webClient);
        lenient().when(httpRequest.getHeaders()).thenReturn(new HttpHeaders());
        lenient().when(errorHandler.classifyError(any())).thenReturn("503");
        lenient().when(errorResponseBuilder.buildErrorResponse(any(Throwable.class)))
                .thenAnswer(inv -> Mono.error((Throwable) inv.getArgument(0)));

        adapter = buildAdapter();

        instanceA = createInstance("instA", INSTANCE_URL, "/v1/chat/completions");
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        // 单实例：重试回退到同实例，避免换实例把样本归属搅浑
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any())).thenReturn(instanceA);
    }

    @AfterEach
    void tearDown() {
        acpMock.close();
    }

    // ==================== #1286 核心行为 ====================

    @Test
    @DisplayName("RT-1286-01: 2 个请求各经历 3 次尝试失败 → 熔断样本 2 个而非 6 个，阈值 5 不熔断")
    void intermediateRetryFailuresAreNotBreakerSamples() {
        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_CONNECT_REFUSED);
        };

        for (int i = 0; i < 2; i++) {
            StepVerifier.create(adapter.doProcessRequest(new Object(), "Bearer test", httpRequest,
                            CHAT, MODEL, processor))
                    .expectError(WebClientRequestException.class)
                    .verify();
        }

        assertEquals(6, calls.get(),
                "2 个请求 × 3 次尝试（maxRetries=2），中间重试确实都发出去了");
        // 修复前这里是 6 次：每次失败尝试都被记成独立实例失败样本（Mockito 会报 But was 6 times）
        verify(registry, times(2)).recordCallFailure(any(), any(), anyLong(), any(), any());
        assertEquals(CircuitBreaker.State.CLOSED,
                circuitBreakerManager.getState(null, INSTANCE_URL),
                "只有 2 个最终失败样本（< 阈值 5），熔断器不应打开");
    }

    @Test
    @DisplayName("RT-1286-02: 同一实例连续 5 次最终失败（读超时不重试）→ 熔断器打开")
    void fiveFinalFailuresOpenBreaker() {
        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_READ_TIMEOUT);
        };

        for (int i = 0; i < 5; i++) {
            StepVerifier.create(adapter.doProcessRequest(new Object(), "Bearer test", httpRequest,
                            CHAT, MODEL, processor))
                    .expectError(WebClientRequestException.class)
                    .verify();
        }

        assertEquals(5, calls.get(),
                "chat 响应读超时不得重试：每请求恰好 1 次尝试，5 个请求 5 个最终失败");
        verify(registry, times(5)).recordCallFailure(any(), any(), anyLong(), any(), any());
        assertEquals(CircuitBreaker.State.OPEN,
                circuitBreakerManager.getState(null, INSTANCE_URL),
                "连续 5 次最终失败达到默认阈值，熔断器必须打开");
    }

    @Test
    @DisplayName("RT-1286-03: 第 1 次建连失败、第 2 次成功 → 中间失败不产生失败样本")
    void successfulRetryProducesNoFailureSample() {
        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            if (calls.incrementAndGet() == 1) {
                return Mono.error(WRAPPED_CONNECT_REFUSED);
            }
            return Mono.just(ResponseEntity.ok("ok"));
        };

        StepVerifier.create(adapter.doProcessRequest(new Object(), "Bearer test", httpRequest,
                        CHAT, MODEL, processor))
                .expectNextCount(1)
                .verifyComplete();

        assertEquals(2, calls.get(), "第 1 次建连失败 + 重试 1 次成功");
        verify(registry, never()).recordCallFailure(any(), any(), anyLong(), any(), any());
        verify(registry, times(1)).recordCallComplete(eq(CHAT), eq(instanceA), anyLong(), eq(true));
        assertEquals(CircuitBreaker.State.CLOSED,
                circuitBreakerManager.getState(null, INSTANCE_URL),
                "重试成功的请求不产生失败样本，失败计数保持 0");
    }

    // ==================== Helpers ====================

    private static ModelRouterProperties.ModelInstance createInstance(
            String name, String baseUrl, String path) {
        ModelRouterProperties.ModelInstance inst = new ModelRouterProperties.ModelInstance();
        inst.setName(name);
        inst.setBaseUrl(baseUrl);
        inst.setPath(path);
        return inst;
    }

    /** 真实判定逻辑的 spy：仅覆盖重试延迟，避免测试真实等待 1s/2s。 */
    private RetryPolicy createRetryPolicy(int maxRetries) {
        RetryPolicy policy = spy(new RetryPolicy(
                maxRetries, Duration.ofSeconds(1), Duration.ofSeconds(1), 0.5));
        lenient().doReturn(0L).when(policy).calculateRetryDelay(anyInt());
        return policy;
    }

    private TestAdapter buildAdapter() {
        AdapterContext context = new AdapterContext(registry, new ObjectMapper(), null);
        RequestProcessingSupport requestSupport = new RequestProcessingSupport(
                null, null, instanceSelector, null, null, null, null);
        ResilienceSupport resilienceSupport = new ResilienceSupport(
                capabilityChecker, errorHandler, retryPolicy, metricsRecorder,
                tracingManager, errorResponseBuilder);
        return new TestAdapter(context, requestSupport, resilienceSupport);
    }

    /**
     * 与 BaseAdapterFailoverTest 同款：暴露 processRequest 的测试壳。
     */
    private static class TestAdapter extends BaseAdapter {

        TestAdapter(AdapterContext context, RequestProcessingSupport requestSupport,
                    ResilienceSupport resilienceSupport) {
            super(context, requestSupport, resilienceSupport);
        }

        @Override
        protected String getAdapterType() {
            return "test";
        }

        @Override
        public AdapterCapabilities supportCapability() {
            return AdapterCapabilities.builder().chat(true).build();
        }

        @SuppressWarnings("unchecked")
        Mono<?> doProcessRequest(Object request, String auth, ServerHttpRequest httpRequest,
                                 ModelServiceRegistry.ServiceType serviceType, String modelName,
                                 BaseAdapter.RequestProcessor<?> processor) {
            return processRequest(request, auth, httpRequest, serviceType, modelName,
                    (BaseAdapter.RequestProcessor<Object>) processor);
        }
    }
}
