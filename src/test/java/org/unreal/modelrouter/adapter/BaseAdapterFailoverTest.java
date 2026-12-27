package org.unreal.modelrouter.router.adapter;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.util.ApplicationContextProvider;
import org.unreal.modelrouter.monitor.tracing.client.TracingWebClientFactory;
import org.unreal.modelrouter.router.adapter.error.AdapterErrorHandler;
import org.unreal.modelrouter.router.adapter.error.ErrorResponseBuilder;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.adapter.retry.RetryPolicy;
import org.unreal.modelrouter.router.adapter.selector.InstanceSelector;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.tracing.AdapterTracingManager;
import org.unreal.modelrouter.router.adapter.checker.CapabilityChecker;
import org.unreal.modelrouter.router.capability.Capability;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import reactor.core.publisher.Flux;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.loadbalancer.AffinityContextHolder;
import org.unreal.modelrouter.router.ratelimit.ServiceRateLimitHolder;
import org.unreal.modelrouter.router.rule.RuleDecisionHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * v2.9.6: 测试 BaseAdapter 请求级故障转移逻辑。
 *
 * 覆盖场景:
 * 1. A 失败 → 重选 B → B 成功（验证 selectInstance 被再次调用、新实例被使用）
 * 2. A 失败 → B 失败 → 重选均在 failedKeys 中 → 回退到当前实例 → 错误传播
 * 3. 单实例服务 → 无可用替代 → 同实例重试 → 错误传播
 * 4. 不可重试错误(4xx) → 不重试、不重选 → 错误立即传播
 * 5. 重选始终返回已失败实例 → 达到 cap → 回退到当前实例（无无限循环）
 *
 * 注意: failover 默认启用，由 RetryPolicy 重试次数控制上限，无需额外开关。
 */
@ExtendWith(MockitoExtension.class)
class BaseAdapterFailoverTest {

    @Mock
    private ModelServiceRegistry registry;
    @Mock
    private InstanceSelector instanceSelector;
    @Mock
    private RetryPolicy retryPolicy;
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

    private ModelRouterProperties.ModelInstance instanceA;
    private ModelRouterProperties.ModelInstance instanceB;
    private ModelRouterProperties.ModelInstance instanceC;

    private MockedStatic<ApplicationContextProvider> acpMock;
    private TestAdapter adapter;

    @BeforeEach
    void setUp() {
        instanceA = createInstance("instA", "http://host-a:8080", "/v1/chat/completions");
        instanceB = createInstance("instB", "http://host-b:8080", "/v1/chat/completions");
        instanceC = createInstance("instC", "http://host-c:8080", "/v1/chat/completions");

        // Mock static ApplicationContextProvider to control WebClient creation
        acpMock = mockStatic(ApplicationContextProvider.class);
        acpMock.when(() -> ApplicationContextProvider.getBean(TracingWebClientFactory.class))
                .thenReturn(tracingFactory);
        lenient().when(tracingFactory.createTracingWebClient(anyString())).thenReturn(webClient);

        // Avoid NPE in IpUtils.getClientIp when reading request headers
        lenient().when(httpRequest.getHeaders()).thenReturn(new HttpHeaders());

        // Build aggregated support objects (matching real constructor signatures)
        AdapterContext context = new AdapterContext(registry, new ObjectMapper(), null);
        RequestProcessingSupport requestSupport = new RequestProcessingSupport(
                null, null, instanceSelector, null, null, null, null);
        ResilienceSupport resilienceSupport = new ResilienceSupport(
                capabilityChecker, errorHandler, retryPolicy, metricsRecorder,
                tracingManager, errorResponseBuilder);

        adapter = new TestAdapter(context, requestSupport, resilienceSupport);

        // Common lenient stubs (not exercised in every test)
        lenient().when(errorHandler.classifyError(any())).thenReturn("503");
        lenient().when(retryPolicy.calculateRetryDelay(anyInt())).thenReturn(0L);
        lenient().when(errorResponseBuilder.buildErrorResponse(any(Throwable.class)))
                .thenAnswer(inv -> Mono.error((Throwable) inv.getArgument(0)));
    }

