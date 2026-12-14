package org.unreal.modelrouter.router.adapter;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.util.ApplicationContextProvider;
import org.unreal.modelrouter.monitor.tracing.client.TracingWebClientFactory;
import org.unreal.modelrouter.router.adapter.builder.RequestBuilder;
import org.unreal.modelrouter.router.adapter.error.AdapterErrorHandler;
import org.unreal.modelrouter.router.adapter.error.ErrorResponseBuilder;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.adapter.request.NonStreamingRequestProcessor;
import org.unreal.modelrouter.router.adapter.request.TokenUsageExtractor;
import org.unreal.modelrouter.router.adapter.retry.RetryPolicy;
import org.unreal.modelrouter.router.adapter.selector.InstanceSelector;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.tracing.AdapterTracingManager;
import org.unreal.modelrouter.router.adapter.checker.CapabilityChecker;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * issue #1435: 上游返回 200 + 非 JSON 正文（WAF 拦截页 / 网关错误页）时的重试边界——
 *
 * <p>① 单实例（换不到新实例）：只发出 <b>1</b> 次请求，不再重试同实例；
 * ② 两实例：发出 <b>2</b> 次请求，第二次换实例（URI 不同）；
 * ③ 最终失败以 {@link UpstreamResponseFormatException} 传播，且记账为
 * {@link AdapterMetricsRecorder.CallOutcome#UPSTREAM_FORMAT_ERROR}。</p>
 *
 * <p>用真实 {@link NonStreamingRequestProcessor}（真实 Jackson 解析路径）+ 真实
 * {@link WebClient}（ExchangeFunction 记录每次出站 URI）+ 真实 {@link RetryPolicy}。</p>
 */
@ExtendWith(MockitoExtension.class)
class UpstreamFormatRetryIntegrationTest {

    private static final String WAF_BODY = "<html><body>WAF_BLOCK_PAGE</body></html>";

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
    private org.springframework.context.ApplicationContext appContext;
    @Mock
    private ServerHttpRequest httpRequest;

    private ModelRouterProperties.ModelInstance instanceA;
    private ModelRouterProperties.ModelInstance instanceB;

    private TestAdapter adapter;
    private final List<String> requestedUrls = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        instanceA = createInstance("instA", "http://host-a:8080", "/v1/chat/completions");
        instanceB = createInstance("instB", "http://host-b:8080", "/v1/chat/completions");

        // 真实 WebClient：ExchangeFunction 记录出站 URI，永远返回 200 + text/html（WAF 页）
        final WebClient realWebClient = WebClient.builder()
                .exchangeFunction(request -> {
                    requestedUrls.add(request.url().toString());
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header("Content-Type", "text/html")
                            .body(WAF_BODY)
                            .build());
                })
                .build();

        // 真实静态注入（跨 reactor 调度线程有效；mockStatic 只在创建线程生效，
        // 而重试在 Mono.delay 后的调度线程取 WebClient，会走真实 getBean 抛异常）
        new ApplicationContextProvider().setApplicationContext(appContext);
        when(appContext.getBean(TracingWebClientFactory.class)).thenReturn(tracingFactory);
        lenient().when(tracingFactory.createTracingWebClient(anyString())).thenReturn(realWebClient);
        lenient().when(httpRequest.getHeaders()).thenReturn(new HttpHeaders());
        lenient().when(httpRequest.getAttributes()).thenReturn(new HashMap<>());

        // 真实 RetryPolicy（#1435 的 canRetry 特例在真实策略里生效）
        final RetryPolicy retryPolicy = new RetryPolicy();
        final AdapterContext context = new AdapterContext(registry, new ObjectMapper(), null);
        final RequestProcessingSupport requestSupport = new RequestProcessingSupport(
                null, null, instanceSelector, null, null, null, null);
        final ResilienceSupport resilienceSupport = new ResilienceSupport(
                capabilityChecker, errorHandler, retryPolicy, metricsRecorder,
                tracingManager, errorResponseBuilder);
        adapter = new TestAdapter(context, requestSupport, resilienceSupport);

        lenient().when(errorHandler.classifyError(any())).thenReturn("502");
        lenient().when(errorResponseBuilder.buildErrorResponse(any(Throwable.class)))
                .thenAnswer(inv -> Mono.error((Throwable) inv.getArgument(0)));
    }

    @AfterEach
    void tearDown() {
        // 复位静态注入，避免泄漏到其它测试类
        new ApplicationContextProvider().setApplicationContext(null);
    }

    private BaseAdapter.RequestProcessor<Object> realNonStreamingProcessor() {
        final NonStreamingRequestProcessor processor = new NonStreamingRequestProcessor(
                new ObjectMapper(), new RequestBuilder(), metricsRecorder,
                new TokenUsageExtractor(new ObjectMapper(), null, null, null, null));
        return (req, auth, client, path, instance, st) ->
                processor.processRequest(req, auth, client, path, instance, st,
                        String.class, "test", Function.identity(), Function.identity(),
                        null, httpRequest, null);
    }

    @Test
    void singleInstance_unparseableBody_sendsExactlyOneRequest() {
        // 首选实例 A；tryReselectInstance 选不出新实例（registry.selectInstance 恒 null）
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any())).thenReturn(null);

        StepVerifier.create(adapter.doProcessRequest(new Object(), "Bearer test", httpRequest,
                        ModelServiceRegistry.ServiceType.chat, "test-model", realNonStreamingProcessor()))
                .expectError(UpstreamResponseFormatException.class)
                .verify(Duration.ofSeconds(15));

        assertEquals(1, requestedUrls.size(),
                "单实例（换不到新实例）只发出 1 次请求，不得重试同实例：" + requestedUrls);
        assertTrue(requestedUrls.get(0).contains("host-a"), requestedUrls.toString());
        // 最终失败记账为 UPSTREAM_FORMAT_ERROR（不是 INSTANCE_FAILURE）
        verify(metricsRecorder).recordCompleteCall(eq("test"), anyString(), anyLong(),
                eq(AdapterMetricsRecorder.CallOutcome.UPSTREAM_FORMAT_ERROR),
                any(), any(), any(), any(), any());
    }

    @Test
    void twoInstances_unparseableBody_retriesOnceOnDifferentInstance() {
        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any())).thenReturn(instanceB);

        StepVerifier.create(adapter.doProcessRequest(new Object(), "Bearer test", httpRequest,
                        ModelServiceRegistry.ServiceType.chat, "test-model", realNonStreamingProcessor()))
                .expectError(UpstreamResponseFormatException.class)
                .verify(Duration.ofSeconds(15));

        assertEquals(2, requestedUrls.size(),
                "两实例：首次 + 换实例重试恰 1 次，之后不再重试：" + requestedUrls);
        assertNotEquals(requestedUrls.get(0), requestedUrls.get(1), "第二次必须换实例（URI 不同）");
        assertTrue(requestedUrls.get(0).contains("host-a"), requestedUrls.toString());
        assertTrue(requestedUrls.get(1).contains("host-b"), requestedUrls.toString());
        // 第二次（最终失败）记账一次 UPSTREAM_FORMAT_ERROR；中间失败不记账（#1286）
        verify(metricsRecorder).recordCompleteCall(eq("test"), anyString(), anyLong(),
                eq(AdapterMetricsRecorder.CallOutcome.UPSTREAM_FORMAT_ERROR),
                any(), any(), any(), any(), any());
        verify(metricsRecorder, times(1)).recordCompleteCall(anyString(), anyString(), anyLong(),
                any(), any(), any(), any(), any(), any());
    }

    private static ModelRouterProperties.ModelInstance createInstance(
            final String name, final String baseUrl, final String path) {
        final ModelRouterProperties.ModelInstance inst = new ModelRouterProperties.ModelInstance();
        inst.setName(name);
        inst.setBaseUrl(baseUrl);
        inst.setPath(path);
        return inst;
    }

    private static class TestAdapter extends BaseAdapter {

        TestAdapter(final AdapterContext context, final RequestProcessingSupport requestSupport,
                    final ResilienceSupport resilienceSupport) {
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
        Mono<?> doProcessRequest(final Object request, final String auth,
                                 final ServerHttpRequest httpRequest,
                                 final ModelServiceRegistry.ServiceType serviceType,
                                 final String modelName,
                                 final BaseAdapter.RequestProcessor<?> processor) {
            return processRequest(request, auth, httpRequest, serviceType, modelName,
                    (BaseAdapter.RequestProcessor<Object>) processor);
        }
    }
}
