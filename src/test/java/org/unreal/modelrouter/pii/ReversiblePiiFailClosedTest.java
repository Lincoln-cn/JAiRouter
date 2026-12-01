package org.unreal.modelrouter.pii;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.common.exception.SanitizationException;
import org.unreal.modelrouter.common.exceptionhandler.ReactiveGlobalExceptionHandler;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import org.unreal.modelrouter.monitor.monitoring.error.ErrorTracker;
import org.unreal.modelrouter.persistence.jpa.repository.PiiTokenVaultRepository;
import org.unreal.modelrouter.router.adapter.builder.RequestBuilder;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.adapter.processor.StreamingRequestProcessor;
import org.unreal.modelrouter.router.adapter.request.NonStreamingRequestProcessor;
import org.unreal.modelrouter.router.adapter.request.TokenUsageExtractor;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 可逆脱敏的 fail-closed 语义（issue #1289）。
 *
 * <p>缺陷：可逆脱敏（#987）开启后，脱敏过程（PII 检测 / 加密 / 落库）抛异常时，
 * 两个消费点都把<b>未脱敏的明文</b>继续转发给上游模型，只留一行 warn —— 敏感数据以明文出网。</p>
 *
 * <p>本类守护修复后的语义（{@code jairouter.pii.reversible.fail-on-error}，默认 {@code true}）：</p>
 * <ol>
 *   <li><b>fail-closed（默认）</b>：脱敏失败即拒绝本次请求，上游零调用，客户端拿到
 *       「数据处理失败」+ {@code SANITIZATION_FAILED}，不含异常细节与 PII；</li>
 *   <li><b>{@code fail-on-error=false}（旧行为开关）</b>：记 warn 后按原文转发；</li>
 *   <li>脱敏成功时照常转发脱敏后内容（回归）。</li>
 * </ol>
 *
 * <p>刻意使用<b>真实的</b> {@link PiiProperties}（不 stub 默认值）+ 真实 {@link ReversiblePiiService}，
 * 故障由 {@link PiiTokenVaultRepository} 抛出（模拟 Vault 数据库不可用）——这样把
 * {@code PiiProperties.failOnError} 默认值改回 {@code false} 时，PFC-001 / PFC-005 必须变红
 * （A/B 反证），守卫才有检测力。</p>
 */
@DisplayName("可逆脱敏失败 fail-closed（#1289）")
class ReversiblePiiFailClosedTest {

    /** 混进异常消息的 PII：客户端错误体绝不允许出现它。 */
    private static final String SECRET_PII = "13800138000";

    /** 模拟 Vault / 数据库故障，消息里故意带上 PII 与内部细节（日志可见、响应不可见）。 */
    private static final String VAULT_FAILURE =
            "vault db unavailable: jdbc:h2:file:./data/pii_vault; mobile=" + SECRET_PII;

    private static final String BASE = "http://127.0.0.1:8080";

    private PiiTokenVaultRepository repository;

    private RecordContentCipher cipher;

    private PiiProperties properties;

    private ReversiblePiiService piiService;

    /** 捕获真实展开后发往上游的请求体与调用次数；计数为 0 即证明明文一个字节都没出网。 */
    private final List<String> upstreamBodies = new java.util.ArrayList<>();

    private final AtomicInteger upstreamCalls = new AtomicInteger();

    private WebClient client;

