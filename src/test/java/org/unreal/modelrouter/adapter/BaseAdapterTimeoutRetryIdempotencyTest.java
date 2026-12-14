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
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.unreal.modelrouter.common.util.ApplicationContextProvider;
import org.unreal.modelrouter.monitor.tracing.client.TracingWebClientFactory;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * 行为层验证 #1277：BaseAdapter 重试链路对「响应读超时」与「建连失败」的处理不同。
 *
 * <p>与 {@code RetryPolicyNonIdempotentTimeoutTest}（纯判定层）互补，这里走真实的
 * {@code processRequest → processRequestWithRetry → 换实例重发} 链路，断言 processor
 * 实际被调用的次数（= 请求实际发给上游的次数）。</p>
 *
 * <p>判定用真实 {@link RetryPolicy}（spy 仅把重试延迟置 0 避免测试等待 1s/2s），
 * 因此断言的是「RetryPolicy 判定 + BaseAdapter 执行」的端到端行为。
 * 夹具与 {@code BaseAdapterFailoverTest} 同款。</p>
 */
@ExtendWith(MockitoExtension.class)
class BaseAdapterTimeoutRetryIdempotencyTest {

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
    private AdapterMetricsRecorder metricsRecorder;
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

    /** 真实判定逻辑；仅 spy 覆盖重试延迟，避免测试真实等待 1s/2s。 */
    private RetryPolicy retryPolicy;

    private MockedStatic<ApplicationContextProvider> acpMock;
    private TestAdapter adapter;

    @BeforeEach
    void setUp() {
        // chat 口径：maxRetries=2 ⇒ 最多 3 次尝试（canRetry 按构造字段判次数）
        retryPolicy = createRetryPolicy(2);

        acpMock = mockStatic(ApplicationContextProvider.class);
        acpMock.when(() -> ApplicationContextProvider.getBean(TracingWebClientFactory.class))
                .thenReturn(tracingFactory);
        lenient().when(tracingFactory.createTracingWebClient(anyString())).thenReturn(webClient);
        lenient().when(httpRequest.getHeaders()).thenReturn(new HttpHeaders());

        adapter = buildAdapter();

        lenient().when(errorHandler.classifyError(any())).thenReturn("503");
        lenient().when(errorResponseBuilder.buildErrorResponse(any(Throwable.class)))
                .thenAnswer(inv -> Mono.error((Throwable) inv.getArgument(0)));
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

    @AfterEach
    void tearDown() {
        acpMock.close();
    }

    // ==================== #1277 核心行为 ====================

    @Test
    @DisplayName("RT-1277-201: chat 响应读超时 → 不重试，上游只收到 1 次请求")
    void chatReadTimeoutIsNotRetried() {
        ModelRouterProperties.ModelInstance instanceA =
                createInstance("instA", "http://host-a:8080", "/v1/chat/completions");
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);

        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_READ_TIMEOUT);
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result)
                .expectError(WebClientRequestException.class)
                .verify();

        assertEquals(1, calls.get(),
                "chat 响应读超时不得重试：上游可能已生成并计费，重发会重复计费");
    }

    @Test
    @DisplayName("RT-1277-202: chat 建连失败 → 仍重试（请求没写出去），3 次尝试（maxRetries=2）")
    void chatConnectFailureStillRetries() {
        ModelRouterProperties.ModelInstance instanceA =
                createInstance("instA", "http://host-a:8080", "/v1/chat/completions");
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        // 单实例：重试回退到同实例，避免换实例把次数断言搅浑
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any())).thenReturn(instanceA);

        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_CONNECT_REFUSED);
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result)
                .expectError(WebClientRequestException.class)
                .verify();

        assertEquals(3, calls.get(),
                "建连失败 = 请求未写出，应当重试：首次 + 2 次重试（chat maxRetries=2）");
    }

    @Test
    @DisplayName("RT-1277-203: tts 读超时 → 不重试（#827 媒体类回归保护）")
    void ttsReadTimeoutIsNotRetried() {
        retryPolicy = createRetryPolicy(1);
        adapter = buildAdapter();
        ModelRouterProperties.ModelInstance instanceA =
                createInstance("instA", "http://host-a:8080", "/v1/audio/speech");
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);

        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_READ_TIMEOUT);
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.tts, "test-model", processor);

        StepVerifier.create(result)
                .expectError(WebClientRequestException.class)
                .verify();

        assertEquals(1, calls.get(),
                "tts 读超时不得重试：上游可能已生成并计费（#827 现状不得回退）");
    }

    @Test
    @DisplayName("RT-1277-204: tts 建连失败 → 仍重试，恰好 2 次（首试 + 1 次重试，tts maxRetries=1）")
    void ttsConnectFailureRetriesTwice() {
        retryPolicy = createRetryPolicy(1);
        adapter = buildAdapter();
        ModelRouterProperties.ModelInstance instanceA =
                createInstance("instA", "http://host-a:8080", "/v1/audio/speech");
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any())).thenReturn(instanceA);

        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_CONNECT_REFUSED);
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.tts, "test-model", processor);

        StepVerifier.create(result)
                .expectError(WebClientRequestException.class)
                .verify();

        assertEquals(2, calls.get(),
                "建连失败对媒体类也可安全重试：首试 + 1 次重试（tts maxRetries=1）");
    }

    @Test
    @DisplayName("RT-1277-205: 开关 true 时 chat 读超时恢复重试（3 次尝试）")
    void chatReadTimeoutRetriesWhenSwitchEnabled() {
        retryPolicy.setNonIdempotentTimeoutRetry(true);
        ModelRouterProperties.ModelInstance instanceA =
                createInstance("instA", "http://host-a:8080", "/v1/chat/completions");
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any())).thenReturn(instanceA);

        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_READ_TIMEOUT);
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result)
                .expectError(WebClientRequestException.class)
                .verify();

        assertEquals(3, calls.get(),
                "jairouter.router.retry.non-idempotent-timeout=true 恢复旧行为：读超时也重试（首次 + 2 次）");
    }

    @Test
    @DisplayName("RT-1277-206: 开关 true 也放行不了 tts 读超时（媒体类保护优先于开关）")
    void ttsReadTimeoutStillNotRetriedWhenSwitchEnabled() {
        retryPolicy = createRetryPolicy(1);
        adapter = buildAdapter();
        retryPolicy.setNonIdempotentTimeoutRetry(true);
        ModelRouterProperties.ModelInstance instanceA =
                createInstance("instA", "http://host-a:8080", "/v1/audio/speech");
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);

        AtomicInteger calls = new AtomicInteger();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            calls.incrementAndGet();
            return Mono.error(WRAPPED_READ_TIMEOUT);
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.tts, "test-model", processor);

        StepVerifier.create(result)
                .expectError(WebClientRequestException.class)
                .verify();

        assertEquals(1, calls.get(),
                "开关只作用于 chat / embedding 的读超时分支，媒体类保护优先级更高");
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
