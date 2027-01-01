package org.unreal.modelrouter.router.adapter.processor;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.unreal.modelrouter.pii.ReversiblePiiService;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.auth.security.quota.QuotaReservation;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.auth.sanitization.SanitizationService;
import org.unreal.modelrouter.common.exceptionhandler.V1ErrorBodyMapper;
import org.unreal.modelrouter.config.core.StreamingSafetyProperties;
import org.unreal.modelrouter.monitor.callhistory.ApiCallHistoryRecorder;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryRecordDTO;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.service.TokenUsageRecorder;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;
import org.unreal.modelrouter.router.adapter.OutboundRequestUriGuard;
import org.unreal.modelrouter.router.adapter.UpstreamStreamErrorException;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.monitor.monitoring.metrics.SseConnectionMetrics;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.cache.CachedStreamingResponse;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.pool.PoolSelector;
import org.unreal.modelrouter.router.vision.VisionPayloadRedactor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 流式请求处理器
 * 负责 SSE (Server-Sent Events) 格式的流式请求处理
 *
 * @since v2.15.0
 */
@Component
public class StreamingRequestProcessor {

    /** 一个占位符最长可能有多长（前缀 + 序号 + 右括号），超过就当作普通文本。 */
    private static final int MAX_PLACEHOLDER_LEN = 32;

    private static final Logger logger = LoggerFactory.getLogger(StreamingRequestProcessor.class);

    /** 脱敏链路失败时写进调用历史的占位内容（issue #1058：宁可无正文，也不回退原文）。 */
    private static final String SANITIZATION_FAILED_PLACEHOLDER = "[脱敏失败，内容未记录]";

    /**
     * #720：请求属性键 —— 客户端是否要求 usage 帧（{@code stream_options.include_usage}）。
     *
     * <p>放在请求属性上而不是参数列表里，是因为适配器拿到的 {@code request} 已被翻译成各自形状；
     * 只有 {@code BaseAdapter} 在翻译前还持有 OpenAI 原生 DTO。</p>
     */
    public static final String INCLUDE_USAGE_ATTRIBUTE =
            StreamingRequestProcessor.class.getName() + ".includeUsage";

    // Token 估算系数
    private static final double ENGLISH_CHARS_PER_TOKEN = 4.0;
    private static final double CHINESE_CHARS_PER_TOKEN = 2.0;

    /** v3.2.3 (#127): 累积内容默认字符上限（宽松；配置可调） */
    static final int DEFAULT_MAX_CONTENT_CHARS = 1_048_576;

    /** v3.2.3 (#127): 流式缓存默认字符预算（超出则不缓存） */
    static final int DEFAULT_MAX_CACHE_CHARS = 262_144;

    /** v3.2.3 (#126): 上游块间空闲超时默认值（宽松；PT0S 可禁用） */
    static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofMinutes(5);

    /** v3.2.3 (#127): 记录侧截断标记（累积超上界时附加在记录内容尾部） */
    static final String TRUNCATION_MARKER = "\n…[content truncated]";

    private final ResponseTransformer responseTransformer;

    // v3.2.3: 流式安全上界（可选注入，缺省时用宽松常量默认值）
    @Autowired(required = false)
    private StreamingSafetyProperties streamingSafety;

    @Autowired(required = false)
    private MetricsCollector metricsCollector;

    @Autowired(required = false)
    private TokenUsageRecorder tokenUsageRecorder;

    @Autowired(required = false)
    private ApiKeyService apiKeyService;

    // v2.8.9: 资源池选择器(池路由后改写下游流式请求的 model 字段为实际实例名)
    @Autowired(required = false)
    private PoolSelector poolSelector;

    // v2.9.2: 记录治理
    @Autowired(required = false)
    private ApiCallHistoryRecorder callHistoryRecorder;

    @Autowired(required = false)
    private CallHistoryProperties callHistoryProperties;

    @Autowired(required = false)
    private SanitizationService sanitizationService;

    // v2.9.10: 响应缓存门面（可选注入，未装配时跳过流式缓存写）
    @Autowired(required = false)
    private ResponseCacheService responseCacheService;
    
    // #716：流式调用的成败回报口（可选注入；未装配时只记既有 metrics）
    @Autowired(required = false)
    private AdapterMetricsRecorder adapterMetricsRecorder;

    // #947：流式端点连接计数（可选注入；未装配时流语义完全不变）
    @Autowired(required = false)
    private SseConnectionMetrics sseConnectionMetrics;

    // 流式护栏（可选注入；未装配或未启用时链路完全不介入）
    @Autowired(required = false)
    private org.unreal.modelrouter.router.guard.StreamGuardService streamGuardService;

    /** 语义缓存（可选）：流式响应结束后异步写入，只写正文不写原始帧. */
    @Autowired(required = false)
    private SemanticCacheService semanticCacheService;

    /**
     * 可逆脱敏（可选）：请求侧换成占位符、响应侧换回原文。
     */
    @Autowired(required = false)
    private ReversiblePiiService reversiblePiiService;

    @Autowired(required = false)
    private org.unreal.modelrouter.pii.PiiProperties reversiblePiiProperties;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 上游错误体读取超时：错误响应很小，3 秒足够；超时/读取失败回落固定文案。
     */
    private static final Duration UPSTREAM_ERROR_BODY_TIMEOUT = Duration.ofSeconds(3);

    public StreamingRequestProcessor(final ResponseTransformer responseTransformer) {
        this.responseTransformer = responseTransformer;
    }

    /**
     * v2.8.9: 池路由后,将请求 Map 的 model 字段改写为实际实例名(仅池名触发)
     */
    @SuppressWarnings("unchecked")
    private Object rewriteModelField(final Object target, final String instanceName) {
        if (target instanceof Map && instanceName != null && poolSelector != null) {
            Object model = ((Map<String, Object>) target).get("model");
            if (model instanceof String && poolSelector.isPoolName((String) model)
                    && !model.equals(instanceName)) {
                ((Map<String, Object>) target).put("model", instanceName);
            }
        }
        return target;
    }

