package org.unreal.modelrouter.pii;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import org.unreal.modelrouter.common.exception.SanitizationException;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;
import org.unreal.modelrouter.persistence.jpa.entity.PiiTokenVaultEntity;
import org.unreal.modelrouter.persistence.jpa.repository.PiiTokenVaultRepository;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.adapter.processor.StreamingRequestProcessor;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * issue #1347（P0）：PII 可逆脱敏的同步 JPA 调用必须移出 Netty 事件循环线程。
 *
 * <p>流式路径采用「流开始时预取映射、之后内存替换」：进入响应流构造之前在
 * {@code boundedElastic} 上预取一次该 scope 的占位符映射，此后每个分片的还原只做内存
 * 字符串替换 —— 3 个分片只允许 1 次 {@code findByScopeIdAndExpiresAtAfter}（预取），
 * 而不是每分片 1 次。</p>
 *
 * <p>配套语义（#1289 fail-closed）：预取失败时不能按未还原原样输出（那会把
 * {@code [PII_n]} 占位符漏给客户端），流内出现占位符即以 {@link SanitizationException}
 * 终止响应。</p>
 */
@ExtendWith(MockitoExtension.class)
class StreamingPiiOffloadTest {

    private static final String BASE = "http://127.0.0.1:9";
    private static final String SECRET_PII = "13800138000";

    @Mock
    private PiiTokenVaultRepository repository;

    @Mock
    private RecordContentCipher cipher;

    private PiiProperties properties;
    private ReversiblePiiService piiService;

    /** 上游收到的请求体（脱敏后的出站内容）。 */
    private final List<String> upstreamBodies = new ArrayList<>();

    /** 数据库调用实际发生的线程名（issue #1347 线程归属取证）。 */
    private final List<String> dbThreadNames = new CopyOnWriteArrayList<>();

    /** 上游响应分片。 */
    private Flux<String> upstreamChunks;

    private WebClient client;