    @BeforeEach
    void setUp() {
        repository = mock(PiiTokenVaultRepository.class);
        cipher = mock(RecordContentCipher.class);
        // 真实配置对象：failOnError 刻意不设置 —— 用的就是出厂默认值 true（A/B 反证的检测点）
        properties = new PiiProperties();
        properties.setEnabled(true);

        when(cipher.encrypt(anyString())).thenAnswer(inv -> "enc:" + inv.getArgument(0));
        when(cipher.decrypt(anyString())).thenAnswer(inv -> {
            final String value = inv.getArgument(0);
            return value.startsWith("enc:") ? value.substring(4) : value;
        });
        when(repository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        piiService = new ReversiblePiiService(repository, cipher, properties);

        upstreamBodies.clear();
        upstreamCalls.set(0);
        client = WebClient.builder()
                .baseUrl(BASE)
                .exchangeFunction(request -> {
                    upstreamCalls.incrementAndGet();
                    upstreamBodies.add(readBody(request.body()));
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                })
                .build();
    }

    /** 让脱敏过程失败：vault 落库抛异常（cipher.encrypt 已成功，故障点与生产一致）。 */
    private void whenVaultFailing() {
        when(repository.saveAll(any())).thenThrow(new IllegalStateException(VAULT_FAILURE));
    }

    // ==================== 非流式 ====================

    @Test
    @DisplayName("PFC-001 非流式：默认 fail-on-error=true + 脱敏失败 → 拒绝请求，上游零调用")
    void nonStreaming_defaultFailOnError_rejectsWithoutUpstreamCall() {
        whenVaultFailing();

        final Mono<? extends org.springframework.http.ResponseEntity<?>> result =
                nonStreamingProcessor().processRequest(
                        requestBody(), "Bearer x", client, "/v1/chat/completions", instance(),
                        null, String.class, "openai",
                        Function.identity(), Function.identity(), null, httpRequest(), Map.of());

        final RuntimeException ex = assertThrows(RuntimeException.class, result::block);
        assertThat(ex).isInstanceOf(SanitizationException.class);
        assertThat(ex.getMessage()).doesNotContain(SECRET_PII);
        assertThat(upstreamCalls.get()).isZero();
        assertThat(upstreamBodies).isEmpty();
    }

    @Test
    @DisplayName("PFC-002 非流式：fail-on-error=false + 脱敏失败 → 按原文转发（旧行为回归，开关有效）")
    void nonStreaming_failOnErrorFalse_forwardsOriginalBody() {
        whenVaultFailing();
        properties.setFailOnError(false);

        final Mono<? extends org.springframework.http.ResponseEntity<?>> result =
                nonStreamingProcessor().processRequest(
                        requestBody(), "Bearer x", client, "/v1/chat/completions", instance(),
                        null, String.class, "openai",
                        Function.identity(), Function.identity(), null, httpRequest(), Map.of());
        result.onErrorResume(e -> Mono.empty()).block();

        assertThat(upstreamCalls.get()).isEqualTo(1);
        assertThat(upstreamBodies).hasSize(1);
        assertThat(upstreamBodies.get(0)).contains(SECRET_PII);
    }

    @Test
    @DisplayName("PFC-003 非流式：脱敏成功 → 转发的是脱敏后内容（回归）")
    void nonStreaming_tokenizeSuccess_forwardsTokenizedBody() {
        final Mono<? extends org.springframework.http.ResponseEntity<?>> result =
                nonStreamingProcessor().processRequest(
                        requestBody(), "Bearer x", client, "/v1/chat/completions", instance(),
                        null, String.class, "openai",
                        Function.identity(), Function.identity(), null, httpRequest(), Map.of());
        result.onErrorResume(e -> Mono.empty()).block();

        assertThat(upstreamCalls.get()).isEqualTo(1);
        assertThat(upstreamBodies).hasSize(1);
        assertThat(upstreamBodies.get(0)).contains("[PII_1]").doesNotContain(SECRET_PII);
    }

    @Test
    @DisplayName("PFC-004 客户端错误响应不含异常原始消息与 PII（真实中央处理器渲染，两个面）")
    void errorBodyHidesExceptionDetailAndPii() {
        whenVaultFailing();

        // 1. 走真实消费点产出 fail-closed 异常
        final Mono<? extends org.springframework.http.ResponseEntity<?>> result =
                nonStreamingProcessor().processRequest(
                        requestBody(), "Bearer x", client, "/v1/chat/completions", instance(),
                        null, String.class, "openai",
                        Function.identity(), Function.identity(), null, httpRequest(), Map.of());
        final RuntimeException ex = assertThrows(RuntimeException.class, result::block);

        // 2. 把它喂给真实的中央异常处理器，得到客户端可见的错误体
        final ReactiveGlobalExceptionHandler handler =
                new ReactiveGlobalExceptionHandler(mock(ErrorTracker.class));

        // 控制台面（/api/**）
        final ServerWebExchange apiExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/models").build());
        StepVerifier.create(handler.handle(apiExchange, ex)).verifyComplete();
        final String apiBody = bodyOf(apiExchange);

        assertThat(apiBody).contains("数据处理失败");
        assertThat(apiBody).doesNotContain(SECRET_PII);
        assertThat(apiBody).doesNotContain("vault db unavailable");
        assertThat(apiBody).doesNotContain("jdbc:h2");
        assertThat(apiBody).doesNotContain("IllegalStateException");
        assertThat(apiBody).doesNotContain("SanitizationException");

        // /v1 协议面（OpenAI 形状）同样不得泄漏
        final ServerWebExchange v1Exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build());
        StepVerifier.create(handler.handle(v1Exchange, ex)).verifyComplete();
        final String v1Body = bodyOf(v1Exchange);

        assertThat(v1Body).doesNotContain(SECRET_PII);
        assertThat(v1Body).doesNotContain("vault db unavailable");
        assertThat(v1Body).doesNotContain("IllegalStateException");
        assertThat(v1Body).doesNotContain("SanitizationException");
    }

    // ==================== 流式 ====================