    /**
     * 处理流式请求
     *
     * @param request            请求对象
     * @param authorization      授权信息
     * @param client             WebClient实例
     * @param path               请求路径
     * @param selectedInstance   选中的实例
     * @param serviceType        服务类型
     * @param adapterType        适配器类型
     * @param transformChunkFn   数据块转换函数（可选）
     * @return 流式响应 ResponseEntity
     */
    public <T> Mono<? extends org.springframework.http.ResponseEntity<?>> processStreamingRequest(
            final T request,
            final String authorization,
            final WebClient client,
            final String path,
            final ModelRouterProperties.ModelInstance selectedInstance,
            final ModelServiceRegistry.ServiceType serviceType,
            final String adapterType,
            final Function<String, String> transformChunkFn,
            final ServerHttpRequest httpRequest) {

        final String capturedKeyId = captureApiKeyId(httpRequest);
        // #720：客户端是否要求 usage 帧
        final boolean includeUsage;
        if (httpRequest != null) {
            includeUsage = Boolean.TRUE.equals(
                    httpRequest.getAttributes().get(INCLUDE_USAGE_ATTRIBUTE));
        } else {
            includeUsage = false;
        }
        // v3.1 PR-2: 配额预留凭据（handler 在 selectInstance 前挂载；未预扣/账本未启用时为 null）
        final QuotaReservation quotaReservation = QuotaReservation.from(httpRequest);

        String instanceName = selectedInstance.getName();
        long requestStartTime = System.currentTimeMillis();
        // #716：流终端回调需要实例对象本身（记账要按实例落到熔断器与负载均衡器在途计数）
        final ModelRouterProperties.ModelInstance accountedInstance = selectedInstance;

        logger.debug("开始流式请求: adapter={}, instance={}, path={}", adapterType, instanceName, path);

        // v2.9.10: 流式缓存写 — 读取 handler 预存的缓存键（skipStreaming=false 且确定性请求时非空）
        final String cacheKeyForWrite;
        if (httpRequest != null && responseCacheService != null) {
            Object attr = httpRequest.getAttributes()
                    .get(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE);
            cacheKeyForWrite = (attr instanceof String key && !key.isBlank()) ? key : null;
        } else {
            cacheKeyForWrite = null;
        }

        // v2.9.2: 记录治理 - 在入口处序列化请求体
        final boolean visionRequest = VisionPayloadRedactor.isVisionRequest(request);
        final String capturedRequestBody;
        RecordLevel recordLevel = resolveRecordLevel();
        if (recordLevel != RecordLevel.METADATA_ONLY) {
            capturedRequestBody = serializeAndTruncate(request);
        } else {
            capturedRequestBody = null;
        }

        // Token 使用量追踪
        AtomicLong promptTokens = new AtomicLong(0);
        AtomicLong completionTokens = new AtomicLong(0);
        AtomicLong totalTokens = new AtomicLong(0);
        // v2.9.0: KV 缓存命中/未命中 token 追踪
        AtomicLong cacheHitTokens = new AtomicLong(0);
        AtomicLong cacheMissTokens = new AtomicLong(0);
        StringBuilder contentBuilder = new StringBuilder();
        AtomicReference<String> modelRef = new AtomicReference<>("unknown");

        // v3.2.3 (#127): 独立 token 估算计数（按全部增量累计，不受截断影响）+ 截断标记
        final int maxContentChars = maxContentChars();
        final int maxCacheChars = maxCacheChars();
        final AtomicLong contentChineseChars = new AtomicLong(0);
        final AtomicLong contentOtherChars = new AtomicLong(0);
        final AtomicBoolean contentSawAnyChar = new AtomicBoolean(false);
        final AtomicBoolean contentTruncated = new AtomicBoolean(false);
        // #356：是否已经产出过至少一个块 —— 决定失败时「按下游真实状态结束」（未产出）还是
        // 「先补协议 error 帧再终止」（已产出，此时 200 已提交，状态已无法更改）。
        final AtomicBoolean firstChunkEmitted = new AtomicBoolean(false);

        // v2.9.10: 流式缓存写 — 仅缓存键存在时收集变换后块与 finish_reason
        final List<String> transformedChunks = (cacheKeyForWrite != null) ? new ArrayList<>() : null;
        final AtomicReference<String> finishReasonRef = (cacheKeyForWrite != null)
                ? new AtomicReference<>(null) : null;
        // v3.2.3 (#127): 缓存字符预算 — 超预算的响应不缓存（缓存是优化，不是正确性）
        final AtomicLong cacheChars = new AtomicLong(0);
        final AtomicBoolean cacheOverBudget = new AtomicBoolean(false);
        // #721：是否见过终止标记 —— 没有终止标记的流即使 doOnComplete 也不许写缓存
        final AtomicBoolean terminatedSeen = new AtomicBoolean(false);
        // issue #1287: 响应中是否携带可逆脱敏占位符（detokenize 前后任一时刻命中）。
        // 命中即整条响应禁止写入任何缓存层（L1/语义）：占位符形态回放会漏出 [PII_n]，
        // 还原后的明文更是 PII 直存（缓存此前存的正是 detokenize 之后的文本）。
        final AtomicBoolean piiPlaceholderSeen = new AtomicBoolean(false);

        // v3.1 修复: 与非流式路径保持一致——实例自定义 headers 优先（含下游 Authorization），
        // 仅在实例未提供 Authorization 时回退到请求传入的 authorization。
        // 修复前流式路径写死 .header("Authorization", authorization)，导致"密钥只配在实例
        // headers 上"的部署（如内置 config/router/services.yml 的实例级 headers.Authorization）流式调用
        // 必然被下游 401 拒绝。
        final Map<String, String> instanceHeaders = (selectedInstance.getHeaders() != null)
                ? selectedInstance.getHeaders() : Map.of();
        final boolean hasInstanceAuth = instanceHeaders.keySet().stream()
                .anyMatch(key -> "Authorization".equalsIgnoreCase(key));

        // 可逆脱敏：同一次请求内 tokenize 与 detokenize 必须用同一个 scope
        final String piiScopeId = java.util.UUID.randomUUID().toString();

        // issue #1280：出站同源断言（纵深防御）——若 path 绕过写入侧校验（如绝对 URL），
        // 展开结果会丢弃 baseUrl 并改写目标地址；这里在构造请求前拒绝，不发出任何请求，
        // 以 Mono.error 交给上游错误链（不静默放行、不破坏已建响应流）。
        final java.net.URI targetUri;
        try {
            targetUri = OutboundRequestUriGuard.resolveSameOriginUri(selectedInstance.getBaseUrl(), path);
        } catch (RuntimeException ex) {
            logger.error("出站 URL 同源校验失败，拒绝请求: instance={}, baseUrl={}, path={}",
                    instanceName, selectedInstance.getBaseUrl(), path);
            return Mono.error(ex);
        }

        // 可逆脱敏 fail-closed（#1289）：在构造请求前完成请求体脱敏 —— 脱敏失败（默认
        // fail-on-error=true）时与出站同源校验一样以 Mono.error 交给错误链拒绝本次请求，
        // 此时一个字节都不会发往上游；绝不把未脱敏的明文转发给模型。
        //
        // issue #1347：请求体脱敏（写 vault）与还原映射预取都是同步 JPA 调用，统一在
        // boundedElastic 上执行，绝不落在 Netty 事件循环线程上。映射在流开始时（响应流构造
        // 之前）预取一次，之后每个分片只做内存替换（detokenizeChunk），不再查库。预取失败时
        // 打 error 日志并把该流的还原标记为不可用 —— 不能按未还原原样输出（那会把 [PII_n]
        // 占位符漏给客户端），因此检测到流内出现占位符时以 SanitizationException 终止响应
        // （与 #1289 fail-closed 一致）。
        final java.util.concurrent.atomic.AtomicReference<java.util.Map<String, String>> piiRestoredEntries =
                new java.util.concurrent.atomic.AtomicReference<>(java.util.Collections.emptyMap());
        final java.util.concurrent.atomic.AtomicBoolean piiRestoreAvailable =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final Mono<Object> piiPreparedBody = Mono
                .fromCallable(() -> {
                    if (reversiblePiiService == null) {
                        return java.util.Collections.<String, String>emptyMap();
                    }
                    return reversiblePiiService.loadScopeEntries(piiScopeId);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(ex -> {
                    logger.error("可逆脱敏映射预取失败，本流还原不可用（出现占位符将 fail-closed 终止）: instance={}",
                            instanceName, ex);
                    piiRestoreAvailable.set(false);
                    return Mono.just(java.util.Collections.<String, String>emptyMap());
                })
                .flatMap(entries -> {
                    piiRestoredEntries.set(entries == null ? java.util.Collections.emptyMap() : entries);
                    return Mono.fromCallable(() ->
                            piiTokenizedBody(rewriteModelField(request, instanceName), piiScopeId))
                            .subscribeOn(Schedulers.boundedElastic())
                            .doOnError(ex -> {
                                if (ex instanceof org.unreal.modelrouter.common.exception.SanitizationException) {
                                    logger.error("可逆脱敏失败，拒绝本次流式请求（fail-closed，不向下游转发明文）: instance={}",
                                            instanceName, ex);
                                }
                            });
                });

        WebClient.RequestBodySpec requestSpec = client.post()
                .uri(targetUri)
                .contentType(MediaType.APPLICATION_JSON);
        for (Map.Entry<String, String> header : instanceHeaders.entrySet()) {
            requestSpec = requestSpec.header(header.getKey(), header.getValue());
            logger.debug("应用实例自定义请求头: {} = {}", header.getKey(), "***");
        }
        if (!hasInstanceAuth && authorization != null && !authorization.isEmpty()) {
            requestSpec = requestSpec.header("Authorization", authorization);
        }
        // issue #1347：requestSpec 在上方循环中被反复重新赋值（非 effectively-final），
        // 不能被下方 piiPreparedBody.flatMap 的 lambda 捕获，固定一份 final 引用供 lambda 使用。
        final WebClient.RequestBodySpec boundRequestSpec = requestSpec;

        // 使用 ServerSentEvent 包装每个数据块，确保 SSE 格式正确。
        // v3.2.x (#257 A)：后处理链抽成局部 lambda —— /v1 面需要在**订阅响应体之前**先看下游状态，
        // 因此链路入口从「固定 retrieve()」改为「由调用方传入原始 chunk 流」；
        // legacy /api/** 面仍以同样的 retrieve().onStatus(...) 进入（见下方分支），语义逐字节不变。
        final Function<Flux<String>, Flux<ServerSentEvent<String>>> decorateChunks = rawChunks -> {
            // #720：上游若已经自带 usage 帧（部分 vLLM 会），就不再补第二帧
            final java.util.concurrent.atomic.AtomicBoolean usageFrameSeen =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            // 流式护栏：guardAborted 一旦为 true，本流不再产出上游内容，也不写缓存。
            final java.util.concurrent.atomic.AtomicBoolean guardAborted =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicReference<String> guardPolicy =
                    new java.util.concurrent.atomic.AtomicReference<>(null);
            // #2143：是否见过协议级终止信号（finish_reason / [DONE] / message_stop）。
            // 独立于缓存开关：客户端未要求 usage 时，OpenAI /v1 面只在见过终止信号后才补 [DONE]，
            // 避免把「上游干净关闭但无终止标记」的截断流伪装成正常结束（#257/#721 契约）。
            final java.util.concurrent.atomic.AtomicBoolean upstreamTerminationSeen =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            Flux<ServerSentEvent<String>> streamResponse = rawChunks
                .map(chunk -> {
                    firstChunkEmitted.set(true);
                    // #1844：上游以流内错误事件回报失败（Anthropic error / Cohere stream-error）
                    // 时不能当普通块放行 —— 否则会走正常收尾（补 [DONE]、记成功、写缓存）。
                    throwIfUpstreamErrorEvent(chunk);
                    if (isTerminatorChunk(chunk)) {
                        upstreamTerminationSeen.set(true);
                    }
                    // 提取 usage 信息和累积内容。
                    // v3.2.3: contentBuilder 与 doOnCancel/doOnError 的缓冲释放共享监视器
                    // （Reactor 不保证 cancel 与 onNext 串行，StringBuilder 非线程安全）。
                    int rawContentLenBefore;
                    int rawContentLenAfter;
                    synchronized (contentBuilder) {
                        rawContentLenBefore = contentBuilder.length();
                        extractUsageAndContent(chunk, promptTokens, completionTokens, totalTokens,
                                cacheHitTokens, cacheMissTokens, contentBuilder, modelRef);
                        // v3.2.3 (#127): 独立计数（截断前）+ 累积上界
                        accountAppendedChars(contentBuilder, rawContentLenBefore,
                                contentChineseChars, contentOtherChars, contentSawAnyChar);
                        rawContentLenAfter = contentBuilder.length();
                        if (contentBuilder.length() > maxContentChars) {
                            contentBuilder.setLength(maxContentChars);
                            contentTruncated.set(true);
                        }
                    }
                    final boolean rawAppendedContent = rawContentLenAfter > rawContentLenBefore;
                    // v2.9.10: 提取 finish_reason 用于流式缓存
                    if (cacheKeyForWrite != null) {
                        extractFinishReason(chunk, finishReasonRef);
                        // #721：记录终止标记（[DONE] / message_stop），作为写缓存的必要条件
                        if (isTerminatorChunk(chunk)) {
                            terminatedSeen.set(true);
                        }
                    }
                    // 流式护栏：ABORT 时用终止帧替换本块并让整条流到此为止；
                    // REDACT 时把改写后的文本交给后续的适配器变换（顺序：先脱敏，再变换）。
                    String guardedChunk = chunk;
                    if (streamGuardService != null && streamGuardService.enabled()) {
                        final org.unreal.modelrouter.router.guard.GuardDecision guardDecision =
                                streamGuardService.evaluate(chunk);
                        if (guardDecision.aborting()) {
                            guardAborted.set(true);
                            guardPolicy.set(guardDecision.policy());
                            // #2143：护栏阻断后下游仍以 [DONE] 终止（见本方法收尾的 filter+补帧），
                            // 这里把阻断视为已产生终止信号，避免 [DONE] 被去重后再也不补。
                            upstreamTerminationSeen.set(true);
                            logger.warn("流式响应被护栏阻断：policy={}, instance={}, adapter={}",
                                    guardDecision.policy(), instanceName, adapterType);
                            return ServerSentEvent.<String>builder().data("[DONE]").build();
                        }
                        if (guardDecision.redacted()) {
                            guardedChunk = guardDecision.output();
                        }
                    }
                    // 可逆脱敏：先把占位符换回原文，再做适配器变换（占位符本身与目标协议无关）
                    final String restoredChunk = detokenizeChunk(piiScopeId, guardedChunk,
                            piiRestoredEntries.get(), piiRestoreAvailable.get());
                    ServerSentEvent<String> sse = transformAndWrapChunk(restoredChunk, transformChunkFn);
                    if (sse == droppedChunk()) {
                        // #1242：适配器判定该上游事件无需下发，整块跳过（计数、缓存、记账都不参与）
                        return sse;
                    }
                    // #2143：变换后的 OpenAI 形态块带非空 finish_reason，或本身是 [DONE] 帧，
                    // 说明上游给出了协议级终止信号。
                    if (isDoneEvent(sse) || hasFinishReason(sse.data())) {
                        upstreamTerminationSeen.set(true);
                    }
                    // #2144：usage 帧是否已经由适配器下发给客户端，要看变换后的 chunk——
                    // Anthropic 的 message_start/message_delta 原始事件里也带 usage，
                    // 但 Claude 适配器变换后的 OpenAI chunk 不含它；在原始块上判定会误以为
                    // usage 帧已发过，导致 include_usage=true 时客户端收不到用量帧。
                    if (includeUsage && hasUsagePayload(sse.data())) {
                        usageFrameSeen.set(true);
                    }
                    // #1846：某些上游（Cohere）的 usage 要到适配器变换成 OpenAI chunk 后才出现，
                    // 只提取用量字段、不再累积正文（raw chunk 的正文已经由 extractUsageAndContent 记过）。
                    if (transformChunkFn != null && sse.data() != null) {
                        synchronized (contentBuilder) {
                            extractUsageOnly(sse.data(), promptTokens, completionTokens, totalTokens,
                                    cacheHitTokens, cacheMissTokens);
                            // #1846：raw chunk 无法识别正文的上游（如 Cohere 的 content-delta）在变换后
                            // 补提取一次正文；raw 已提取过正文的路径（OpenAI/Anthropic）不重复追加。
                            if (!rawAppendedContent) {
                                final int transformedLenBefore = contentBuilder.length();
                                extractTransformedContentOnly(sse.data(), contentBuilder);
                                accountAppendedChars(contentBuilder, transformedLenBefore,
                                        contentChineseChars, contentOtherChars, contentSawAnyChar);
                                if (contentBuilder.length() > maxContentChars) {
                                    contentBuilder.setLength(maxContentChars);
                                    contentTruncated.set(true);
                                }
                            }
                        }
                    }
                    // issue #1287: 可逆脱敏内容不进缓存 —— detokenize 前的占位符形态回放会漏出
                    // 占位符，detokenize 后的明文是 PII 直存；还原不完整（映射过期/丢失）时
                    // 块内残留占位符同样不能写。任一时刻命中即标记整条响应禁止写缓存。
                    if (hasPiiPlaceholders(guardedChunk) || hasPiiPlaceholders(restoredChunk)) {
                        piiPlaceholderSeen.set(true);
                    }
                    // v2.9.10: 收集变换后 data 串用于流式缓存（v3.2.3: 受缓存字符预算约束）
                    if (transformedChunks != null && !cacheOverBudget.get()) {
                        final String data = sse.data();
                        cacheChars.addAndGet(data != null ? data.length() : 0);
                        synchronized (transformedChunks) {
                            if (cacheChars.get() > maxCacheChars) {
                                cacheOverBudget.set(true);
                                transformedChunks.clear();
                            } else {
                                transformedChunks.add(data);
                            }
                        }
                    }
                    return sse;
                });

        // v3.2.3 (#126): 块间空闲看门狗 — 超时向上游 cancel（释放连接），
        // 向下游发出终止错误（TimeoutException），经 doOnError 回滚配额并释放累积缓冲。
        // 空闲型而非总时长型：长但持续产出的流不受影响。PT0S/负值可禁用。
        // 流式护栏：阻断帧发出后立即结束，不再等待上游后续内容。
        streamResponse = streamResponse.takeUntil(event -> guardAborted.get());

        final Duration idleTimeout = idleTimeout();
        if (idleTimeout != null && !idleTimeout.isZero() && !idleTimeout.isNegative()) {
            streamResponse = streamResponse.timeout(idleTimeout);
        }

        streamResponse = streamResponse
                .doOnComplete(() -> {
                    recordStreamingComplete(serviceType, adapterType, instanceName, requestStartTime);
                    // #716：流正常结束才是这次调用「成功」——建流时记成功会把熔断失败计数清零
                    reportStreamOutcome(serviceType, adapterType, accountedInstance, instanceName,
                            modelRef.get(), requestStartTime, AdapterMetricsRecorder.CallOutcome.SUCCESS, null);

                    // v2.9.10: 流式缓存写 — 完整成功流结束后缓存（错误/中断不触发 doOnComplete）
                    // v3.2.3 (#127): 超出缓存预算的响应不缓存
                    // #721：还必须见过终止标记 —— 上游干净关闭但没发 [DONE]/finish_reason 时，
                    // 半截内容曾被按默认 1 小时 TTL 缓存，后续同参数请求回放的都是缺尾输出。
                    final boolean terminated = terminatedSeen.get()
                            || (finishReasonRef != null && finishReasonRef.get() != null);
                    if (guardAborted.get() && cacheKeyForWrite != null) {
                        logger.debug("流式响应被护栏阻断，跳过写缓存: key={}, policy={}",
                                cacheKeyForWrite, guardPolicy.get());
                    }
                    if (cacheKeyForWrite != null && responseCacheService != null
                            && transformedChunks != null && !transformedChunks.isEmpty()
                            && !cacheOverBudget.get() && terminated && !guardAborted.get()
                            && !piiPlaceholderSeen.get()) {
                        final List<String> chunksToCache;
                        synchronized (transformedChunks) {
                            chunksToCache = List.copyOf(transformedChunks);
                        }
                        cacheStreamingResponse(cacheKeyForWrite, new CachedStreamingResponse(
                                chunksToCache,
                                modelRef.get(),
                                promptTokens.get() > 0 ? promptTokens.get() : null,
                                completionTokens.get() > 0 ? completionTokens.get() : null,
                                totalTokens.get() > 0 ? totalTokens.get() : null,
                                finishReasonRef != null ? finishReasonRef.get() : null,
                                true));
                    } else if (cacheKeyForWrite != null && piiPlaceholderSeen.get()) {
                        // issue #1287: 含可逆脱敏内容的响应不写缓存（fail-safe）——
                        // 写占位符形态会在回放时漏出 [PII_n]，写还原后的明文则是 PII 直存。
                        logger.warn("响应携带可逆脱敏占位符（或还原不完整），跳过写缓存（精确缓存与语义缓存）: key={}",
                                cacheKeyForWrite);
                    } else if (cacheKeyForWrite != null && !transformedChunks.isEmpty()
                            && !cacheOverBudget.get() && !terminated) {
                        logger.debug("#721 流未出现终止标记（[DONE]/finish_reason/message_stop），跳过写缓存: key={}",
                                cacheKeyForWrite);
                    }

                    // 语义缓存（L2/L3）：与 L1 独立，同一份正文写进租户池或公共池。
                    // 只在完整成功、未阻断、未超预算时写；脱敏与写库都放到 boundedElastic。
                    if (semanticCacheService != null && semanticCacheService.isEnabled()
                            && transformedChunks != null && !transformedChunks.isEmpty()
                            && !cacheOverBudget.get() && terminated && !guardAborted.get()
                            && !piiPlaceholderSeen.get() && !visionRequest) {
                        final Object semanticText = httpRequest.getAttributes()
                                .get(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE);
                        final Object tenantScope = httpRequest.getAttributes()
                                .get(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE);
                        final Object publicScope = httpRequest.getAttributes()
                                .get(ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE);
                        if (semanticText instanceof String text && !text.isBlank()) {
                            final List<String> chunksForSemantic;
                            synchronized (transformedChunks) {
                                chunksForSemantic = List.copyOf(transformedChunks);
                            }
                            final CachedStreamingResponse semanticValue = new CachedStreamingResponse(
                                    chunksForSemantic,
                                    modelRef.get(),
                                    promptTokens.get() > 0 ? promptTokens.get() : null,
                                    completionTokens.get() > 0 ? completionTokens.get() : null,
                                    totalTokens.get() > 0 ? totalTokens.get() : null,
                                    finishReasonRef != null ? finishReasonRef.get() : null,
                                    true);
                            final String writeScope = publicScope instanceof String p && !p.isBlank()
                                    ? p : (tenantScope instanceof String t2 && !t2.isBlank() ? t2 : null);
                            if (writeScope != null) {
                                Mono.fromRunnable(() -> semanticCacheService.put(writeScope, text, semanticValue))
                                        .subscribeOn(Schedulers.boundedElastic())
                                        .subscribe(null, error -> logger.debug(
                                                "语义缓存写入失败（忽略）: scope={}", writeScope));
                            }
                        }
                    }

                    // 记录 token 使用量(含 KV 缓存指标)。
                    // v3.2.3 (#127): 估算走独立计数，不依赖可能被截断的 contentBuilder。
                    recordTokenUsage(serviceType != null ? serviceType.name() : null, adapterType, instanceName, modelRef.get(),
                            promptTokens.get(), completionTokens.get(), totalTokens.get(),
                            cacheHitTokens.get(), cacheMissTokens.get(),
                            estimateTokensFromCounts(contentChineseChars.get(), contentOtherChars.get()),
                            contentSawAnyChar.get(), capturedKeyId, true, quotaReservation, totalTokens.get() == 0 && contentSawAnyChar.get());

                    // v2.9.2: 记录治理 - 记录含请求/响应体的调用历史
                    // 脱敏与落库不得阻塞 EventLoop（doOnComplete 可能在 IO 线程执行）
                    if (recordLevel != RecordLevel.METADATA_ONLY && callHistoryRecorder != null) {
                        final long duration = System.currentTimeMillis() - requestStartTime;
                        final String rawResponseBody;
                        synchronized (contentBuilder) {
                            rawResponseBody = recordedResponseBody(contentBuilder, contentTruncated.get());
                        }
                        final String modelForRecord = modelRef.get();
                        final long promptTok = promptTokens.get();
                        final long completionTok = completionTokens.get();
                        final long totalTok = totalTokens.get();
                        final boolean summarySanitize = recordLevel == RecordLevel.SUMMARY
                                && sanitizationService != null && rawResponseBody != null;

                        Mono<String> bodyMono = summarySanitize
                                ? sanitizationService.sanitizeForStorage(rawResponseBody, "application/json")
                                        .timeout(Duration.ofSeconds(5))
                                        .onErrorResume(e -> {
                                            logger.warn("流式响应体脱敏失败，正文按未记录处理: {}", e.getMessage());
                                            return Mono.just(SANITIZATION_FAILED_PLACEHOLDER);
                                        })
                                        .map(sanitized -> sanitized != null && !sanitized.isEmpty()
                                                ? sanitized : SANITIZATION_FAILED_PLACEHOLDER)
                                        .defaultIfEmpty(SANITIZATION_FAILED_PLACEHOLDER)
                                : Mono.just(rawResponseBody);

                        // 记录发生在 boundedElastic 线程上，ThreadLocal/MDC 已丢失，
                        // 必须在当前线程先取到 traceId 再由闭包带进去（#1160）
                        final String historyTraceId = currentTraceId();
                        bodyMono.subscribeOn(Schedulers.boundedElastic())
                                .subscribe(responseBodyForRecord -> {
                                    try {
                                        CallHistoryRecordDTO dto = CallHistoryRecordDTO.builder()
                                                .traceId(historyTraceId.isEmpty() ? null : historyTraceId)
                                                .serviceType(serviceType != null ? serviceType.name() : null)
                                                .modelName(modelForRecord)
                                                .provider(adapterType)
                                                .instanceName(instanceName)
                                                .instanceUrl(selectedInstance.getBaseUrl())
                                                .responseTimeMs(duration)
                                                .isSuccess(true)
                                                .promptTokens(promptTok > 0 ? promptTok : null)
                                                .completionTokens(completionTok > 0 ? completionTok : null)
                                                .totalTokens(totalTok > 0 ? totalTok : null)
                                                .apiKeyId(capturedKeyId)
                                                .requestBody(capturedRequestBody)
                                                .responseBody(responseBodyForRecord)
                                                .build();
                                        callHistoryRecorder.record(dto);
                                    } catch (Exception e) {
                                        logger.debug("流式调用历史记录失败: {}", e.getMessage());
                                    }
                                }, err -> logger.debug("流式调用历史脱敏订阅失败: {}", err.getMessage()));
                    }
                })
                // #1242：适配器丢弃的事件（见 transformAndWrapChunk 的哨兵约定）在这里滤掉，
                // 否则客户端会读到一个内容无意义的占位帧。
                .filter(event -> event != droppedChunk())
                .doOnError(throwable -> {
                    // v3.2.3 (#126/#127): 释放累积缓冲（空闲超时/异常终止时立即归还内存）。
                    // onError 与 onNext 串行，此处与 map() 无并发；同步仅统一监视器约定。
                    releaseAccumulation(contentBuilder, transformedChunks);
                    recordStreamingError(serviceType, adapterType, instanceName,
                            requestStartTime, throwable);
                    // #716：流内失败（含首块之后的 5xx / 空闲超时 / 连接中断）回挂到熔断器
                    reportStreamOutcome(serviceType, adapterType, accountedInstance, instanceName,
                            modelRef.get(), requestStartTime,
                            AdapterMetricsRecorder.classifyFailure(throwable),
                            throwable.getClass().getSimpleName());
                    // #710：已流出的 token 是真实成本 —— 异常路径也要入账并落一条失败调用记录
                    final long errorEstimated = estimateTokensFromCounts(
                            contentChineseChars.get(), contentOtherChars.get());
                    final long errorCompletion = completionTokens.get() > 0
                            ? completionTokens.get() : errorEstimated;
                    final long errorPrompt = promptTokens.get();
                    final long errorTotal = totalTokens.get() > 0
                            ? totalTokens.get() : errorPrompt + errorCompletion;
                    recordTokenUsage(serviceType != null ? serviceType.name() : null, adapterType, instanceName, modelRef.get(), errorPrompt, errorCompletion,
                            errorTotal, cacheHitTokens.get(), cacheMissTokens.get(), errorEstimated,
                            contentSawAnyChar.get(), capturedKeyId, false, null, completionTokens.get() <= 0 && contentSawAnyChar.get());
                    recordInterruptedCallHistory(serviceType, adapterType, instanceName, modelRef.get(),
                            accountedInstance != null ? accountedInstance.getBaseUrl() : null,
                            requestStartTime, errorPrompt, errorCompletion, errorTotal, capturedKeyId,
                            recordLevel, throwable.getClass().getSimpleName(), capturedRequestBody,
                            recordedResponseBody(contentBuilder, contentTruncated.get()));
                    // issue #1387：中断/异常与取消走同一条结算口径 —— 按已交付给客户端的产出结算，
                    // 产出为 0 的调用整笔撤销（请求不计、token 全退）。此前这里无条件整笔回滚，
                    // 与下方 doOnCancel 的按实际结算分道：同样已流出内容，客户端取消扣配额、上游
                    // 异常却不扣，而 token_usage 已记 errorTotal —— 用量账与配额账口径相反。
                    if (errorTotal > 0) {
                        QuotaReservation.settlePartial(quotaReservation, errorTotal);
                    } else {
                        QuotaReservation.settleFailure(quotaReservation);
                    }
                })
                .doOnCancel(() -> {
                    // v3.2.3 (#126/#127): 同样释放累积缓冲（cancel 不与 onNext 串行，须持锁）
                    releaseAccumulation(contentBuilder, transformedChunks);
                    // #716：客户端主动断开不是实例故障 —— 只把在途计数减掉，不累加熔断失败
                    reportStreamOutcome(serviceType, adapterType, accountedInstance, instanceName,
                            modelRef.get(), requestStartTime,
                            AdapterMetricsRecorder.CallOutcome.CLIENT_ERROR, "CLIENT_CANCELLED");
                    // #710：取消不是「这次请求没发生过」—— 已消耗部分入账并按实际结算，不再整笔回滚
                    final long cancelEstimated = estimateTokensFromCounts(
                            contentChineseChars.get(), contentOtherChars.get());
                    final long cancelCompletion = completionTokens.get() > 0
                            ? completionTokens.get() : cancelEstimated;
                    final long cancelPrompt = promptTokens.get();
                    final long cancelTotal = totalTokens.get() > 0
                            ? totalTokens.get() : cancelPrompt + cancelCompletion;
                    recordTokenUsage(serviceType != null ? serviceType.name() : null, adapterType, instanceName, modelRef.get(), cancelPrompt, cancelCompletion,
                            cancelTotal, cacheHitTokens.get(), cacheMissTokens.get(), cancelEstimated,
                            contentSawAnyChar.get(), capturedKeyId, false, null, completionTokens.get() <= 0 && contentSawAnyChar.get());
                    recordInterruptedCallHistory(serviceType, adapterType, instanceName, modelRef.get(),
                            accountedInstance != null ? accountedInstance.getBaseUrl() : null,
                            requestStartTime, cancelPrompt, cancelCompletion, cancelTotal, capturedKeyId,
                            recordLevel, "CLIENT_CANCELLED", capturedRequestBody,
                            recordedResponseBody(contentBuilder, contentTruncated.get()));
                    if (cancelTotal > 0) {
                        // 已流出部分付费、未流出部分退回；空请求仍整笔回滚，避免占额度
                        QuotaReservation.settlePartial(quotaReservation, cancelTotal);
                    } else {
                        QuotaReservation.settleFailure(quotaReservation);
                    }
                })
                // v3.2.x (#257): /v1 OpenAI 面在失败时先补一个协议形状 error 帧、再以异常终止
                // （不补 [DONE]：它是「正常结束」的语汇，补上会让截断被读成成功；详见 StreamingErrorTermination）。
                // #356：**只在首块之后**补帧 —— 首块之前失败时状态码还没提交，必须让异常原样上抛，
                // 才能按下游真实状态结束（#257 A 的状态保真）；若此时补帧，WebFlux 会先写出 200，
                // 客户端就把「下游 500」读成 200 + error 帧（本类测试的 face=v1 mode=before 用例钉住这一点）。
                .onErrorResume(throwable -> firstChunkEmitted.get()
                        ? StreamingErrorTermination.terminate(throwable, httpRequest, objectMapper)
                        : Flux.error(throwable));

            if (includeUsage) {
                // #720：OpenAI 语义要求 usage 帧出现在 [DONE] 之前、choices 为空数组。
                // 上游的 [DONE] 由网关重新发（保持「只有正常结束才有 [DONE]」这条既有契约）。
                streamResponse = streamResponse
                        .filter(event -> !isDoneEvent(event))
                        .concatWith(Flux.defer(() -> usageFrameSeen.get()
                                ? Flux.just(doneEvent())
                                : Flux.just(buildUsageEvent(modelRef.get(), promptTokens.get(),
                                        completionTokens.get(), totalTokens.get()), doneEvent())));
            } else if (isOpenAiV1Face(httpRequest)) {
                // #2143：OpenAI /v1 面未开启 include_usage 时，只有上游给出了终止信号
                // （finish_reason / [DONE] / message_stop）才补一个 [DONE] 收尾 ——
                // Gemini / Cohere / Ollama 等原生协议经适配器转换后不会产出 [DONE]，
                // 客户端只收到 finish_reason 块、一直等待终止哨兵。这里补齐：
                // 去掉上游已有的 [DONE] 再补一个，保证恰好出现一次且排在最后；
                // 上游干净关闭但没有任何终止标记属于截断流，不补 [DONE]（#257/#721 契约：
                // 不让截断被读成正常结束）；
                // 只作用于正常完成路径（错误路径在 onErrorResume 终止，不会走到 concatWith）；
                // Anthropic /v1/messages 与 legacy /api/** 面保持原有终止语义，不补 [DONE]。
                streamResponse = streamResponse
                        .filter(event -> !isDoneEvent(event))
                        .concatWith(Flux.defer(() -> upstreamTerminationSeen.get()
                                ? Flux.just(doneEvent()) : Flux.empty()));
            }

            return streamResponse;
        };

        if (StreamingErrorTermination.isV1Face(httpRequest)) {
            // #257 A：/v1 面在提交响应前按**下游真实状态**结束（不再统一成 500 + 空体），
            // 错误体由 /v1 面的既有协议化机制产出（ReactiveGlobalExceptionHandler → V1ErrorBodyMapper）。
            //
            // #356 修复：原实现用 `exchangeToMono` 并把 `clientResponse.bodyToFlux(...)` 交回框架。
            // `Mono.just(ResponseEntity...)` 会**立即终止**，WebClient 随之释放并排空响应体
            // ⇒ 框架后续订阅那个 body flux 时一个 chunk 都拿不到：客户端看到
            // `200 + text/event-stream + chunked` 但**响应体 0 字节**（根因已由
            // StreamingErrorPathRuntimeTest 的 face=v1 用例在本机确定性复现）。
            // 现改为 `retrieve()` + 状态保真的 `onStatus`：错误仍在**订阅响应体之前**发生，
            // 而正常流的 body 与 legacy 面走同一条已验证有帧的 `bodyToFlux` 路径。
            // #1300 修复：原实现 `bodyToFlux` 后 `Mono.just(ResponseEntity.ok()...)` —— 外层 Mono
            // 一创建就完成，上游 HTTP 错误要等到框架订阅 body 冷流时才发生，那时已退出
            // BaseAdapter.processRequestWithRetry 的 onErrorResume 重试上下文 ⇒ 流式 chat 配置的
            // maxRetries 形同虚设（首块前的上游 503/超时不会换实例重试）。
            // 现改为 `toEntityFlux`：「拿到响应头」就是可重试边界 —— 非 2xx / 建连失败 / 响应头阶段超时
            // 在本 Mono 内抛出，会被 BaseAdapter 捕获并按 RetryPolicy + 实例故障转移重试；
            // 只有拿到 2xx 之后才组装流，body 仍是冷流、逐块照旧。
            // 剩余限制（有意为之）：已收到 2xx 响应头、首块之前 body 中断不重试 ——
            // 此时响应已开始交付给渲染层，重试会导致重复输出，且无法再换实例改写响应头。
            return piiPreparedBody.flatMap(outboundPiiBody -> boundRequestSpec
                    .bodyValue(outboundPiiBody)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, clientResponse -> {
                        logger.warn("流式请求下游错误: instance={}, status={}",
                                instanceName, clientResponse.statusCode());
                        // P1：上游 4xx/5xx 的错误体此前被 releaseBody() 直接丢弃，
                        // error.message 恒为「下游服务错误」，context_length_exceeded /
                        // rate_limit_exceeded 等语义丢失。改为尽量读回并解析 error.message。
                        return upstreamErrorBody(clientResponse, "下游服务错误").flatMap(reason ->
                                Mono.error(new ResponseStatusException(clientResponse.statusCode(), reason)));
                    })
                    .toEntityFlux(String.class)
                    .map(entity -> {
                        final Flux<ServerSentEvent<String>> v1Stream = decorateChunks.apply(
                                entity.getBody() == null ? Flux.<String>empty() : entity.getBody());
                        final ResponseEntity<Flux<ServerSentEvent<String>>> response = ResponseEntity.ok()
                                .contentType(MediaType.TEXT_EVENT_STREAM)
                                .body(trackStream(v1Stream, "v1-chat-completions"));
                        return response;
                    }));
        }

        // legacy /api/** 面（与 Anthropic 面之外的其余路径）：保持既有语义 —— 200 + 流，异常在流内终止
        // #1300：与 v1 面同理 —— 响应头阶段错误发生在本 Mono 内（可被 BaseAdapter 重试），
        // 拿到 2xx 之后才组装冷流；剩余限制同 v1 面注释。
        return piiPreparedBody.flatMap(outboundPiiBody -> boundRequestSpec
                .bodyValue(outboundPiiBody)
                .retrieve()
                .onStatus(HttpStatusCode::is5xxServerError, clientResponse -> {
                    logger.error("流式请求5xx错误: instance={}, status={}", instanceName, clientResponse.statusCode());
                    return upstreamErrorBody(clientResponse, "下游服务错误").flatMap(reason ->
                            Mono.error(new ResponseStatusException(clientResponse.statusCode(), reason)));
                })
                .onStatus(HttpStatusCode::is4xxClientError, clientResponse -> {
                    logger.error("流式请求4xx错误: instance={}, status={}", instanceName, clientResponse.statusCode());
                    return upstreamErrorBody(clientResponse, "请求错误").flatMap(reason ->
                            Mono.error(new ResponseStatusException(clientResponse.statusCode(), reason)));
                })
                .toEntityFlux(String.class)
                .map(entity -> {
                    final Flux<ServerSentEvent<String>> legacyStream = decorateChunks.apply(
                            entity.getBody() == null ? Flux.<String>empty() : entity.getBody());
                    final ResponseEntity<Flux<ServerSentEvent<String>>> response = ResponseEntity.ok()
                            .contentType(MediaType.TEXT_EVENT_STREAM)
                            .body(trackStream(legacyStream, "chat-completions"));
                    return response;
                }));
    }

    /**
     * #947：给流式端点包一层活跃连接计数。
     *
     * <p>指标未装配时原样返回 —— 计数是观测能力，不能成为流式链路的必要条件。</p>
     *
     * @param stream   原始事件流
     * @param endpoint 端点标识（作为 gauge 标签）
     * @return 计数包装后的事件流
     */
    Flux<ServerSentEvent<String>> trackStream(final Flux<ServerSentEvent<String>> stream,
                                                      final String endpoint) {
        return sseConnectionMetrics == null ? stream : sseConnectionMetrics.track(stream, endpoint);
    }

    /**
     * 转换并包装数据块为 SSE 格式
     */
    private ServerSentEvent<String> transformAndWrapChunk(final String chunk,
                                                            final Function<String, String> transformFn) {
        final String transformed;
        if (transformFn != null) {
            transformed = transformFn.apply(chunk);
        } else {
            transformed = responseTransformer.transformStreamChunk(chunk);
        }

        // #1242：适配器可以返回 null 表示「这个上游事件不下发」（Anthropic 的 ping /
        // content_block_start / content_block_stop 之类没有正文的事件）。这里换成哨兵对象返回 ——
        // Reactor 的 map 不允许 onNext 为 null（会直接抛 NPE 并中断整条流），
        // 所以「丢弃」只能靠一个可识别的占位符 + 下游 filter。
        if (transformed == null) {
            return droppedChunk();
        }

        return ServerSentEvent.<String>builder()
                .data(transformed)
                .build();
    }

    /**
     * #720：判断一个 SSE 事件是不是终止帧 {@code [DONE]}。
     *
     * @param event SSE 事件
     * @return 是否为终止帧
     */
    private static boolean isDoneEvent(final ServerSentEvent<String> event) {
        final String data = event == null ? null : event.data();
        return data != null && "[DONE]".equals(data.trim());
    }

    /**
     * #2143：是否属于 OpenAI 协议面的 {@code /v1/**}（排除 Anthropic {@code /v1/messages}）。
     *
     * <p>该面以 {@code data: [DONE]} 作为正常结束语汇；Anthropic 面用 {@code message_stop}
     * 事件收尾，legacy {@code /api/**} 面保持原有语义 —— 两者不得补 OpenAI {@code [DONE]}。</p>
     *
     * @param httpRequest 当前客户端请求（可为 null）
     * @return 是否 OpenAI /v1 面
     */
    private static boolean isOpenAiV1Face(final ServerHttpRequest httpRequest) {
        if (httpRequest == null || httpRequest.getPath() == null) {
            return false;
        }
        final String path = httpRequest.getPath().value();
        return V1ErrorBodyMapper.isV1Path(path) && !V1ErrorBodyMapper.isAnthropicPath(path);
    }

    /**
     * #720：构造终止帧。
     *
     * @return 只含 {@code [DONE]} 的 SSE 事件
     */
    private static ServerSentEvent<String> doneEvent() {
        return ServerSentEvent.<String>builder().data("[DONE]").build();
    }

    /**
     * #1242：「该上游事件不下发」的哨兵。
     *
     * <p>用哨兵而不是 null，是因为 Reactor 的 {@code map} 在 {@code onNext} 为 null 时会抛
     * {@code NullPointerException} 并终止整条流 —— 那样一个 Anthropic 的 {@code ping}
     * 就能把整个响应打断。哨兵在下游被 filter 掉，不会出现在客户端可见的流里。</p>
     *
     * @return 可识别的丢弃标记
     */
    private static ServerSentEvent<String> droppedChunk() {
        return DROPPED_CHUNK;
    }

    /** #1242：丢弃标记的单一实例（用引用相等判定，避免与真实内容撞值）。 */
    private static final ServerSentEvent<String> DROPPED_CHUNK =
            ServerSentEvent.<String>builder().data("__dropped-chunk__").build();

    /**
     * #720：构造 usage 帧（OpenAI 语义：{@code choices} 为空数组，usage 三个计数）。
     *
     * @param model            模型名
     * @param promptTokens     prompt tokens
     * @param completionTokens completion tokens
     * @param totalTokens      total tokens
     * @return usage 帧
     */
    private ServerSentEvent<String> buildUsageEvent(final String model,
                                                     final long promptTokens,
                                                     final long completionTokens,
                                                     final long totalTokens) {
        final java.util.Map<String, Object> usage = new java.util.LinkedHashMap<>();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", totalTokens > 0 ? totalTokens : promptTokens + completionTokens);

        final java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("id", "chatcmpl-usage-" + java.util.UUID.randomUUID());
        payload.put("object", "chat.completion.chunk");
        payload.put("created", System.currentTimeMillis() / 1000L);
        payload.put("model", model != null ? model : "");
        payload.put("choices", java.util.List.of());
        payload.put("usage", usage);

        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (tools.jackson.core.JacksonException e) {
            json = "{\"choices\":[],\"usage\":{\"prompt_tokens\":" + promptTokens
                    + ",\"completion_tokens\":" + completionTokens + ",\"total_tokens\":" + usage.get("total_tokens") + "}}";
        }
        return ServerSentEvent.<String>builder().data(json).build();
    }

    /**
     * #716：把流式调用的最终结果回报给记账层（服务注册 / 熔断 / 指标 / 统计）。
     *
     * <p>非流式路径由 {@code BaseAdapter} 在响应就绪时记账；流式路径的「成功」必须等流正常结束，
     * 否则持续在首块之后失败的实例永远进不了 OPEN（#716）。</p>
     */
    private void reportStreamOutcome(final ModelServiceRegistry.ServiceType serviceType,
                                     final String adapterType,
                                     final ModelRouterProperties.ModelInstance instance,
                                     final String instanceName,
                                     final String modelName,
                                     final long startTime,
                                     final AdapterMetricsRecorder.CallOutcome outcome,
                                     final String errorCode) {
        final AdapterMetricsRecorder recorder = adapterMetricsRecorder;
        if (recorder == null || instance == null || serviceType == null) {
            return;
        }
        final long duration = System.currentTimeMillis() - startTime;
        try {
            recorder.recordCompleteCallStats(adapterType, instanceName, duration, outcome, errorCode,
                    modelName, serviceType, instance);
        } catch (RuntimeException e) {
            // 记账失败不得影响已终止的响应（与 BaseAdapter 的既有姿态一致）
            logger.debug("流式调用结果记账失败: {}", e.getMessage());
        }
    }

    /**
     * 记录流式请求完成指标
     */
    private void recordStreamingComplete(final ModelServiceRegistry.ServiceType serviceType,
                                          final String adapterType,
                                          final String instanceName,
                                          final long startTime) {
        if (metricsCollector != null) {
            long responseTime = System.currentTimeMillis() - startTime;
            metricsCollector.recordRequest(serviceType.name(), "STREAM", responseTime, "200");
            // #716：后端调用计数改由 AdapterMetricsRecorder 在流终端统一记录，避免重复计数
            logger.debug("流式请求完成: adapter={}, instance={}, duration={}ms",
                    adapterType, instanceName, responseTime);
        }
    }

    /**
     * 记录流式请求错误指标
     */
    private void recordStreamingError(final ModelServiceRegistry.ServiceType serviceType,
                                        final String adapterType,
                                        final String instanceName,
                                        final long startTime,
                                        final Throwable throwable) {
        if (metricsCollector != null) {
            long responseTime = System.currentTimeMillis() - startTime;
            // #716：失败计数同样由 AdapterMetricsRecorder 在流终端统一记录（只保留日志）
            logger.error("流式请求错误: adapter={}, instance={}, error={}",
                    adapterType, instanceName, throwable.getMessage());
        }
    }

    /**
     * #710：为被打断的流落一条调用记录（{@code isSuccess=false} + 错误码）。
     *
     * <p>与完成路径的区别只在于成功标记与错误码；响应体取中断前已累积的内容。
     * 记录等级为 {@code METADATA_ONLY} 或未注入记录器时直接跳过。</p>
     *
     * @param serviceType     服务类型
     * @param adapterType     适配器类型
     * @param instanceName    实例名
     * @param model           模型名
     * @param instanceUrl     实例地址（可为 null）
     * @param requestStartTime 请求开始时间
     * @param promptTokens    已用量：输入 token（可为 0）
     * @param completionTokens 已用量：输出 token（可为 0）
     * @param totalTokens     已用量：合计 token（可为 0）
     * @param apiKeyId        API Key 标识（可为 null）
     * @param recordLevel     记录等级（{@code METADATA_ONLY} 时跳过）
     * @param errorCode       错误码
     * @param requestBody     请求体（可为 null）
     * @param responseBody    中断前已累积的响应体（可为 null）
     * @since 3.5.5
     */
    @SuppressWarnings("checkstyle:ParameterNumber")
    private void recordInterruptedCallHistory(final ModelServiceRegistry.ServiceType serviceType,
                                              final String adapterType,
                                              final String instanceName,
                                              final String model,
                                              final String instanceUrl,
                                              final long requestStartTime,
                                              final long promptTokens,
                                              final long completionTokens,
                                              final long totalTokens,
                                              final String apiKeyId,
                                              final RecordLevel recordLevel,
                                              final String errorCode,
                                              final String requestBody,
                                              final String responseBody) {
        if (recordLevel == RecordLevel.METADATA_ONLY || callHistoryRecorder == null) {
            return;
        }
        try {
            final String historyTraceId = currentTraceId();
            final CallHistoryRecordDTO dto = CallHistoryRecordDTO.builder()
                    .traceId(historyTraceId.isEmpty() ? null : historyTraceId)
                    .serviceType(serviceType != null ? serviceType.name() : null)
                    .modelName(model)
                    .provider(adapterType)
                    .instanceName(instanceName)
                    .instanceUrl(instanceUrl)
                    .responseTimeMs(System.currentTimeMillis() - requestStartTime)
                    .isSuccess(false)
                    .errorCode(errorCode)
                    .promptTokens(promptTokens > 0 ? promptTokens : null)
                    .completionTokens(completionTokens > 0 ? completionTokens : null)
                    .totalTokens(totalTokens > 0 ? totalTokens : null)
                    .apiKeyId(apiKeyId)
                    .requestBody(requestBody)
                    .responseBody(responseBody)
                    .build();
            callHistoryRecorder.record(dto);
        } catch (RuntimeException e) {
            logger.debug("流式中断的调用历史记录失败: {}", e.getMessage());
        }
    }

    /**
     * 获取默认的数据块转换器
     */
    public Function<String, String> getDefaultChunkTransformer(final String adapterType) {
        return chunk -> responseTransformer.transformStreamChunk(chunk);
    }

    /**
     * 处理流式请求（使用默认转换器）
     */
    public <T> Mono<? extends org.springframework.http.ResponseEntity<?>> processStreamingRequest(
            final T request,
            final String authorization,
            final WebClient client,
            final String path,
            final ModelRouterProperties.ModelInstance selectedInstance,
            final ModelServiceRegistry.ServiceType serviceType,
            final String adapterType,
            final ServerHttpRequest httpRequest) {

        return processStreamingRequest(request, authorization, client, path,
                selectedInstance, serviceType, adapterType, null, httpRequest);
    }

    /**
     * #1844：上游以流内错误事件回报失败时（Anthropic {@code error} 事件 / Cohere
     * {@code stream-error} / {@code message-end} 的 {@code finish_reason: ERROR}），在进入
     * 内容与缓存处理之前抛出，统一走失败路径：不写缓存、不记成功、不补 {@code [DONE]}；
     * {@code /v1} OpenAI 面由 onErrorResume 补协议 error 帧。
     *
     * <p>检测放在处理器而不是只放在适配器：#1847 的 Anthropic 入站直通不再经过适配器转换，
     * 错误帧会原样到达这里。</p>
     */
    private void throwIfUpstreamErrorEvent(final String chunk) {
        if (chunk == null) {
            return;
        }
        String jsonPart = chunk;
        if (jsonPart.startsWith("data: ")) {
            jsonPart = jsonPart.substring(6);
        }
        final String trimmed = jsonPart.trim();
        if (trimmed.isEmpty() || "[DONE]".equals(trimmed) || trimmed.charAt(0) != '{') {
            return;
        }
        try {
            final JsonNode node = objectMapper.readTree(trimmed);
            final String type = node.path("type").asText("");
            if ("error".equals(type) || "stream-error".equals(type) || "ERROR".equals(type)) {
                throw new UpstreamStreamErrorException("上游流式返回错误事件");
            }
            if ("message-end".equals(type)
                    && "ERROR".equalsIgnoreCase(node.path("delta").path("finish_reason").asText(""))) {
                throw new UpstreamStreamErrorException("上游流式返回错误结束原因");
            }
        } catch (UpstreamStreamErrorException e) {
            throw e;
        } catch (JacksonException e) {
            logger.trace("Failed to detect upstream error event: {}", e.getMessage());
        }
    }

    /**
     * #2144：判断变换后即将下发的 SSE 载荷是否携带 OpenAI 形态的顶层 {@code usage} 对象。
     *
     * <p>必须在适配器变换<b>之后</b>判定：Anthropic 原始事件（{@code message_start} /
     * {@code message_delta}）也带 usage 字段，但 Claude 适配器不会把它映射进下发的
     * OpenAI chunk；在原始块上判定会把用量帧误判为已下发，导致 include_usage=true
     * 时客户端收不到 usage 帧。</p>
     *
     * @param payload SSE 载荷（可带或不带 {@code data: } 前缀）
     * @return 是否带顶层 usage 对象
     */
    private boolean hasUsagePayload(final String payload) {
        if (payload == null) {
            return false;
        }
        String jsonPart = payload;
        if (jsonPart.startsWith("data: ")) {
            jsonPart = jsonPart.substring(6);
        }
        final String trimmed = jsonPart.trim();
        if (trimmed.isEmpty() || "[DONE]".equals(trimmed) || trimmed.charAt(0) != '{') {
            return false;
        }
        try {
            final JsonNode usage = objectMapper.readTree(trimmed).get("usage");
            return usage != null && usage.isObject();
        } catch (JacksonException e) {
            logger.trace("Failed to parse transformed chunk for usage detection: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 从 SSE chunk 提取 usage 信息和累积响应内容
     *
     * @param chunk              SSE 数据块
     * @param promptTokens       prompt tokens 计数器
     * @param completionTokens   completion tokens 计数器
     * @param totalTokens        total tokens 计数器
     * @param cacheHitTokens     v2.9.0: KV 缓存命中 token 计数器
     * @param cacheMissTokens    v2.9.0: KV 缓存未命中 token 计数器
     * @param contentBuilder     内容累积器
     * @param modelRef           模型名称引用
     */
    private void extractUsageAndContent(final String chunk,
                                         final AtomicLong promptTokens,
                                         final AtomicLong completionTokens,
                                         final AtomicLong totalTokens,
                                         final AtomicLong cacheHitTokens,
                                         final AtomicLong cacheMissTokens,
                                         final StringBuilder contentBuilder,
                                         final AtomicReference<String> modelRef) {
        try {
            String jsonPart = chunk;
            if (chunk.startsWith("data: ")) {
                jsonPart = chunk.substring(6);
            }

            if ("[DONE]".equals(jsonPart.trim())) {
                return;
            }

            JsonNode jsonNode = objectMapper.readTree(jsonPart);

            // 提取模型名称
            if (jsonNode.has("model")) {
                modelRef.set(jsonNode.get("model").asText());
            }

            extractUsageFields(jsonNode, promptTokens, completionTokens, totalTokens,
                    cacheHitTokens, cacheMissTokens);

            // 累积响应内容（从 choices 中提取）
            if (jsonNode.has("choices")) {
                JsonNode choices = jsonNode.get("choices");
                if (choices.isArray() && choices.size() > 0) {
                    JsonNode delta = choices.get(0).path("delta");
                    if (delta.has("content")) {
                        contentBuilder.append(delta.get("content").asText());
                    }
                }
            }

            // issue #1242 后续：Anthropic / Gemini 的原生事件既没有 OpenAI 的 usage 形状，也没有
            // choices[].delta.content。不在原始 chunk 上解析，整条流式请求就会既拿不到真实用量、
            // 又拿不到内容供降级估算，最终按 0 token 落库（配额与账单都算漏）。
            final String eventType = jsonNode.path("type").asText("");
            if ("content_block_delta".equals(eventType)) {
                final JsonNode text = jsonNode.path("delta").path("text");
                if (text.isTextual()) {
                    contentBuilder.append(text.asText());
                }
            }

            final JsonNode candidates = jsonNode.path("candidates");
            if (candidates.isArray() && !candidates.isEmpty()) {
                final JsonNode parts = candidates.get(0).path("content").path("parts");
                if (parts.isArray()) {
                    for (final JsonNode part : parts) {
                        if (part.path("text").isTextual()) {
                            contentBuilder.append(part.get("text").asText());
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.trace("Failed to parse chunk for usage extraction: {}", e.getMessage());
        }
    }

    /**
     * #1846：适配器变换后可能才出现可识别的 usage（Cohere 的 message-end 事件只有
     * {@code billed_units}/{@code tokens}，变换成 OpenAI chunk 后才是标准 usage 帧）。
     * 只取用量字段、不再累积正文 —— raw chunk 的正文已经由 extractUsageAndContent 记过。
     */
    private void extractUsageOnly(final String chunk,
                                  final AtomicLong promptTokens,
                                  final AtomicLong completionTokens,
                                  final AtomicLong totalTokens,
                                  final AtomicLong cacheHitTokens,
                                  final AtomicLong cacheMissTokens) {
        try {
            String jsonPart = chunk;
            if (chunk.startsWith("data: ")) {
                jsonPart = chunk.substring(6);
            }
            if ("[DONE]".equals(jsonPart.trim())) {
                return;
            }
            extractUsageFields(objectMapper.readTree(jsonPart), promptTokens, completionTokens,
                    totalTokens, cacheHitTokens, cacheMissTokens);
        } catch (JacksonException e) {
            logger.trace("Failed to parse transformed chunk for usage extraction: {}", e.getMessage());
        }
    }

    /**
     * #1846：只在变换后的 chunk 上补提取 OpenAI 形状的正文（{@code choices[0].delta.content}）。
     * 只在 raw chunk 没有提取到正文时调用，避免同一段文本被追加两次。
     */
    private void extractTransformedContentOnly(final String chunk, final StringBuilder contentBuilder) {
        try {
            String jsonPart = chunk;
            if (chunk.startsWith("data: ")) {
                jsonPart = chunk.substring(6);
            }
            if ("[DONE]".equals(jsonPart.trim())) {
                return;
            }
            final JsonNode jsonNode = objectMapper.readTree(jsonPart);
            final JsonNode choices = jsonNode.path("choices");
            if (choices.isArray() && choices.size() > 0) {
                final JsonNode delta = choices.get(0).path("delta");
                if (delta.has("content")) {
                    contentBuilder.append(delta.get("content").asText());
                }
            }
        } catch (JacksonException e) {
            logger.trace("Failed to parse transformed chunk for content extraction: {}", e.getMessage());
        }
    }

    /**
     * 解析一个 JSON 片段里的用量字段，兼容 OpenAI / Anthropic / Gemini 三种形状。
     */
    private void extractUsageFields(final JsonNode jsonNode,
                                    final AtomicLong promptTokens,
                                    final AtomicLong completionTokens,
                                    final AtomicLong totalTokens,
                                    final AtomicLong cacheHitTokens,
                                    final AtomicLong cacheMissTokens) {
        // 本块是否自带 total_tokens；没有时由 prompt+completion 补齐（见方法末尾）
        boolean explicitTotal = false;

        // 提取 usage 信息（如果后端提供）
        if (jsonNode.has("usage")) {
            JsonNode usage = jsonNode.get("usage");
            if (usage.has("prompt_tokens")) {
                promptTokens.set(usage.get("prompt_tokens").asLong());
            }
            if (usage.has("completion_tokens")) {
                completionTokens.set(usage.get("completion_tokens").asLong());
            }
            if (usage.has("total_tokens")) {
                totalTokens.set(usage.get("total_tokens").asLong());
                explicitTotal = true;
            }
            // v2.9.0: 提取 KV 缓存命中/未命中 token 数
            // DeepSeek 形态
            if (usage.has("prompt_cache_hit_tokens")) {
                cacheHitTokens.set(usage.get("prompt_cache_hit_tokens").asLong());
            }
            if (usage.has("prompt_cache_miss_tokens")) {
                cacheMissTokens.set(usage.get("prompt_cache_miss_tokens").asLong());
            }
            // OpenAI/vLLM 形态: prompt_tokens_details.cached_tokens
            if (cacheHitTokens.get() == 0 && usage.has("prompt_tokens_details")) {
                JsonNode details = usage.get("prompt_tokens_details");
                if (details.has("cached_tokens")) {
                    cacheHitTokens.set(details.get("cached_tokens").asLong());
                }
            }
        }

        // Anthropic 原生事件（message_start / message_delta）
        final String eventType = jsonNode.path("type").asText("");
        if ("message_start".equals(eventType)) {
            applyAnthropicUsage(jsonNode.path("message").path("usage"),
                    promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
        } else if ("message_delta".equals(eventType)) {
            applyAnthropicUsage(jsonNode.path("usage"),
                    promptTokens, completionTokens, cacheHitTokens, cacheMissTokens);
        }

        // Gemini usageMetadata
        final JsonNode usageMetadata = jsonNode.path("usageMetadata");
        if (usageMetadata.isObject()) {
            if (usageMetadata.has("promptTokenCount")) {
                promptTokens.set(usageMetadata.get("promptTokenCount").asLong());
            }
            if (usageMetadata.has("candidatesTokenCount")) {
                completionTokens.set(usageMetadata.get("candidatesTokenCount").asLong());
            }
            if (usageMetadata.has("totalTokenCount")) {
                totalTokens.set(usageMetadata.get("totalTokenCount").asLong());
                explicitTotal = true;
            }
        }

        // Anthropic / Gemini 都不给 total_tokens。total 保持 0 会被上层误判成「后端没给用量」，
        // 于是用字符估算覆盖真实值，所以在这里补齐。
        if (!explicitTotal) {
            final long derived = promptTokens.get() + completionTokens.get();
            if (derived > 0) {
                totalTokens.set(derived);
            }
        }
    }

    /**
     * 把 Anthropic 事件里的 usage 字段读进计数器（issue #1242 后续）。
     *
     * <p>Anthropic 分两处给用量：{@code message_start.message.usage} 带 {@code input_tokens}，
     * {@code message_delta.usage} 带累计的 {@code output_tokens}。两处都是绝对值而非增量，
     * 所以直接覆盖写。</p>
     *
     * <p>#1848：{@code input_tokens} 不含缓存读/写 token，但两者同样计费且占满上下文，
     * OpenAI 口径的 prompt_tokens 必须把它们加回来；缓存读记为命中、其余记为未命中。</p>
     */
    private static void applyAnthropicUsage(final JsonNode usage,
                                            final AtomicLong promptTokens,
                                            final AtomicLong completionTokens,
                                            final AtomicLong cacheHitTokens,
                                            final AtomicLong cacheMissTokens) {
        if (usage == null || !usage.isObject()) {
            return;
        }
        final long cacheRead = usage.path("cache_read_input_tokens").asLong(0L);
        final long cacheCreation = usage.path("cache_creation_input_tokens").asLong(0L);
        if (usage.has("input_tokens") || cacheRead > 0 || cacheCreation > 0) {
            final long prompt = usage.path("input_tokens").asLong(0L) + cacheRead + cacheCreation;
            promptTokens.set(prompt);
            if (cacheRead > 0) {
                cacheHitTokens.set(cacheRead);
            }
            if (cacheRead > 0 || cacheCreation > 0) {
                cacheMissTokens.set(Math.max(0L, prompt - cacheRead));
            }
        }
        if (usage.has("output_tokens")) {
            completionTokens.set(usage.get("output_tokens").asLong());
        }
    }

    /**
     * 记录 Token 使用量
     * 如果后端未提供 usage 信息，则根据独立字符计数进行估算（与完整内容估算逐字节一致）
     *
     * <p>v3.1 PR-2: 本方法同时是流式链路的配额结算点——在 token 落库处按
     * {@code 实际 − 估算} 冲正预留（{@link QuotaReservation#settleSuccess(QuotaReservation, long)}），
     * 中断/异常路径由调用方的 {@code doOnError} / {@code doOnCancel} 回滚，
     * 凭据自身保证恰一次结算。</p>
     *
     * <p>v3.2.3 (#127): 估算入参改为独立累计的 token 数与「是否见过内容」标记，
     * 不再读取可能被截断的累积缓冲——截断不影响账单/配额。</p>
     */
    private void recordTokenUsage(final String serviceType,
                                   final String adapterType,
                                   final String instanceName,
                                   final String model,
                                   final long promptTokens,
                                   final long completionTokens,
                                   final long totalTokens,
                                   final long cacheHitTokens,
                                   final long cacheMissTokens,
                                   final long estimatedCompletionTokens,
                                   final boolean sawContent,
                                   final String apiKeyId,
                                   final boolean success,
                                   final QuotaReservation quotaReservation,
                                   final boolean usageEstimated) {
        // #1386：本次记录含估算值的两种情形 —— 调用方判定的（中断路径 completion 来自估算）
        // 或本方法估算分支替换的（后端无 usage 时按文本估算）
        final boolean estimated = usageEstimated || (totalTokens == 0 && sawContent);
        long finalPromptTokens = promptTokens;
        long finalCompletionTokens = completionTokens;
        long finalTotalTokens = totalTokens;

        // 如果后端未提供 usage，则估算（估算值来自独立计数，与截断无关）
        if (totalTokens == 0 && sawContent) {
            finalCompletionTokens = estimatedCompletionTokens;
            finalTotalTokens = finalPromptTokens + finalCompletionTokens;
            logger.debug("Token usage estimated: adapter={}, instance={}, prompt={}, completion={}, total={}",
                    adapterType, instanceName, finalPromptTokens, finalCompletionTokens, finalTotalTokens);
        } else if (totalTokens > 0) {
            logger.debug("Token usage from backend: adapter={}, instance={}, prompt={}, completion={}, total={}",
                    adapterType, instanceName, finalPromptTokens, finalCompletionTokens, finalTotalTokens);
        }

        // 只有当有实际 token 使用量时才记录（落库与配额结算解耦，结算见方法末尾 #1276）
        if (tokenUsageRecorder != null && finalTotalTokens > 0) {
            try {
                // 获取 traceId
                String traceId = TracingContextHolder.getCurrentTraceId();

                tokenUsageRecorder.recordTokenUsageNoAuth(
                        serviceType,
                        model,
                        adapterType,
                        instanceName,
                        null, // instanceUrl
                        apiKeyId, // #713：按 Key 统计所需
                        finalPromptTokens,
                        finalCompletionTokens,
                        finalTotalTokens,
                        traceId,
                        null, // clientIp
                        success, // #710：中断路径落 isSuccess=false，别把断流记成成功调用
                        null, // errorCode
                        null, // errorMessage
                        null, // responseTimeMs
                        estimated
                );

                // 更新 API Key 的每日 Token 使用量配额
                updateApiKeyTokenUsage(apiKeyId, finalTotalTokens);

                // v2.9.0: 记录 KV 缓存命中/未命中指标
                if (metricsCollector != null && (cacheHitTokens > 0 || cacheMissTokens > 0)) {
                    metricsCollector.recordCacheTokenUsage(adapterType, instanceName,
                            cacheHitTokens, cacheMissTokens);
                }

            } catch (Exception e) {
                logger.warn("Failed to record token usage: {}", e.getMessage());
            }
        }

        // v2.9.0: 即使 totalTokens==0，如果有缓存命中信息也记录指标
        if (tokenUsageRecorder != null && finalTotalTokens == 0 && metricsCollector != null
                && (cacheHitTokens > 0 || cacheMissTokens > 0)) {
            metricsCollector.recordCacheTokenUsage(adapterType, instanceName,
                    cacheHitTokens, cacheMissTokens);
        }

        // v3.1 PR-2 + #1276: 配额结算 — 按实际用量冲正预留（恰一次；失败/中断路径回滚）。
        // #1276: 结算不能绑在「拿到实际 token 用量」的条件块内 —— 上游 200 但流为空/无 usage
        // 时 finalTotalTokens 保持 0，此前整个 if 被跳过，预留（请求数 +1 + 预估 token）会
        // 永久占用配额直到窗口滚动。现在所有终止路径都结算：用量为 0 时按 0 冲正（预估 token
        // 全额退回）；error/cancel 路径的调用方已先 settleFailure/settlePartial，预留自带
        // AtomicBoolean 恰一次防重，重复调用会被忽略。
        QuotaReservation.settleSuccess(quotaReservation, finalTotalTokens);
    }

    /**
     * 更新 API Key 的 Token 使用量
     */
    private void updateApiKeyTokenUsage(final String apiKeyId, final long totalTokens) {
        if (apiKeyService == null || totalTokens <= 0 || apiKeyId == null) {
            return;
        }
        try {
            apiKeyService.updateTokenUsage(apiKeyId, totalTokens);
            logger.debug("API Key token usage updated: keyId={}, tokens={}", apiKeyId, totalTokens);
        } catch (Exception e) {
            logger.debug("Failed to update API Key token usage: keyId={}, error={}", apiKeyId, e.getMessage());
        }
    }

    /**
     * 从请求属性中捕获 API Key ID
     * 使用 ServiceRequestHandler 预存的 keyId（与 NonStreamingRequestProcessor 一致）
     */
    private String captureApiKeyId(final ServerHttpRequest httpRequest) {
        if (httpRequest == null) {
            return null;
        }
        try {
            Object keyId = httpRequest.getAttributes()
                    .get(org.unreal.modelrouter.router.handler.ServiceRequestHandler.API_KEY_ID_ATTRIBUTE);
            if (keyId instanceof String key && !key.isBlank()) {
                return key;
            }
        } catch (Exception e) {
            logger.debug("Failed to capture API Key ID from request attributes: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 根据内容估算 token 数量
     * 英文约 4 字符/token，中文约 2 字符/token
     */
    private long estimateTokens(final String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }

        int chineseChars = 0;
        int otherChars = 0;

        for (char c : content.toCharArray()) {
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                chineseChars++;
            } else if (!Character.isWhitespace(c)) {
                otherChars++;
            }
        }

        return (long) Math.ceil(chineseChars / CHINESE_CHARS_PER_TOKEN
                + otherChars / ENGLISH_CHARS_PER_TOKEN);
    }

    // ==================== v3.2.3 (#126, #127): 流式安全辅助 ====================

    /**
     * 释放累积缓冲（异常/取消终止时立即归还内存）。
     *
     * <p>{@code doOnCancel} 与 {@code onNext} 不保证串行，必须与 {@code map()} 中的
     * 累积写入共用监视器，避免 {@link StringBuilder}/{@link ArrayList} 并发损坏。</p>
     *
     * @param contentBuilder    内容累积缓冲
     * @param transformedChunks 流式缓存块收集器（无缓存键时为 {@code null}）
     */
    private void releaseAccumulation(final StringBuilder contentBuilder,
                                     final List<String> transformedChunks) {
        synchronized (contentBuilder) {
            contentBuilder.setLength(0);
        }
        if (transformedChunks != null) {
            synchronized (transformedChunks) {
                transformedChunks.clear();
            }
        }
    }

    /**
     * 将 contentBuilder 新增区间计入独立 token 估算计数（截断前调用，保证与完整内容估算一致）.
     *
     * @param contentBuilder   累积缓冲
     * @param from             本次增量起始下标
     * @param chineseChars     汉字计数（估算用，独立于缓冲）
     * @param otherChars       其余非空白字符计数（估算用，独立于缓冲）
     * @param sawAnyChar       是否出现过任意字符（含空白；决定估算分支是否启用）
     */
    private void accountAppendedChars(final StringBuilder contentBuilder,
                                      final int from,
                                      final AtomicLong chineseChars,
                                      final AtomicLong otherChars,
                                      final AtomicBoolean sawAnyChar) {
        final int to = contentBuilder.length();
        if (to <= from) {
            return;
        }
        sawAnyChar.set(true);
        for (int i = from; i < to; i++) {
            final char c = contentBuilder.charAt(i);
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                chineseChars.incrementAndGet();
            } else if (!Character.isWhitespace(c)) {
                otherChars.incrementAndGet();
            }
        }
    }

    /**
     * 由独立字符计数估算 token 数——与 {@link #estimateTokens(String)} 同一系数.
     *
     * <p>对未截断的同一段内容，结果与 {@code estimateTokens(contentBuilder.toString())}
     * 完全一致（先按字符分类计数再代入公式，除法顺序不变）。</p>
     *
     * @param chineseChars 汉字字符数
     * @param otherChars   其余非空白字符数
     * @return 估算 token 数（非负）
     */
    private long estimateTokensFromCounts(final long chineseChars, final long otherChars) {
        return (long) Math.ceil(chineseChars / CHINESE_CHARS_PER_TOKEN
                + otherChars / ENGLISH_CHARS_PER_TOKEN);
    }

    /**
     * 记录用响应体：有界前缀 + 截断标记（如有），再按 call-history 上限截断.
     *
     * @param contentBuilder    累积缓冲（已按 maxContentChars 收紧）
     * @param contentTruncated  是否发生过累积截断
     * @return 记录用响应体
     */
    private String recordedResponseBody(final StringBuilder contentBuilder, final boolean contentTruncated) {
        final String body = contentTruncated
                ? contentBuilder + TRUNCATION_MARKER
                : contentBuilder.toString();
        return truncate(body);
    }

    /**
     * 累积内容字符上限（配置优先，缺省 {@link #DEFAULT_MAX_CONTENT_CHARS}）.
     */
    private int maxContentChars() {
        if (streamingSafety != null && streamingSafety.getMaxContentChars() > 0) {
            return streamingSafety.getMaxContentChars();
        }
        return DEFAULT_MAX_CONTENT_CHARS;
    }

    /**
     * 流式缓存字符预算（配置优先，缺省 {@link #DEFAULT_MAX_CACHE_CHARS}）.
     */
    private int maxCacheChars() {
        if (streamingSafety != null && streamingSafety.getMaxCacheChars() > 0) {
            return streamingSafety.getMaxCacheChars();
        }
        return DEFAULT_MAX_CACHE_CHARS;
    }

    /**
     * 上游块间空闲超时（配置优先；PT0S/负值表示禁用）.
     */
    private Duration idleTimeout() {
        if (streamingSafety != null && streamingSafety.getIdleTimeout() != null) {
            return streamingSafety.getIdleTimeout();
        }
        return DEFAULT_IDLE_TIMEOUT;
    }

    /**
     * #721：判断一个 SSE 块是否携带终止标记。
     *
     * <p>认三种形态：OpenAI 的 {@code [DONE]}、任意协议的 {@code finish_reason} 非空块（由
     * {@link #extractFinishReason} 单独处理）、Anthropic 的 {@code message_stop}。</p>
     *
     * @param chunk 原始 SSE 块（可能含 {@code data: } 前缀）
     * @return 是否携带终止标记
     */
    static boolean isTerminatorChunk(final String chunk) {
        if (chunk == null) {
            return false;
        }
        final String payload = chunk.startsWith("data: ") ? chunk.substring(6) : chunk;
        final String trimmed = payload.trim();
        return "[DONE]".equals(trimmed) || trimmed.contains("\"message_stop\"");
    }

    /**
     * #2143：判断一个块是否携带 OpenAI 形态的非空 {@code finish_reason}。
     *
     * <p>用于在未开启 {@code include_usage} 时识别上游已经正常结束，决定是否补 {@code [DONE]}。
     *
     * @param payload SSE data 载荷（可能含 {@code data: } 前缀）
     * @return 是否携带非空 finish_reason
     */
    private boolean hasFinishReason(final String payload) {
        if (payload == null || !payload.contains("\"finish_reason\"")) {
            return false;
        }
        try {
            String jsonPart = payload;
            if (jsonPart.startsWith("data: ")) {
                jsonPart = jsonPart.substring(6);
            }
            if ("[DONE]".equals(jsonPart.trim())) {
                return false;
            }
            JsonNode jsonNode = objectMapper.readTree(jsonPart);
            JsonNode choices = jsonNode.get("choices");
            if (choices != null && choices.isArray()) {
                for (JsonNode choice : choices) {
                    JsonNode finishReason = choice.get("finish_reason");
                    if (finishReason != null && !finishReason.isNull() && !finishReason.asText().isEmpty()) {
                        return true;
                    }
                }
            }
        } catch (JacksonException e) {
            logger.trace("Failed to inspect finish_reason from chunk: {}", e.getMessage());
        }
        return false;
    }

    /**
     * v2.9.10: 从 SSE 块提取 finish_reason（用于流式缓存）.
     *
     * <p>与 {@code extractUsageAndContent} 独立，避免修改其签名破坏既有反射测试。
     *
     * @param chunk           原始 SSE 块（可能含 {@code data: } 前缀）
     * @param finishReasonRef finish_reason 累积引用（最后非 null 值生效）
     */
    private void extractFinishReason(final String chunk, final AtomicReference<String> finishReasonRef) {
        try {
            String jsonPart = chunk;
            if (chunk.startsWith("data: ")) {
                jsonPart = chunk.substring(6);
            }
            if ("[DONE]".equals(jsonPart.trim())) {
                return;
            }
            JsonNode jsonNode = objectMapper.readTree(jsonPart);
            if (jsonNode.has("choices")) {
                JsonNode choices = jsonNode.get("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    JsonNode choice = choices.get(0);
                    if (choice.has("finish_reason") && !choice.get("finish_reason").isNull()) {
                        finishReasonRef.set(choice.get("finish_reason").asText());
                    }
                }
            }
        } catch (Exception e) {
            logger.trace("Failed to extract finish_reason from chunk: {}", e.getMessage());
        }
    }

    /**
     * v2.9.10: 写入流式响应缓存.
     *
     * <p>仅在完整成功流（doOnComplete 正常触发）时调用；
     * 键为空或数据不完整时不写。
     *
     * @param cacheKey         缓存键
     * @param cachedResponse   流式缓存值
     */
    void cacheStreamingResponse(final String cacheKey, final CachedStreamingResponse cachedResponse) {
        if (cacheKey == null || cachedResponse == null || responseCacheService == null) {
            return;
        }
        // #1450：本方法在 doOnComplete 里被调用，而流式链路的 onComplete 可能跑在 Netty IO 线程上；
        // Redis / 本地缓存的写操作不能压在事件循环里（同方法内语义缓存与调用历史都已切到 boundedElastic）。
        Mono.fromRunnable(() -> responseCacheService.store(cacheKey, cachedResponse))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(null, error -> logger.debug(
                        "流式响应写入缓存失败（忽略）: key={}, error={}", cacheKey, error.getMessage()));
    }

    // ==================== v2.9.2: 记录治理辅助方法 ====================

    /**
     * 解析当前记录级别（默认 METADATA_ONLY）
     */
    private RecordLevel resolveRecordLevel() {
        if (callHistoryProperties != null) {
            return callHistoryProperties.getRecordLevel();
        }
        return RecordLevel.METADATA_ONLY;
    }

    /**
     * 将对象序列化为 JSON 字符串并截断到 maxContentLength
     */
    private String serializeAndTruncate(final Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            String json = VisionPayloadRedactor.toRedactedJson(obj, objectMapper);
            return truncate(json);
        } catch (Exception e) {
            logger.debug("序列化请求体失败: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 截断字符串到 maxContentLength
     */
    private String truncate(final String content) {
        if (content == null) {
            return null;
        }
        int maxLen = callHistoryProperties != null ? callHistoryProperties.getMaxContentLength() : 65536;
        if (content.length() > maxLen) {
            return content.substring(0, maxLen);
        }
        return content;
    }

    /**
     * 请求侧脱敏：启用时把请求体序列化后换成占位符，返回字符串交给 WebClient。
     *
     * <p>失败语义由 {@code jairouter.pii.reversible.fail-on-error} 决定（#1289）：</p>
     * <ul>
     *   <li><b>默认 {@code true}（fail-closed）</b>：脱敏是安全边界，抛出
     *       {@link org.unreal.modelrouter.common.exception.SanitizationException}，由调用侧
     *       {@code Mono.error} 拒绝本次请求 —— 宁可请求失败，也不把未脱敏的明文发给上游；</li>
     *   <li><b>{@code false}（旧行为）</b>：记 warn 后原样返回未脱敏的对象，按原文转发。</li>
     * </ul>
     */
    Object piiTokenizedBody(final Object body, final String scopeId) {
        if (reversiblePiiService == null || !reversiblePiiService.enabled() || body == null) {
            return body;
        }
        try {
            final String json = objectMapper.writeValueAsString(body);
            return reversiblePiiService.tokenizeNow(scopeId, json);
        } catch (RuntimeException ex) {
            if (reversiblePiiService.failOnError()) {
                throw new org.unreal.modelrouter.common.exception.SanitizationException(
                        "数据脱敏不可用，请求被拒绝", ex,
                        org.unreal.modelrouter.common.constants.ErrorCode.SANITIZATION_FAILED.code());
            }
            logger.warn("流式请求的可逆脱敏失败，按未脱敏转发（jairouter.pii.reversible.fail-on-error=false）: {}",
                    ex.getMessage());
            return body;
        }
    }

    /**
     * 响应侧还原：逐块替换。
     *
     * <p>不做跨块缓冲。SSE 的每个 chunk 是一段完整 JSON，占位符被切开时（{@code [P} + {@code II_1]}）
     * 字符串层面的缓冲会被 JSON 自身的方括号干扰，判定不可靠；强行缓冲反而可能拼坏 JSON 结构。
     * 结果是这一块还原不到 —— 客户端把相邻块拼起来后看到的是完整的 {@code [PII_1]}，
     * 也就是「占位符原样保留」这条既定语义在流式下的表现。</p>
     */
    /**
     * 还原单个响应分片（issue #1347）：纯内存字符串替换，不访问数据库。
     *
     * <p>占位符映射由流式链路在流开始时（响应流构造之前）预取一次
     * （{@code ReversiblePiiService#loadScopeEntries}，boundedElastic 上执行），本方法在
     * 分片变换 lambda 内逐片调用，绝不引入同步 JPA 查询。</p>
     *
     * <p>fail-closed（#1289）：映射预取失败（{@code restoreAvailable=false}）时本流无法还原；
     * 若把含占位符的分片原样输出会把 {@code [PII_n]} 形态漏给客户端，因此检测到占位符即抛
     * {@link org.unreal.modelrouter.common.exception.SanitizationException} 终止响应。</p>
     */
    String detokenizeChunk(final String scopeId, final String chunk,
                           final java.util.Map<String, String> restoredEntries,
                           final boolean restoreAvailable) {
        if (reversiblePiiService == null || !reversiblePiiService.enabled() || chunk == null) {
            return chunk;
        }
        if (!restoreAvailable) {
            if (hasPiiPlaceholders(chunk)) {
                throw new org.unreal.modelrouter.common.exception.SanitizationException(
                        "数据还原不可用，响应被终止",
                        org.unreal.modelrouter.common.constants.ErrorCode.SANITIZATION_FAILED.code());
            }
            return chunk;
        }
        if (restoredEntries == null || restoredEntries.isEmpty()) {
            return chunk;
        }
        String result = chunk;
        for (final java.util.Map.Entry<String, String> entry : restoredEntries.entrySet()) {
            if (!result.contains(entry.getKey())) {
                continue;
            }
            result = result.replace(entry.getKey(), entry.getValue());
        }
        return result;
    }

    /**
     * 文本是否仍含可逆脱敏占位符（issue #1287）.
     *
     * <p>detokenize 之前命中说明源头是可逆脱敏内容；detokenize 之后仍命中说明还原
     * 不完整（映射过期/丢失）。两种形态都不得写入缓存层。</p>
     *
     * @param text 待查文本，可为 {@code null}
     * @return 含占位符时返回 {@code true}
     */
    private boolean hasPiiPlaceholders(final String text) {
        return text != null
                && reversiblePiiService != null
                && reversiblePiiService.enabled()
                && reversiblePiiService.countPlaceholders(text) > 0;
    }

    private String placeholderPrefix() {
        final String prefix = reversiblePiiProperties == null
                ? "" : reversiblePiiProperties.getPlaceholderPrefix();
        return (prefix == null || prefix.isEmpty() ? "PII" : prefix) + "_";
    }
    /**
     * 当前请求的追踪 ID
     *
     * <p>优先读 MDC（{@code RequestIdWebFilter} 写入，值稳定），
     * 回落追踪上下文的 ThreadLocal；都没有返回空串，由调用方决定是否留空。</p>
     */
    private static String currentTraceId() {
        final String mdcTraceId = org.slf4j.MDC.get(org.unreal.modelrouter.common.filter.RequestIdWebFilter.MDC_TRACE_ID_KEY);
        if (mdcTraceId != null && !mdcTraceId.isEmpty()) {
            return mdcTraceId;
        }
        final String contextTraceId = TracingContextHolder.getCurrentTraceId();
        return contextTraceId != null ? contextTraceId : "";
    }

    /**
     * 读回上游 4xx/5xx 的错误体并解析成客户端可见的 error.message（P1：流式错误体此前被丢弃）。
     *
     * <p>读体本身即消费/释放响应体，不再额外 {@code releaseBody()}；读取失败、超时、
     * 或正文不是带 {@code error.message} 的 JSON（例如网关 HTML 错误页）一律回落
     * {@code fallback}，不把上游正文原样透传给客户端。</p>
     *
     * @param clientResponse 上游错误响应
     * @param fallback       解析不出时的固定文案
     * @return 客户端可见的错误原因（至多 180 字符）
     */
    private Mono<String> upstreamErrorBody(final ClientResponse clientResponse, final String fallback) {
        return clientResponse.bodyToMono(String.class)
                .timeout(UPSTREAM_ERROR_BODY_TIMEOUT)
                .onErrorReturn("")
                .defaultIfEmpty("")
                .map(body -> extractUpstreamErrorMessage(body, fallback));
    }

    /**
     * 从上游错误体里提取 {@code error.message}（兼容 {@code {"error":"..."}} 与 {@code {"message":"..."}}）.
     *
     * @param body     上游错误体，可为 {@code null}
     * @param fallback 解析不出时的固定文案
     * @return 错误消息（截断到 180 字符，避免命中 {@code reasonMessageOf} 的可疑判定）
     */
    private String extractUpstreamErrorMessage(final String body, final String fallback) {
        if (body == null || body.isBlank()) {
            return fallback;
        }
        try {
            final JsonNode root = objectMapper.readTree(body);
            final JsonNode error = root.path("error");
            String message = error.isObject() ? error.path("message").asText(null)
                    : error.isTextual() ? error.asText(null) : null;
            if (message == null || message.isBlank()) {
                message = root.path("message").asText(null);
            }
            if (message != null && !message.isBlank()) {
                return truncateErrorMessage(message);
            }
        } catch (JacksonException ignored) {
            // 非 JSON（例如网关 HTML 错误页）不回显上游正文，回落固定文案
        }
        return fallback;
    }

    private static String truncateErrorMessage(final String message) {
        final String trimmed = message.trim();
        return trimmed.length() <= 180 ? trimmed : trimmed.substring(0, 180) + "...";
    }

}