    @BeforeEach
    void setUp() {
        properties = new PiiProperties();
        properties.setEnabled(true);

        lenient().when(cipher.encrypt(anyString())).thenAnswer(inv -> "enc:" + inv.getArgument(0));
        lenient().when(cipher.decrypt(anyString())).thenAnswer(inv -> {
            final String value = inv.getArgument(0);
            return value.startsWith("enc:") ? value.substring(4) : value;
        });
        lenient().when(repository.saveAll(any())).thenAnswer(inv -> {
            dbThreadNames.add(Thread.currentThread().getName());
            return inv.getArgument(0);
        });

        piiService = new ReversiblePiiService(repository, cipher, properties);

        upstreamBodies.clear();
        dbThreadNames.clear();
        upstreamChunks = Flux.just("data: chunk-A call [PII_1]\n\n",
                "data: chunk-B call [PII_1]\n\n", "data: chunk-C call [PII_1]\n\n");

        final DefaultDataBufferFactory dataBuffers = new DefaultDataBufferFactory();
        client = WebClient.builder()
                .baseUrl(BASE)
                .exchangeFunction(request -> {
                    upstreamBodies.add(readBody(request.body()));
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header("Content-Type", "text/event-stream")
                            .body(upstreamChunks.map(chunk -> dataBuffers.wrap(chunk.getBytes(StandardCharsets.UTF_8))))
                            .build());
                })
                .build();
    }

    // ==================== 测试 1：每分片查库次数（预取只查 1 次） ====================

    @Test
    @DisplayName("SFO-001 3 个分片含同一占位符：findByScopeIdAndExpiresAtAfter 只被调用 1 次（预取），而不是每分片 1 次")
    void repositoryQueriedOnceForWholeStream() {
        when(repository.findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class)))
                .thenAnswer(inv -> {
                    dbThreadNames.add(Thread.currentThread().getName());
                    return List.of(vaultEntry("[PII_1]", "enc:" + SECRET_PII));
                });

        final List<String> collected = collectSseData(runStream());

        assertThat(collected).hasSize(3);
        for (final String data : collected) {
            assertThat(data).contains(SECRET_PII).doesNotContain("[PII_1]");
        }
        // 核心断言：预取 1 次 —— 若退回「每分片直接查 repository」，这里会是 3（或 4）次
        verify(repository, times(1)).findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class));
    }

    // ==================== 测试 2：线程归属（boundedElastic，不是调用方线程） ====================

    @Test
    @DisplayName("SFO-002 数据库调用发生在 boundedElastic 线程，而不是调用方/事件循环线程")
    void dbCallsHappenOnBoundedElasticThread() {
        when(repository.findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class)))
                .thenAnswer(inv -> {
                    dbThreadNames.add(Thread.currentThread().getName());
                    return List.of(vaultEntry("[PII_1]", "enc:" + SECRET_PII));
                });

        final String callerThread = Thread.currentThread().getName();
        collectSseData(runStream());

        assertThat(dbThreadNames).isNotEmpty();
        for (final String name : dbThreadNames) {
            assertThat(name).contains("boundedElastic");
            assertThat(name).isNotEqualTo(callerThread);
        }
    }

    // ==================== 测试 3：未启用时零 repository 调用、行为完全不变 ====================

    @Test
    @DisplayName("SFO-003 pii.reversible.enabled=false：请求与分片都原样通过，零 repository 调用")
    void disabledKeepsOriginalBehavior() {
        properties.setEnabled(false);
        // 即使响应分片含占位符形态，未启用时也必须原样通过（不触库、不还原、不终止）
        upstreamChunks = Flux.just("data: hello [PII_1]\n\n", "data: world [PII_1]\n\n");

        final List<String> collected = collectSseData(runStream());

        assertThat(collected).containsExactly("hello [PII_1]", "world [PII_1]");
        assertThat(upstreamBodies).hasSize(1);
        assertThat(upstreamBodies.get(0)).contains(SECRET_PII);
        verifyNoInteractions(repository);
    }

    // ==================== 测试 4：预取失败 + 流内占位符 ⇒ SanitizationException 终止 ====================

    @Test
    @DisplayName("SFO-004 预取抛异常且流内含占位符：响应以 SanitizationException 终止，占位符不发给客户端")
    void prefetchFailureAbortsStreamWithoutLeakingPlaceholders() {
        when(repository.findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class)))
                .thenThrow(new IllegalStateException("vault db unavailable"));
        // 第一片不含占位符（会被放行），第二片含占位符（必须触发终止）
        upstreamChunks = Flux.just("data: safe-first\n\n",
                "data: chunk-B call [PII_1]\n\n", "data: chunk-C call [PII_1]\n\n");

        final List<String> collected = new ArrayList<>();
        final RuntimeException ex = assertThrows(RuntimeException.class,
                () -> runStream().doOnNext(collected::add).collectList().block());

        assertThat(ex).isInstanceOf(SanitizationException.class);
        // fail-closed：占位符形态绝不发给客户端（终止前产出的事件里也不能有）
        assertThat(collected).isNotEmpty();
        for (final String data : collected) {
            assertThat(data).doesNotContain("[PII_1]");
        }
    }

    @Test
    @DisplayName("SFO-005 预取失败但流内无占位符：正常放行（fail-closed 只针对占位符泄漏）")
    void prefetchFailureWithoutPlaceholdersPassesThrough() {
        when(repository.findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class)))
                .thenThrow(new IllegalStateException("vault db unavailable"));
        upstreamChunks = Flux.just("data: plain-a\n\n", "data: plain-b\n\n");

        final List<String> collected = collectSseData(runStream());

        assertThat(collected).containsExactly("plain-a", "plain-b");
    }

    // ==================== 测试 6：非流式同样在 boundedElastic 上访问数据库 ====================

    @Test
    @DisplayName("SFO-006 非流式：tokenizeNow（写 vault）与 detokenizeNow（查 vault）都发生在 boundedElastic 线程")
    void nonStreamingDbCallsOnBoundedElasticThread() {
        when(repository.findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class)))
                .thenAnswer(inv -> {
                    dbThreadNames.add(Thread.currentThread().getName());
                    return List.of(vaultEntry("[PII_1]", "enc:" + SECRET_PII));
                });

        final WebClient jsonClient = WebClient.builder()
                .baseUrl(BASE)
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header("Content-Type", "application/json")
                        .body("{\"content\":\"call [PII_1]\"}")
                        .build()))
                .build();

        final org.unreal.modelrouter.router.adapter.request.NonStreamingRequestProcessor processor =
                new org.unreal.modelrouter.router.adapter.request.NonStreamingRequestProcessor(
                        new tools.jackson.databind.ObjectMapper(),
                        mock(org.unreal.modelrouter.router.adapter.builder.RequestBuilder.class),
                        mock(org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder.class),
                        mock(org.unreal.modelrouter.router.adapter.request.TokenUsageExtractor.class));
        org.springframework.test.util.ReflectionTestUtils.setField(processor, "reversiblePiiService", piiService);

        processor.processRequest(
                requestBody(), "Bearer x", jsonClient, "/v1/chat/completions", instance(),
                null, String.class, "openai",
                Function.identity(), Function.identity(), null, httpRequest(), Map.of())
                .onErrorResume(e -> Mono.empty())
                .block();

        assertThat(dbThreadNames).isNotEmpty();
        final String callerThread = Thread.currentThread().getName();
        for (final String name : dbThreadNames) {
            assertThat(name).contains("boundedElastic");
            assertThat(name).isNotEqualTo(callerThread);
        }
    }

    // ==================== 夹具 ====================

    private Flux<String> runStream() {
        final ResponseTransformer transformer = mock(ResponseTransformer.class);
        lenient().when(transformer.transformStreamChunk(anyString())).thenAnswer(inv -> inv.getArgument(0));
        final StreamingRequestProcessor processor = new StreamingRequestProcessor(transformer);
        org.springframework.test.util.ReflectionTestUtils.setField(processor, "reversiblePiiService", piiService);

        final Mono<? extends org.springframework.http.ResponseEntity<?>> mono =
                processor.processStreamingRequest(
                        requestBody(), "Bearer x", client, "/v1/chat/completions", instance(),
                        null, "openai", Function.identity(), httpRequest());
        final org.springframework.http.ResponseEntity<?> entity = mono.block();
        @SuppressWarnings("unchecked")
        final Flux<ServerSentEvent<String>> stream = (Flux<ServerSentEvent<String>>) entity.getBody();
        return stream.mapNotNull(ServerSentEvent::data);
    }

    /** 收集 SSE 事件的 data 文本。 */
    private static List<String> collectSseData(final Flux<String> stream) {
        return stream.collectList().block();
    }

    private static PiiTokenVaultEntity vaultEntry(final String placeholder, final String ciphertext) {
        return PiiTokenVaultEntity.builder()
                .scopeId("scope")
                .placeholder(placeholder)
                .ciphertext(ciphertext)
                .ruleName("mobile")
                .createdAt(LocalDateTime.now())
                .expiresAt(LocalDateTime.now().plusHours(1))
                .build();
    }

    /** 含 PII 的请求体：内置 mobile 规则应命中手机号并换成 [PII_1]。 */
    private static Map<String, Object> requestBody() {
        return Map.of("model", "qwen3:4b", "messages", List.of("联系我 " + SECRET_PII + " 谢谢"));
    }

    /** 与 ReversiblePiiFailClosedTest 同形：生产链路 httpRequest 恒非空。 */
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
    private static String readBody(final BodyInserter<?, ? super org.springframework.http.client.reactive.ClientHttpRequest> inserter) {
        try {
            final MockClientHttpRequest output = new MockClientHttpRequest(
                    org.springframework.http.HttpMethod.POST, java.net.URI.create(BASE + "/v1/chat/completions"));
            inserter.insert(output, new BodyInserter.Context() {
                @Override
                public List<org.springframework.http.codec.HttpMessageWriter<?>> messageWriters() {
                    return ServerCodecConfigurer.create().getWriters();
                }

                @Override
                public java.util.Optional<ServerHttpRequest> serverRequest() {
                    return java.util.Optional.empty();
                }

                @Override
                public Map<String, Object> hints() {
                    return java.util.Collections.emptyMap();
                }
            }).block();
            return output.getBodyAsString().block();
        } catch (Exception e) {
            throw new IllegalStateException("读取上游请求体失败", e);
        }
    }
}