    @AfterEach
    void tearDown() {
        acpMock.close();
    }

    // ================================================================
    // Test 1: retryable failure on A -> reselect B -> success on B
    // ================================================================
    @Test
    void shouldFailoverToInstanceBOnRetryableFailure() {
        // Arrange: instanceSelector always returns A initially
        when(instanceSelector.selectInstance(any(), anyString(), anyString()))
                .thenReturn(instanceA);

        // RetryPolicy: allow 1 retry (retryCount 0)
        when(retryPolicy.canRetry(eq(0), any(), any())).thenReturn(true);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);

        // tryReselectInstance calls registry.selectInstance(st, mn, null) -> B
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(instanceB);

        // Processor: fails on A, succeeds on B
        AtomicReference<ModelRouterProperties.ModelInstance> lastInstance = new AtomicReference<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            lastInstance.set(instance);
            if (instance == instanceA) {
                return Mono.error(new ConnectException("Connection refused to A"));
            }
            return Mono.just(ResponseEntity.ok("{\"result\":\"ok\"}"));
        };

        // Act
        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        // Assert
        StepVerifier.create(result)
                .expectNextCount(1)
                .verifyComplete();

        // The final successful call used instanceB (failover target)
        assertEquals(instanceB, lastInstance.get(),
                "Failover should route the retry to instance B");
        // registry.selectInstance was called from tryReselectInstance
        verify(registry, atLeastOnce()).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    // ================================================================
    // Test 2: A fails -> B fails -> all candidates in failedKeys ->
    //         fallback to current instance -> error propagates
    // ================================================================
    @Test
    void shouldFallbackWhenAllReselectCandidatesAlreadyFailed() {
        when(instanceSelector.selectInstance(any(), anyString(), anyString()))
                .thenReturn(instanceA);

        // canRetry: allow retryCount 0 and 1, reject 2
        when(retryPolicy.canRetry(anyInt(), any(), any()))
                .thenAnswer(inv -> (int) inv.getArgument(0) < 2);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);

        // tryReselectInstance call sequence:
        // Call 1 (after A fails, failedKeys={A}): returns B (not in failedKeys) -> B selected
        // Calls 2-5 (after B fails, failedKeys={A,B}):
        //   i=0: A (in failedKeys), i=1: B (in failedKeys),
        //   i=2: A (in failedKeys), i=3: B (in failedKeys) -> cap reached, returns currentInstance (B)
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(instanceB, instanceA, instanceB, instanceA, instanceB);

        List<ModelRouterProperties.ModelInstance> attemptedInstances = new ArrayList<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            attemptedInstances.add(instance);
            return Mono.error(new ConnectException("Connection refused"));
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result)
                .expectError(ConnectException.class)
                .verify();

        // Attempt sequence: A (initial), B (failover), B (same-instance retry after cap)
        assertEquals(List.of(instanceA, instanceB, instanceB), attemptedInstances,
                "Should try A, failover to B, then same-instance retry on B after cap");
        // 5 total registry.selectInstance calls (1 from first reselect + 4 from second reselect cap)
        verify(registry, times(5)).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    // ================================================================
    // Test 3: single instance service -> no real reselection possible
    // ================================================================
    @Test
    void shouldRetrySameInstanceWhenNoAlternativeAvailable() {
        when(instanceSelector.selectInstance(any(), anyString(), anyString()))
                .thenReturn(instanceA);

        // Allow retryCount 0 and 1, reject 2
        when(retryPolicy.canRetry(anyInt(), any(), any()))
                .thenAnswer(inv -> (int) inv.getArgument(0) < 2);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);

        // Single instance: registry always returns A (which is already in failedKeys)
        // Each tryReselectInstance loops failedKeys.size()+2 times, all returning A (in failedKeys)
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(instanceA);

        List<ModelRouterProperties.ModelInstance> attemptedInstances = new ArrayList<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            attemptedInstances.add(instance);
            return Mono.error(new ConnectException("Connection refused"));
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result)
                .expectError(ConnectException.class)
                .verify();

        // All attempts use the same instance (no failover possible)
        assertTrue(attemptedInstances.stream().allMatch(i -> i == instanceA),
                "All attempts should use the same single instance A");
        assertEquals(3, attemptedInstances.size(),
                "Initial attempt + 2 retries (maxRetries=2 for chat)");

        // Each tryReselectInstance loops failedKeys.size()+2 times:
        // After retry 0: failedKeys={A}, loops 3 times
        // After retry 1: failedKeys={A}, loops 3 times
        // Total: 6 registry.selectInstance calls
        verify(registry, times(6)).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    // ================================================================
    // Test 4: non-retryable error (isRetryable=false) ->
    //         no retry, no reselect, error propagates
    // ================================================================
    @Test
    void shouldNotRetryOrReselectOnNonRetryableError() {
        when(instanceSelector.selectInstance(any(), anyString(), anyString()))
                .thenReturn(instanceA);

        // canRetry returns true, but isRetryable returns false
        when(retryPolicy.canRetry(eq(0), any(), any())).thenReturn(true);
        when(retryPolicy.isRetryableForService(any(IllegalArgumentException.class), any())).thenReturn(false);

        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) ->
                Mono.error(new IllegalArgumentException("Bad request: 4xx"));

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result)
                .expectError(IllegalArgumentException.class)
                .verify();

        // No reselection should have been attempted
        verify(registry, never()).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    // ================================================================
    // Test 5: reselect repeatedly returns already-failed instance ->
    //         cap reached -> fallback to current instance (no infinite loop)
    // ================================================================
    @Test
    void shouldStopReselectAfterCapAndFallbackToCurrentInstance() {
        when(instanceSelector.selectInstance(any(), anyString(), anyString()))
                .thenReturn(instanceA);

        // Allow retryCount 0 and 1, reject 2
        when(retryPolicy.canRetry(anyInt(), any(), any()))
                .thenAnswer(inv -> (int) inv.getArgument(0) < 2);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);

        // Scenario: A fails. tryReselectInstance with failedKeys={A}, maxAttempts=3.
        // Registry returns C (not in failedKeys) on 3rd attempt.
        // Then C fails. tryReselectInstance with failedKeys={A,C}, maxAttempts=4.
        // Registry returns A (failed), C (failed), A (failed), C (failed) -> cap reached.
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                // First tryReselect (after A fails, failedKeys={A}, maxAttempts=3):
                //   i=0: A (in failedKeys), i=1: A (in failedKeys), i=2: C (not in failedKeys) -> C
                .thenReturn(instanceA, instanceA, instanceC)
                // Second tryReselect (after C fails, failedKeys={A,C}, maxAttempts=4):
                //   i=0: A (failed), i=1: C (failed), i=2: A (failed), i=3: C (failed) -> cap
                .thenReturn(instanceA, instanceC, instanceA, instanceC);

        List<ModelRouterProperties.ModelInstance> attemptedInstances = new ArrayList<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            attemptedInstances.add(instance);
            return Mono.error(new ConnectException("Connection refused"));
        };

        Mono<?> result = adapter.doProcessRequest(
                new Object(), "Bearer test", httpRequest,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result)
                .expectError(ConnectException.class)
                .verify();

        // Attempt sequence: A (initial), C (failover), C (same-instance retry after cap)
        assertEquals(List.of(instanceA, instanceC, instanceC), attemptedInstances,
                "Should try A, failover to C, then same-instance retry on C after cap reached");
        // 3 + 4 = 7 total registry.selectInstance calls
        verify(registry, times(7)).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#1849: 重选携带捕获的客户端IP、请求头、规则决策与亲和性快照（不依赖 ThreadLocal 仍存活）")
    void shouldPassCapturedRoutingContextToReselect() {
        ServerHttpRequest realRequest = MockServerHttpRequest.get("/v1/chat/completions")
                .remoteAddress(new InetSocketAddress("10.9.8.7", 1234))
                .header("X-JAiRouter-Tags", "x-region=clean")
                .build();

        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(retryPolicy.canRetry(anyInt(), any(), any())).thenAnswer(inv -> (int) inv.getArgument(0) < 1);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any())).thenReturn(instanceB);

        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) ->
                instance == instanceA
                        ? Mono.error(new ConnectException("Connection refused to A"))
                        : Mono.just(ResponseEntity.ok("{\"result\":\"ok\"}"));

        AffinityContextHolder.set("key-ctx-1", "10.9.8.7", "chat", "test-model");
        RuleDecisionHolder.setEvaluated(null);
        Mono<?> result;
        try {
            result = adapter.doProcessRequest(new Object(), "Bearer test", realRequest,
                    ModelServiceRegistry.ServiceType.chat, "test-model", processor);
        } finally {
            AffinityContextHolder.clear();
            RuleDecisionHolder.clear();
        }

        StepVerifier.create(result).expectNextCount(1).verifyComplete();

        // 重试时的 modelName 来自请求体（ModelUtils.getModelNameFromRequest），测试用的空请求解析为 "unknown"
        verify(registry).selectInstance(eq(ModelServiceRegistry.ServiceType.chat), eq("unknown"),
                eq("10.9.8.7"),
                argThat(headers -> headers != null && headers.entrySet().stream()
                        .anyMatch(e -> e.getKey().equalsIgnoreCase("X-JAiRouter-Tags")
                                && "x-region=clean".equals(e.getValue()))),
                argThat(evaluated -> evaluated != null && evaluated.decision() == null),
                argThat(snapshot -> snapshot != null
                        && "key-ctx-1".equals(snapshot.apiKeyId())
                        && "10.9.8.7".equals(snapshot.clientIp())));
    }

    @Test
    @DisplayName("#1886: 首次选路已获取服务级限流时，异步重选期间保持已获取标志，结束后清理")
    void shouldSkipServiceRateLimitDuringReselectWhenAlreadyAcquired() {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRateLimitHolder.REQUEST_ATTRIBUTE, Boolean.TRUE);
        ServerHttpRequest request = requestWithAttributes(attributes);

        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(retryPolicy.canRetry(anyInt(), any(), any())).thenAnswer(inv -> (int) inv.getArgument(0) < 1);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);
        AtomicReference<Boolean> acquiredDuringReselect = new AtomicReference<>();
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    acquiredDuringReselect.set(ServiceRateLimitHolder.isAcquired());
                    return instanceB;
                });

        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) ->
                instance == instanceA
                        ? Mono.error(new ConnectException("Connection refused to A"))
                        : Mono.just(ResponseEntity.ok("{\"result\":\"ok\"}"));

        Mono<?> result = adapter.doProcessRequest(new Object(), "Bearer test", request,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertEquals(Boolean.TRUE, acquiredDuringReselect.get(),
                "重选调用 registry.selectInstance 时必须处于服务级限流已获取状态");
        assertFalse(ServiceRateLimitHolder.isAcquired(),
                "重选结束后必须清理重选线程上的标志");
    }

    @Test
    @DisplayName("#1886: 未标记已获取服务级限流时，重选不设置该标志（保持旧直接调用行为）")
    void shouldNotSetServiceRateLimitFlagWithoutRequestAttribute() {
        ServerHttpRequest request = requestWithAttributes(new HashMap<>());

        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(retryPolicy.canRetry(anyInt(), any(), any())).thenAnswer(inv -> (int) inv.getArgument(0) < 1);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);
        AtomicReference<Boolean> acquiredDuringReselect = new AtomicReference<>();
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    acquiredDuringReselect.set(ServiceRateLimitHolder.isAcquired());
                    return instanceB;
                });

        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) ->
                instance == instanceA
                        ? Mono.error(new ConnectException("Connection refused to A"))
                        : Mono.just(ResponseEntity.ok("{\"result\":\"ok\"}"));

        Mono<?> result = adapter.doProcessRequest(new Object(), "Bearer test", request,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertEquals(Boolean.FALSE, acquiredDuringReselect.get());
        assertFalse(ServiceRateLimitHolder.isAcquired());
    }

    @Test
    @DisplayName("#2054: 非流式重试重选携带快照中的能力需求，不会落到 UNSUPPORTED 候选")
    void shouldCarryCapabilitiesToReselectForNonStreamingRetry() {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.REQUIRED_CAPABILITIES_ATTRIBUTE, Set.of(Capability.TOOLS));
        ServerHttpRequest request = requestWithAttributes(attributes);

        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(retryPolicy.canRetry(anyInt(), any(), any())).thenAnswer(inv -> (int) inv.getArgument(0) < 1);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);
        // 旧 6 参路径返回不支持该能力的实例 C；若重选丢弃能力需求就会落到它
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(instanceC);
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.TOOLS)))).thenReturn(instanceB);

        List<ModelRouterProperties.ModelInstance> attempted = new ArrayList<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            attempted.add(instance);
            return instance == instanceA
                    ? Mono.error(new ConnectException("Connection refused to A"))
                    : Mono.just(ResponseEntity.ok("{\"result\":\"ok\"}"));
        };

        Mono<?> result = adapter.doProcessRequest(new Object(), "Bearer test", request,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertEquals(List.of(instanceA, instanceB), attempted,
                "重选必须只命中满足 TOOLS 声明的实例 B，而不是旧路径返回的 UNSUPPORTED 实例 C");
        verify(registry).selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.TOOLS)));
        verify(registry, never()).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#2054: 流式重试路径同样回放快照中的能力需求（不重解析请求体）")
    void shouldCarryCapabilitiesToReselectForStreamingRetry() {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.REQUIRED_CAPABILITIES_ATTRIBUTE, Set.of(Capability.TOOLS));
        ServerHttpRequest request = requestWithAttributes(attributes);

        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(retryPolicy.canRetry(anyInt(), any(), any())).thenAnswer(inv -> (int) inv.getArgument(0) < 1);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(instanceC);
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.TOOLS)))).thenReturn(instanceB);

        List<ModelRouterProperties.ModelInstance> attempted = new ArrayList<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            attempted.add(instance);
            if (instance == instanceA) {
                return Mono.error(new ConnectException("Connection refused to A"));
            }
            // 流式成功夹具：SSE 响应体，重试发生在响应头到达之前（与 StreamingRequestProcessor 的可重试边界一致）
            return Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(Flux.just("data: {\"ok\":true}\n\n")));
        };

        Mono<?> result = adapter.doProcessRequest(new Object(), "Bearer test", request,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertEquals(List.of(instanceA, instanceB), attempted,
                "流式重试重选同样必须只命中满足 TOOLS 声明的实例 B");
        verify(registry).selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.TOOLS)));
        verify(registry, never()).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("2094: 非流式重试重选携带 VISION 快照（只认图片能力，不丢图片约束）")
    void shouldCarryVisionCapabilityToReselectForNonStreamingRetry() {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.REQUIRED_CAPABILITIES_ATTRIBUTE, Set.of(Capability.VISION));
        ServerHttpRequest request = requestWithAttributes(attributes);

        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(retryPolicy.canRetry(anyInt(), any(), any())).thenAnswer(inv -> (int) inv.getArgument(0) < 1);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(instanceC);
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.VISION)))).thenReturn(instanceB);

        List<ModelRouterProperties.ModelInstance> attempted = new ArrayList<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            attempted.add(instance);
            return instance == instanceA
                    ? Mono.error(new ConnectException("Connection refused to A"))
                    : Mono.just(ResponseEntity.ok("{\"result\":\"ok\"}"));
        };

        Mono<?> result = adapter.doProcessRequest(new Object(), "Bearer test", request,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertEquals(List.of(instanceA, instanceB), attempted,
                "重选必须携带 VISION 约束，而不是落到旧路径返回的不支持图片传输的实例 C");
        verify(registry).selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.VISION)));
        verify(registry, never()).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("2094: 流式重试重选完整回放 TOOLS+VISION，不退化为只保留其中一种能力")
    void shouldCarryToolsAndVisionCapabilitiesToReselectForStreamingRetry() {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.REQUIRED_CAPABILITIES_ATTRIBUTE,
                Set.of(Capability.TOOLS, Capability.VISION));
        ServerHttpRequest request = requestWithAttributes(attributes);

        when(instanceSelector.selectInstance(any(), anyString(), anyString())).thenReturn(instanceA);
        when(retryPolicy.canRetry(anyInt(), any(), any())).thenAnswer(inv -> (int) inv.getArgument(0) < 1);
        when(retryPolicy.isRetryableForService(any(ConnectException.class), any())).thenReturn(true);
        lenient().when(registry.selectInstance(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(instanceC);
        when(registry.selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.TOOLS, Capability.VISION)))).thenReturn(instanceB);

        List<ModelRouterProperties.ModelInstance> attempted = new ArrayList<>();
        BaseAdapter.RequestProcessor<Object> processor = (req, auth, client, path, instance, st) -> {
            attempted.add(instance);
            if (instance == instanceA) {
                return Mono.error(new ConnectException("Connection refused to A"));
            }
            return Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(Flux.just("data: {\"ok\":true}\n\n")));
        };

        Mono<?> result = adapter.doProcessRequest(new Object(), "Bearer test", request,
                ModelServiceRegistry.ServiceType.chat, "test-model", processor);

        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        assertEquals(List.of(instanceA, instanceB), attempted);
        verify(registry).selectInstance(any(), anyString(), any(), any(), any(), any(),
                eq(Set.of(Capability.TOOLS, Capability.VISION)));
        verify(registry, never()).selectInstance(any(), anyString(), any(), any(), any(), any());
    }

    /**
     * Spring 7 的 MockServerHttpRequest 默认 getAttributes() 返回空不可变 Map
     * （真实 Web 服务器由 DefaultServerWebExchange 挂上可变属性供应器），
     * 需用装饰器提供可变属性。
     */
    private static ServerHttpRequest requestWithAttributes(final Map<String, Object> attributes) {
        return new ServerHttpRequestDecorator(
                MockServerHttpRequest.get("/v1/chat/completions")
                        .remoteAddress(new InetSocketAddress("10.9.8.7", 1234))
                        .build()) {
            @Override
            public Map<String, Object> getAttributes() {
                return attributes;
            }
        };
    }

    // ================================================================
    // Helpers
    // ================================================================

    private static ModelRouterProperties.ModelInstance createInstance(
            String name, String baseUrl, String path) {
        ModelRouterProperties.ModelInstance inst = new ModelRouterProperties.ModelInstance();
        inst.setName(name);
        inst.setBaseUrl(baseUrl);
        inst.setPath(path);
        return inst;
    }

    /**
     * TestAdapter: exposes processRequest for failover testing.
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

        /**
         * Public entry point that delegates to the protected processRequest template method.
         */
        @SuppressWarnings("unchecked")
        Mono<?> doProcessRequest(Object request, String auth, ServerHttpRequest httpRequest,
                                 ModelServiceRegistry.ServiceType serviceType, String modelName,
                                 BaseAdapter.RequestProcessor<?> processor) {
            return processRequest(request, auth, httpRequest, serviceType, modelName,
                    (BaseAdapter.RequestProcessor<Object>) processor);
        }
    }
}