    @Test
    @DisplayName("PFC-005 流式：默认 fail-on-error=true + 脱敏失败 → 拒绝请求，上游零调用")
    void streaming_defaultFailOnError_rejectsWithoutUpstreamCall() {
        whenVaultFailing();

        final Mono<? extends org.springframework.http.ResponseEntity<?>> result =
                streamingProcessor().processStreamingRequest(
                        requestBody(), "Bearer x", client, "/v1/chat/completions", instance(),
                        null, "openai", Function.identity(), httpRequest());

        final RuntimeException ex = assertThrows(RuntimeException.class, result::block);
        assertThat(ex).isInstanceOf(SanitizationException.class);
        assertThat(upstreamCalls.get()).isZero();
        assertThat(upstreamBodies).isEmpty();
    }

    @Test
    @DisplayName("PFC-006 流式：fail-on-error=false + 脱敏失败 → 按原文转发（旧行为回归）")
    void streaming_failOnErrorFalse_forwardsOriginalBody() {
        whenVaultFailing();
        properties.setFailOnError(false);

        final Mono<? extends org.springframework.http.ResponseEntity<?>> result =
                streamingProcessor().processStreamingRequest(
                        requestBody(), "Bearer x", client, "/v1/chat/completions", instance(),
                        null, "openai", Function.identity(), httpRequest());

        // 流式响应体是惰性 Flux：必须订阅才有上游交换
        final org.springframework.http.ResponseEntity<?> entity = result.block();
        @SuppressWarnings("unchecked")
        final Flux<?> stream = (Flux<?>) entity.getBody();
        stream.collectList().block();

        assertThat(upstreamCalls.get()).isEqualTo(1);
        assertThat(upstreamBodies).hasSize(1);
        assertThat(upstreamBodies.get(0)).contains(SECRET_PII);
    }

    // ==================== 夹具 ====================

    /** 含 PII 的请求体：内置 mobile 规则应命中手机号并换成 [PII_1]。 */
    private static Map<String, Object> requestBody() {
        return Map.of("model", "qwen3:4b", "messages", List.of("联系我 " + SECRET_PII + " 谢谢"));
    }

    private NonStreamingRequestProcessor nonStreamingProcessor() {
        final NonStreamingRequestProcessor processor = new NonStreamingRequestProcessor(
                new ObjectMapper(),
                mock(RequestBuilder.class),
                mock(AdapterMetricsRecorder.class),
                mock(TokenUsageExtractor.class));
        ReflectionTestUtils.setField(processor, "reversiblePiiService", piiService);
        return processor;
    }

    private StreamingRequestProcessor streamingProcessor() {
        final StreamingRequestProcessor processor =
                new StreamingRequestProcessor(mock(ResponseTransformer.class));
        ReflectionTestUtils.setField(processor, "reversiblePiiService", piiService);
        return processor;
    }

    /** 与 OutboundUriGuardWiringTest 同形：生产链路 httpRequest 恒非空，测试给空 attributes 的 mock。 */
    private static ServerHttpRequest httpRequest() {
        final ServerHttpRequest httpRequest = mock(ServerHttpRequest.class);
        lenient().when(httpRequest.getAttributes()).thenReturn(new HashMap<>());
        return httpRequest;
    }

    private static ModelInstance instance() {
        final ModelInstance instance = mock(ModelInstance.class);
        lenient().when(instance.getName()).thenReturn("inst-1");
        lenient().when(instance.getBaseUrl()).thenReturn(BASE);
        lenient().when(instance.getHeaders()).thenReturn(Map.of());
        return instance;
    }

    /** 把 WebClient 真正要写出的请求体读成字符串（BodyInserter 是惰性的，必须 insert 才有字节）。 */
    private static String readBody(final org.springframework.web.reactive.function.BodyInserter<?, ? super org.springframework.http.client.reactive.ClientHttpRequest> inserter) {
        try {
            final MockClientHttpRequest output = new MockClientHttpRequest(
                    HttpMethod.POST, URI.create(BASE + "/v1/chat/completions"));
            inserter.insert(output, new BodyInserter.Context() {
                @Override
                public java.util.List<org.springframework.http.codec.HttpMessageWriter<?>> messageWriters() {
                    return ServerCodecConfigurer.create().getWriters();
                }

                @Override
                public java.util.Optional<org.springframework.http.server.reactive.ServerHttpRequest> serverRequest() {
                    return java.util.Optional.empty();
                }

                @Override
                public java.util.Map<String, Object> hints() {
                    return java.util.Collections.emptyMap();
                }
            }).block();
            return output.getBodyAsString().block();
        } catch (Exception e) {
            throw new IllegalStateException("读取上游请求体失败", e);
        }
    }

    private static String bodyOf(final ServerWebExchange exchange) {
        return ((MockServerHttpResponse) exchange.getResponse()).getBodyAsString().block();
    }
}
