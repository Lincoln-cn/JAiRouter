package org.unreal.modelrouter.router.adapter.request;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.MDC;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.common.filter.RequestIdWebFilter;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;
import org.unreal.modelrouter.pii.PiiAuditService;
import org.unreal.modelrouter.router.adapter.UpstreamResponseFormatException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.unreal.modelrouter.auth.sanitization.SanitizationService;
import org.unreal.modelrouter.auth.security.quota.QuotaReservation;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.DownstreamServiceException;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.router.adapter.OutboundRequestUriGuard;
import org.unreal.modelrouter.router.adapter.builder.RequestBuilder;
import org.unreal.modelrouter.router.adapter.handler.MultipartRequestHandler;
import org.unreal.modelrouter.router.adapter.ResponseBodyLogSummary;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.model.InstanceKeys;
import org.unreal.modelrouter.router.cache.SemanticCacheScope;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.pii.PiiDetector;
import org.unreal.modelrouter.pii.ReversiblePiiService;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import org.unreal.modelrouter.router.vision.VisionPayloadRedactor;

import java.time.Duration;
import java.util.Map;
import java.util.function.Function;

/**
 * 非流式请求处理器 - v2.26.6
 *
 * 从 BaseAdapter 提取的非流式请求处理逻辑，支持：
 * 1. 请求转换（transformRequest）
 * 2. 响应转换（transformResponse）
 * 3. RouterResponse 包装
 * 4. 二进制响应处理
 * 5. 指标记录
 *
 * @since v2.5.9
 */
import org.springframework.stereotype.Component;

@Component
public class NonStreamingRequestProcessor {

    private static final Logger logger = LoggerFactory.getLogger(NonStreamingRequestProcessor.class);

    private final ObjectMapper objectMapper;
    private final RequestBuilder requestBuilder;
    private final AdapterMetricsRecorder metricsRecorder;
    private final TokenUsageExtractor tokenUsageExtractor;

    @Autowired(required = false)
    private CallHistoryProperties callHistoryProperties;

    @Autowired(required = false)
    private SanitizationService sanitizationService;

    /**
     * v2.9.9: 响应缓存门面（可选注入，未装配时跳过缓存写）
     */
    @Autowired(required = false)
    private ResponseCacheService responseCacheService;

    /** 语义缓存（近似请求复用）；{@code null} 表示未装配，语义写入短路. */
    @Autowired(required = false)
    private SemanticCacheService semanticCacheService;

    /** 独立于脱敏开关的 PII 探测器：命中即放弃本次语义缓存写入. */
    @Autowired(required = false)
    private PiiDetector piiDetector;

    /**
     * 可逆脱敏（#987）：{@code null} 表示未装配，请求体按原样发出。
     */
    @Autowired(required = false)
    private ReversiblePiiService reversiblePiiService;

    @Autowired(required = false)
    private PiiAuditService piiAuditService;

    /**
     * 非流式请求的单次上游调用总时长上限（#1260），单位秒；{@code <= 0} 表示不设上限。
     *
     * <p>为什么必须有这个旋钮：{@code jairouter.webclient.response-timeout-seconds}（默认 60）
     * 是 Reactor Netty 的<b>相邻两次网络读</b>上限，不是总时长。上游只要每 59 秒吐 1 个字节，
     * 一个非流式请求就能一直挂着 —— 它会一直占着连接池 slot 与 {@code boundedElastic} 线程，
     * 直到上游自己断开。流式早有同类保护（{@code StreamingSafetyProperties#idleTimeout}，默认 5 分钟），
     * 非流式此前完全没有。</p>
     *
     * <p>默认 600 秒（10 分钟）：非流式生成 3~5 分钟的长文本是合法场景，
     * 不能像读间隔那样压到 60 秒。超时抛 {@code TimeoutException}，
     * 由 {@code ReactiveGlobalExceptionHandler} 映射成 504「下游服务响应超时」。</p>
     *
     * <p><b>语义边界</b>：这是<b>单次尝试</b>的上限，不是整个请求的上限 —— BaseAdapter 的重试
     * 在更外层，每次重试都会重新计时。重试次数本身有上限，所以最坏耗时 = 重试次数 × 该值。</p>
     */
    @Value("${jairouter.router.non-streaming.total-timeout-seconds:600}")
    private long totalTimeoutSeconds = 600L;

    public NonStreamingRequestProcessor(
            final ObjectMapper objectMapper,
            final RequestBuilder requestBuilder,
            final AdapterMetricsRecorder metricsRecorder,
            final TokenUsageExtractor tokenUsageExtractor) {
        this.objectMapper = objectMapper;
        this.requestBuilder = requestBuilder;
        this.metricsRecorder = metricsRecorder;
        this.tokenUsageExtractor = tokenUsageExtractor;
    }

    /**
     * 处理非流式请求（统一入口）
     *
     * @param request            原始请求对象
     * @param authorization      授权头
     * @param client             WebClient 实例
     * @param path               请求路径
     * @param selectedInstance   选中的实例
     * @param serviceType        服务类型
     * @param responseType       响应类型（String.class 或 byte[].class）
     * @param adapterType        适配器类型
     * @param transformRequestFn 请求转换函数
     * @param transformResponseFn 响应转换函数
     * @param multipartHandler   Multipart 请求处理器
     * @return 响应实体
     */
    public <T> Mono<? extends ResponseEntity<?>> processRequest(
            final T request,
            final String authorization,
            final WebClient client,
            final String path,
            final ModelInstance selectedInstance,
            final ServiceType serviceType,
            final Class<?> responseType,
            final String adapterType,
            final Function<Object, Object> transformRequestFn,
            final Function<Object, Object> transformResponseFn,
            final MultipartRequestHandler multipartHandler,
            final ServerHttpRequest httpRequest,
            final Map<String, String> additionalHeaders) {

        // 0. 从请求属性中获取 API Key ID（由 ServiceRequestHandler 在认证阶段存入）
        final String capturedKeyId = tokenUsageExtractor.extractKeyIdFromRequest(httpRequest);
        // v3.1 PR-2: 配额预留凭据（handler 在 selectInstance 前挂载；未预扣/账本未启用时为 null）
        final QuotaReservation quotaReservation = QuotaReservation.from(httpRequest);
        // v2.9.9: 从请求属性读取响应缓存键（由 ServiceRequestHandler 认证阶段生成；
        // 流式/非确定性/未启用请求键为空 → 写缓存自然跳过）
        final String responseCacheKey = extractResponseCacheKey(httpRequest);
        // issue #1285: 规则命中「改变响应目标维度」时 handler 会打上该标记——本次请求的响应
        // 不能写缓存（语义缓存的 scope 在此处就地构造，摘属性盖不住，必须显式跳过写入）。
        final boolean ruleSkipsCache = skipsCacheWrite(httpRequest);

        // 1. 请求转换
        Object transformedRequest = transformRequestFn.apply(request);
        String instanceName = selectedInstance.getName();
        // v2.8.9: 池路由后,下游请求 model 改写为实际实例模型名(auto-model/池名不再透传上游)
        String requestedModel = tokenUsageExtractor.extractRequestModel(request);
        tokenUsageExtractor.rewriteModelField(transformedRequest, requestedModel, instanceName);
        // #1574 / #1576：写侧语义缓存作用域与读侧同源（ResponseCacheResolver.prepareKey 写入的
        // attribute），L3 公共池可用时优先写公共池；属性缺失时回落租户作用域。
        final String semanticWriteScope = resolveSemanticWriteScope(httpRequest, capturedKeyId, requestedModel);
        // #2028：语义缓存写侧必须使用读侧同源的原始请求文本，与调用历史的记录级别和
        // maxContentLength 截断解耦；历史捕获的 capturedRequestBody 可能为 null、被截断，
        // 或是适配器改写后的形态（顶层字段进入 extra_body 会改变语义签名）。
        final String semanticRequestText = ruleSkipsCache
                ? null : resolveSemanticCacheText(httpRequest, request);
        long requestStartTime = System.currentTimeMillis();

        // v2.9.2: 记录治理 - 序列化转换后的请求体用于调用历史捕获
        String capturedRequestBody = null;
        RecordLevel recordLevel = resolveRecordLevel();
        if (recordLevel != RecordLevel.METADATA_ONLY) {
            capturedRequestBody = serializeAndTruncate(transformedRequest);
        }

        logger.debug("发送请求到下游服务: instance={}, path={}, auth={}",
                instanceName, path, authorization != null ? "***" : "null");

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

        // 2. 构建请求 - 不在这里设置 Authorization，统一由实例 headers 处理
        WebClient.RequestBodySpec requestSpec = client.post()
                .uri(targetUri);

        // 3. 配置请求头
        if (multipartHandler != null) {
            requestSpec = multipartHandler.configureRequestHeaders(requestSpec, request, selectedInstance);
        } else {
            // 对于普通JSON请求，设置Content-Type
            requestSpec = requestSpec.contentType(MediaType.APPLICATION_JSON);

            // 优先使用实例自定义headers中的Authorization，如果没有则使用参数传入的authorization
            boolean hasInstanceAuth = false;
            if (selectedInstance != null && selectedInstance.getHeaders() != null) {
                for (Map.Entry<String, String> header : selectedInstance.getHeaders().entrySet()) {
                    requestSpec = requestSpec.header(header.getKey(), header.getValue());
                    logger.debug("应用实例自定义请求头: {} = {}", header.getKey(), "***");
                    if ("Authorization".equalsIgnoreCase(header.getKey())) {
                        hasInstanceAuth = true;
                    }
                }
            }

            // 如果实例没有自定义Authorization，且参数提供了authorization，则使用参数值
            if (!hasInstanceAuth && authorization != null && !authorization.isEmpty()) {
                requestSpec = requestSpec.header("Authorization", authorization);
                logger.debug("使用参数Authorization头");
            }

            // 应用适配器特有的额外请求头
            if (additionalHeaders != null && !additionalHeaders.isEmpty()) {
                for (Map.Entry<String, String> header : additionalHeaders.entrySet()) {
                    requestSpec = requestSpec.header(header.getKey(), header.getValue());
                    logger.debug("应用适配器额外请求头: {} = {}", header.getKey(), "***");
                }
            }
        }

        // 4. 根据响应类型处理
        // v3.1 PR-2: 失败/取消时回滚配额预留（成功路径由 token 落库点结算，凭据保证恰一次）
        Mono<? extends ResponseEntity<?>> result;
        // 记录发生在更下游的回调/线程上，ThreadLocal 会丢；在入口线程先取出来带下去
        final String callTraceId = traceIdOf(httpRequest);
        if (responseType == byte[].class) {
            result = processBinaryResponse(requestSpec, transformedRequest, path,
                    instanceName, adapterType, serviceType, requestStartTime, multipartHandler,
                    selectedInstance, requestedModel, callTraceId);
        } else {
            result = processJsonResponse(requestSpec, transformedRequest, instanceName,
                    adapterType, serviceType, requestStartTime, path, transformResponseFn, multipartHandler,
                    capturedKeyId, responseCacheKey, requestedModel, capturedRequestBody, selectedInstance,
                    quotaReservation, isNativeResponse(httpRequest), callTraceId, ruleSkipsCache,
                    semanticWriteScope, semanticRequestText);
        }
        // #719：失败结算交给 BaseAdapter 在「确定不再重试」时统一执行；这里只在取消时立刻回滚
        // （取消不会重试，且不结算会让预留一直挂着）。
        // issue #1387：取消时的已交付产出恒为 0（响应尚未开始写回），按「产出为 0 整笔撤销」的
        // 统一口径回滚，不改为流式那样的 settlePartial —— 流式取消时可能已有内容流出客户端，
        // 而非流式取消时拿不到任何用量信息，整笔冲正是唯一可确定的做法（有意不对称）。
        final Mono<? extends ResponseEntity<?>> guarded = result
                .doOnCancel(() -> QuotaReservation.settleFailure(quotaReservation));

        return applyTotalTimeout(guarded);
    }

    /**
     * 给非流式响应套上单次上游调用的总时长上限（#1260）。
     *
     * <p>包私有是为了让单测能直接验证超时语义，不必拉起整条 {@code WebClient} 链：
     * 传入 {@code Mono.never()} 并令 {@code totalTimeoutSeconds} 为 1 秒，
     * 即可断言它在 1 秒后以 {@code TimeoutException} 终止。</p>
     *
     * @param response 已带上配额失败结算的上游响应
     * @return 套了总时长上限的响应；{@code totalTimeoutSeconds <= 0} 时原样返回
     */
    Mono<? extends ResponseEntity<?>> applyTotalTimeout(final Mono<? extends ResponseEntity<?>> response) {
        if (totalTimeoutSeconds > 0L) {
            return response.timeout(Duration.ofSeconds(totalTimeoutSeconds));
        }
        return response;
    }

    /**
     * 处理二进制响应（TTS/STT 等）
     */
    private Mono<? extends ResponseEntity<?>> processBinaryResponse(
            final WebClient.RequestBodySpec requestSpec,
            final Object transformedRequest,
            final String path,
            final String instanceName,
            final String adapterType,
            final ServiceType serviceType,
            final long requestStartTime,
            final MultipartRequestHandler multipartHandler,
            final ModelInstance selectedInstance,
            final String requestedModel,
            final String callTraceId) {

        BodyInserter<?, ? super ClientHttpRequest> requestBody;
        if (multipartHandler != null) {
            requestBody = multipartHandler.createRequestBody(transformedRequest);
        } else {
            // 对于普通JSON请求，使用JSON body
            requestBody = org.springframework.web.reactive.function.BodyInserters.fromValue(transformedRequest);
        }

        return requestSpec
                .body(requestBody)
                .exchangeToMono(clientResponse -> {
                    // 处理 5xx 服务器错误
                    if (clientResponse.statusCode().is5xxServerError()) {
                        return Mono.error(new ResponseStatusException(clientResponse.statusCode()));
                    }

                    // 处理 4xx 客户端错误
                    if (clientResponse.statusCode().is4xxClientError()) {
                        handleClientError(clientResponse.statusCode(), instanceName, path);
                        return Mono.error(new ResponseStatusException(clientResponse.statusCode()));
                    }

                    // 获取响应体和响应头
                    return clientResponse.bodyToMono(byte[].class)
                            .map(body -> buildBinaryResponseEntity(clientResponse, body))
                            .switchIfEmpty(Mono.fromSupplier(() -> buildEmptyResponseEntity(clientResponse)));
                })
                .doOnSuccess(responseEntity -> {
                    if (metricsRecorder != null && responseEntity != null) {
                        long responseSize = responseEntity.getBody() != null
                                ? ((byte[]) responseEntity.getBody()).length : 0;
                        metricsRecorder.recordResponseTime(serviceType, "POST",
                                System.currentTimeMillis() - requestStartTime, "200");
                        // v2.9.2: 二进制响应记录调用历史（仅元数据，body 为二进制不捕获）
                        long duration = System.currentTimeMillis() - requestStartTime;
                        withTraceId(callTraceId, () -> metricsRecorder.recordCompleteCall(
                                adapterType, InstanceKeys.label(selectedInstance), duration, true,
                                null, requestedModel, serviceType, selectedInstance));
                    }
                })
                .doOnError(throwable -> {
                    if (metricsRecorder != null) {
                        metricsRecorder.recordError(adapterType, InstanceKeys.label(selectedInstance),
                                throwable.getClass().getSimpleName(), throwable,
                                System.currentTimeMillis() - requestStartTime, serviceType);
                    }
                });
    }

    /**
     * 处理 JSON 响应（v2.9.2: 支持请求/响应体捕获）
     */
    /**
     * issue #1285: 本次请求是否被 handler 标记为「跳过缓存写入」。
     *
     * <p>规则命中「改变响应目标维度」（TARGET_*、LB_STRATEGY）时，响应会来自被重写后的目标，
     * 而缓存键不含目标维度——把它写进缓存会让之后未触发规则的同类请求读到错目标的响应，
     * 因此写侧必须与读侧一起跳过。</p>
     */
    static boolean skipsCacheWrite(final ServerHttpRequest request) {
        return request != null && Boolean.TRUE.equals(
                request.getAttributes().get(ServiceRequestHandler.RULE_SKIPS_CACHE_ATTRIBUTE));
    }

    private Mono<? extends ResponseEntity<?>> processJsonResponse(
            final WebClient.RequestBodySpec requestSpec,
            final Object transformedRequest,
            final String instanceName,
            final String adapterType,
            final ServiceType serviceType,
            final long requestStartTime,
            final String path,
            final Function<Object, Object> transformResponseFn,
            final MultipartRequestHandler multipartHandler,
            final String capturedKeyId,
            final String responseCacheKey,
            final String requestedModel,
            final String capturedRequestBody,
            final ModelInstance selectedInstance,
            final QuotaReservation quotaReservation,
            final boolean nativeResponse,
            final String callTraceId,
            final boolean ruleSkipsCache,
            final String semanticWriteScope,
            final String semanticRequestText) {
        final String piiScopeId = java.util.UUID.randomUUID().toString();

        // 支持multipart请求（如STT）；可逆脱敏（#987）的 tokenizeNow 内部有同步 JPA 写。
        // issue #1347：请求体构建（含 tokenizeNow 写 vault）挪到 boundedElastic 上执行，
        // 不让同步数据库调用落在 Netty 事件循环线程上；fail-closed（#1289）语义不变 ——
        // 脱敏失败（默认 fail-on-error=true）时抛 SanitizationException、以错误信号拒绝本次请求，
        // 绝不把未脱敏的明文发给上游。
        final Mono<BodyInserter<?, ? super ClientHttpRequest>> requestBodyMono = Mono.defer(() ->
                Mono.<BodyInserter<?, ? super ClientHttpRequest>>fromCallable(() -> {
                    if (multipartHandler != null && multipartHandler.isMultipartRequest(transformedRequest)) {
                        logger.debug("使用multipart请求体处理STT请求");
                        return multipartHandler.createRequestBody(transformedRequest);
                    }
                    Object outboundBody = transformedRequest;
                    if (reversiblePiiService != null && reversiblePiiService.enabled()) {
                        try {
                            final String piiJson = objectMapper.writeValueAsString(transformedRequest);
                            final String piiTokenized = reversiblePiiService.tokenizeNow(piiScopeId, piiJson);
                            if (piiTokenized != null) {
                                outboundBody = piiTokenized;
                            }
                        } catch (RuntimeException e) {
                            if (reversiblePiiService.failOnError()) {
                                // #1289 fail-closed：脱敏是安全边界 —— 失败即拒绝本次请求，
                                // 绝不把未脱敏的明文发给上游。错误体由中央处理器渲染为固定文案，
                                // 不含异常细节与 PII（见 ReactiveGlobalExceptionHandler 的脱敏分支）。
                                logger.error("可逆脱敏失败，拒绝本次请求（fail-closed，不向下游转发明文）", e);
                                throw new org.unreal.modelrouter.common.exception.SanitizationException(
                                        "数据脱敏不可用，请求被拒绝", e,
                                        org.unreal.modelrouter.common.constants.ErrorCode.SANITIZATION_FAILED.code());
                            }
                            logger.warn("可逆脱敏失败，按原文转发（jairouter.pii.reversible.fail-on-error=false）: {}",
                                    e.getMessage());
                        }
                    }
                    return org.springframework.web.reactive.function.BodyInserters.fromValue(outboundBody);
                }).subscribeOn(Schedulers.boundedElastic()));

        return requestBodyMono.flatMap(requestBody -> requestSpec
                .body(requestBody)
                .retrieve()
                .onStatus(HttpStatusCode::is5xxServerError, clientResponse -> {
                    logger.error("下游服务5xx错误: instance={}, path={}, status={}",
                            instanceName, path, clientResponse.statusCode());
                    // #717：读回下游错误体（此前直接丢弃，客户端只剩状态行）
                    return toDownstreamError(clientResponse, "下游服务暂时不可用，请稍后重试");
                })
                .onStatus(HttpStatusCode::is4xxClientError, clientResponse -> {
                    return handle4xxError(clientResponse, instanceName, path);
                })
                .toEntity(String.class)
                // issue #1347：detokenizeNow（查 vault）是同步 JPA 调用，整个回包处理块
                // （含还原）挪到 boundedElastic 上执行，不让同步数据库调用落在事件循环线程上。
                .flatMap(responseEntity -> Mono.defer(() -> Mono.<ResponseEntity<?>>fromCallable(() -> {
                    if (!responseEntity.getStatusCode().is2xxSuccessful()) {
                        // #1303: 错误消息（会进 ERROR 日志、也会回给调用方）不得携带响应体原文，
                        // 上游错误页/纯文本里可能有 PII —— 只给长度与摘要。
                        throw new ResponseStatusException(
                                responseEntity.getStatusCode(), "下游服务异常: "
                                + ResponseBodyLogSummary.summarizeForLog(responseEntity.getBody()));
                    }

                    try {
                        String bodyStr = responseEntity.getBody();
                        // issue #1287: 响应是否携带可逆脱敏内容（detokenize 前有占位符，或还原后仍残留）。
                        // 命中即整条响应不写任何缓存层：写占位符形态回放会漏出 [PII_n]，
                        // 写还原后的明文则是 PII 直存（此前缓存存的正是 detokenize 之后的文本）。
                        boolean piiSensitiveContent = false;
                        // 可逆脱敏（#987）：回包时把占位符还原成原值；被改写过的占位符原样返回
                        if (bodyStr != null && reversiblePiiService != null && reversiblePiiService.enabled()) {
                            final int piiBefore = reversiblePiiService.countPlaceholders(bodyStr);
                            final String piiRestored = reversiblePiiService.detokenizeNow(piiScopeId, bodyStr);
                            if (piiRestored != null) {
                                final int piiRemaining = reversiblePiiService.countPlaceholders(piiRestored);
                                if (piiAuditService != null) {
                                    final int piiRestoredCount = piiBefore - piiRemaining;
                                    piiAuditService.record(piiScopeId, capturedKeyId, path,
                                            Math.max(0, piiRestoredCount));
                                }
                                piiSensitiveContent = piiBefore > 0 || piiRemaining > 0;
                                bodyStr = piiRestored;
                            } else {
                                piiSensitiveContent = piiBefore > 0;
                            }
                        }
                        Object downstreamData;

                        // v2.9.2: 记录治理 - 捕获原始下游响应体（在转换前）
                        String capturedResponseBody = null;
                        RecordLevel level = resolveRecordLevel();
                        if (level != RecordLevel.METADATA_ONLY && bodyStr != null && !bodyStr.isEmpty()) {
                            capturedResponseBody = truncate(bodyStr);
                        }

                        if (bodyStr == null || bodyStr.isEmpty()) {
                            downstreamData = null;
                            // #1276: 上游 200 + 空 body 也要结算预留（0 用量按 0 冲正），
                            // 否则预留（请求数 +1 + 预估 token）会永久占用配额直到窗口滚动。
                            QuotaReservation.settleSuccess(quotaReservation, 0L);
                        } else {
                            downstreamData = objectMapper.readValue(bodyStr, Object.class);

                            // 提取并记录 token 使用量（v3.1 PR-2: 同时完成配额结算）
                            // #712：带上请求体，缺少 usage 时按文本估算 prompt
                            // V5a：估算始终使用未脱敏请求，与记录级别和捕获副本解耦
                            tokenUsageExtractor.extractAndRecordTokenUsage(bodyStr,
                                    serializeRawForEstimation(transformedRequest),
                                    serviceType != null ? serviceType.name() : null,
                                    adapterType, instanceName, capturedKeyId, quotaReservation);
                        }

                        // 响应转换
                        Object transformedData = transformResponseFn.apply(downstreamData);
                        // v2.8.9: 池路由后,响应 model 回显实际实例模型名
                        tokenUsageExtractor.rewriteModelField(transformedData, requestedModel, instanceName);

                        // v2.9.9: 响应缓存写 — 仅 2xx 成功分支到达此处(非2xx 已先行短路)；
                        // 流式/非确定性/未启用请求键为空，此处不写
                        // issue #1285: 规则命中「改变响应目标维度」时整体跳过写入，避免串目标污染缓存
                        // issue #1287: 含可逆脱敏内容的响应不写缓存（fail-safe，精确缓存与语义缓存都跳过）
                        if (!ruleSkipsCache && !piiSensitiveContent) {
                            cacheSuccessfulResponse(responseCacheKey, transformedData,
                                    semanticWriteScope, semanticRequestText, downstreamData);
                        } else if (piiSensitiveContent) {
                            logger.warn("响应携带可逆脱敏占位符（或还原不完整），跳过写缓存（精确缓存与语义缓存）: key={}",
                                    responseCacheKey);
                        }

                        // v2.9.2: 记录治理 - 异步记录含请求/响应体的调用历史
                        if (metricsRecorder != null) {
                            final String historyRequestBody = capturedRequestBody;
                            final String historyResponseBody = capturedResponseBody;
                            withTraceId(callTraceId, () -> metricsRecorder.recordCompleteCall(
                                    adapterType, InstanceKeys.label(selectedInstance),
                                    System.currentTimeMillis() - requestStartTime,
                                    true, null, requestedModel, serviceType, selectedInstance,
                                    historyRequestBody, historyResponseBody));
                        }

                        // v3.1: OpenAI 原生面（/v1）——不包 RouterResponse，直接回下游原生 JSON
                        if (nativeResponse) {
                            return ResponseEntity.status(responseEntity.getStatusCode())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .body(nativeJson(transformedData, downstreamData));
                        }

                        // 包装 RouterResponse（控制台面 /api/v1）
                        RouterResponse<Object> finalResponse = RouterResponse.success(transformedData, "请求成功");

                        return ResponseEntity.status(responseEntity.getStatusCode())
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(finalResponse);

                    } catch (JacksonException e) {
                        // #725: 只记长度与摘要 —— 响应体含用户 prompt/补全内容，ERROR 日志会随采集外流
                        logUnparseableResponseBody(responseEntity.getBody(), e);
                        // #1435: 上游 200 + 非 JSON 正文（WAF 拦截页 / 网关错误页）是「响应格式错误」
                        // 而不是实例故障 —— 抛独立异常：502 语义、最多换实例重试 1 次、不计入熔断。
                        // message 只写描述，不带响应体内容（#1352）。
                        throw new UpstreamResponseFormatException("无法解析下游服务响应", e);
                    }
                }).subscribeOn(Schedulers.boundedElastic())))
                .doOnSuccess(responseEntity -> {
                    if (metricsRecorder != null && responseEntity != null) {
                        String bodyStr = responseEntity.getBody() != null
                                ? responseEntity.getBody().toString() : "";
                        metricsRecorder.recordRequestSize(serviceType,
                                transformedRequest.toString().getBytes().length, bodyStr.getBytes().length);
                        metricsRecorder.recordResponseTime(serviceType, "POST",
                                System.currentTimeMillis() - requestStartTime,
                                responseEntity.getStatusCode().toString());
                    }
                })
                .doOnError(throwable -> {
                    if (metricsRecorder != null) {
                        metricsRecorder.recordError(adapterType, InstanceKeys.label(selectedInstance),
                                throwable.getClass().getSimpleName(), throwable,
                                System.currentTimeMillis() - requestStartTime, serviceType);
                    }
                }));
    }

    /**
     * v2.9.9: 从请求属性提取响应缓存键.
     *
     * @param httpRequest HTTP 请求（可能为 null）
     * @return 缓存键；无键或属性为空返回 null
     */
    /**
     * v3.1: 是否 OpenAI 原生响应（由 {@code /v1} 原生控制器在 exchange 上标记）.
     *
     * @param httpRequest 当前请求（与 exchange 共享 attribute map）
     * @return 标记为 {@link Boolean#TRUE} 时返回 true
     */
    private boolean isNativeResponse(final ServerHttpRequest httpRequest) {
        final Object flag = httpRequest.getAttributes().get(ServiceRequestHandler.NATIVE_RESPONSE_ATTRIBUTE);
        return Boolean.TRUE.equals(flag);
    }

    /**
     * v3.1: 生成 OpenAI 原生响应体 JSON.
     *
     * <p>变换结果已是合法 JSON 文本时原样返回；若为 {@code Map.toString()} 形式（部分适配器默认
     * 变换的行为）或结构化对象，则回退到解析后的下游对象并以 ObjectMapper 序列化，保证输出为
     * 合法 JSON 对象（OpenAI SDK 可直接解析）。</p>
     *
     * @param transformed 响应变换结果
     * @param downstream  下游原始解析对象
     * @return 原生 JSON 文本
     */
    private String nativeJson(final Object transformed, final Object downstream) {
        if (transformed instanceof String text) {
            try {
                objectMapper.readTree(text);
                return text;
            } catch (Exception ignored) {
                logger.debug("原生响应: 变换结果非合法 JSON, 回退结构化下游对象");
            }
        }
        final Object source = (transformed instanceof String || transformed == null) ? downstream : transformed;
        try {
            return objectMapper.writeValueAsString(source);
        } catch (JacksonException e) {
            logger.warn("原生响应序列化失败, 回退字符串输出: {}", e.getMessage());
            return String.valueOf(source);
        }
    }

    /**
     * #725: 下游响应体解析失败时的日志出口 —— 只记长度与 SHA-256 摘要，正文一律不落日志.
     *
     * <p>响应体含用户 prompt / 模型补全内容（可能还有 PII），ERROR 级日志会随日志采集长期外流。
     * 摘要足以与调用历史或服务端保全的原始响应做对齐，排障不再需要正文。</p>
     *
     * @param body  下游响应体（可能为 {@code null}）
     * @param cause 解析异常（作为 throwable 打栈，保留排障所需的异常类型与行号）
     */
    static void logUnparseableResponseBody(final Object body, final Throwable cause) {
        logger.error("无法解析下游服务的响应体（正文不入日志，#725）: {}",
                summarizeBodyForLog(body), cause);
    }

    /**
     * 把响应体压成可安全落日志的摘要：字符数/字节数 + SHA-256 前缀.
     *
     * @param body 响应体（可能为 {@code null}）
     * @return 形如 {@code 42 chars/48 bytes sha256=1f3c9a...} 的摘要；{@code null} 体返回 {@code "null"}
     */
    static String summarizeBodyForLog(final Object body) {
        // #1303: 口径抽到公共出口 ResponseBodyLogSummary（同一摘要格式），此处保留签名供 #725 既有测试调用
        return ResponseBodyLogSummary.summarizeForLog(body);
    }

    /**
     * 计算写侧语义缓存作用域（#1574 / #1576）.
     *
     * <p>读侧在 {@code ResponseCacheResolver.prepareKey} 里把租户/公共作用域写进请求 attribute，
     * 写侧必须与之同源，否则 L2 的 user 段恒为空、L3 公共池永远只有流式请求能写入。
     * 属性缺失时回落到租户作用域，保持单副本行为不变。</p>
     *
     * @param httpRequest HTTP 请求（属性来源）
     * @param capturedKeyId 调用主体标识
     * @param requestedModel 请求模型名
     * @return 语义缓存写入作用域
     */
    static String resolveSemanticWriteScope(final ServerHttpRequest httpRequest,
                                                    final String capturedKeyId,
                                                    final String requestedModel) {
        final Object publicScope = httpRequest.getAttributes()
                .get(ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE);
        if (publicScope instanceof String publicScopeValue && !publicScopeValue.isBlank()) {
            return publicScopeValue;
        }
        final Object tenantScope = httpRequest.getAttributes()
                .get(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE);
        if (tenantScope instanceof String tenantScopeValue && !tenantScopeValue.isBlank()) {
            return tenantScopeValue;
        }
        return SemanticCacheScope.tenant(capturedKeyId, null, requestedModel);
    }

    /**
     * 解析写侧语义缓存使用的原始请求文本（#2028）。
     *
     * <p>优先使用读侧 {@code ResponseCacheResolver.rememberSemanticText} 写入的
     * {@link ServiceRequestHandler#SEMANTIC_TEXT_ATTRIBUTE}；该属性缺失时回落到
     * 原始请求对象序列化。这里刻意不复用 {@code capturedRequestBody}：后者仅在调用历史
     * 记录级别非 METADATA_ONLY 时生成，并受 maxContentLength 截断及适配器请求改写影响。</p>
     *
     * @param httpRequest HTTP 请求（语义文本属性来源）
     * @param originalRequest 适配器转换前的原始请求对象
     * @return 语义缓存使用的原始请求文本；语义缓存未启用或无法序列化时为 {@code null}
     */
    private String resolveSemanticCacheText(final ServerHttpRequest httpRequest,
                                            final Object originalRequest) {
        if (semanticCacheService == null || !semanticCacheService.isEnabled()) {
            return null;
        }
        if (VisionPayloadRedactor.isVisionRequest(originalRequest)) {
            // 含图请求不得进入语义缓存：即使属性上残留旧语义文本也忽略。
            return null;
        }
        if (httpRequest != null) {
            final Object text = httpRequest.getAttributes().get(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE);
            if (text instanceof String rawText && !rawText.isBlank()) {
                return rawText;
            }
        }
        if (originalRequest == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(originalRequest);
        } catch (JacksonException e) {
            logger.debug("序列化语义缓存原始请求失败: {}", e.getMessage());
            return null;
        }
    }

    private String extractResponseCacheKey(final ServerHttpRequest httpRequest) {        if (httpRequest == null) {
            return null;
        }
        Object cacheKey = httpRequest.getAttributes().get(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE);
        if (cacheKey instanceof String key && !key.isBlank()) {
            return key;
        }
        return null;
    }

    /**
     * v2.9.9: 写入响应缓存.
     *
     * <p>仅在 2xx 成功路径（processJsonResponse 内、非 2xx 已先行短路）调用；
     * 键为空（流式/非确定性/缓存未启用，由 handler 侧判定）或数据为 null 时不写。
     *
     * @param cacheKey 缓存键
     * @param transformedData 下游转换后的 data（缓存命中时原样返回的内容）
     */
    void cacheSuccessfulResponse(final String cacheKey, final Object transformedData) {
        cacheSuccessfulResponse(cacheKey, transformedData, null, null);
    }

    /**
     * 写入响应缓存，并在语义缓存启用时同步写入一条近似命中记录.
     *
     * @param cacheKey        精确缓存键（null 表示本次请求不写精确缓存）
     * @param transformedData 下游转换后的 data
     * @param tenantScope     语义缓存租户 scope，可为 {@code null}
     * @param semanticText    语义比对文本（请求体），可为 {@code null}
     */
    void cacheSuccessfulResponse(final String cacheKey,
                                 final Object transformedData,
                                 final String tenantScope,
                                 final String semanticText) {
        cacheSuccessfulResponse(cacheKey, transformedData, tenantScope, semanticText, null);
    }

    /**
     * 写入响应缓存，并将变换结果归一为可安全回放的 JSON 值.
     *
     * <p>个别响应变换器会把结构化响应误转为 {@code Map.toString()} 文本；该形态既不是合法 JSON，
     * 也不应进入精确或语义缓存。此时与原生出口同口径，回退为解析后的下游结构化对象。</p>
     *
     * @param cacheKey        精确缓存键（null 表示本次请求不写精确缓存）
     * @param transformedData 下游转换后的 data
     * @param tenantScope     语义缓存租户 scope，可为 {@code null}
     * @param semanticText    语义比对文本（请求体），可为 {@code null}
     * @param downstreamFallback 下游解析后的结构化对象，变换文本非法时用于回退
     */
    void cacheSuccessfulResponse(final String cacheKey,
                                 final Object transformedData,
                                 final String tenantScope,
                                 final String semanticText,
                                 final Object downstreamFallback) {
        final Object cacheValue = normalizeCacheValue(transformedData, downstreamFallback);
        if (cacheValue == null) {
            return;
        }
        // issue #1287: 精确缓存与语义缓存同口径 —— 疑似含个人信息的响应不进缓存层
        // （模型自己生成或复述的身份信息也会随缓存条目跨请求复用）。此前只有语义缓存有
        // 这道判定，精确缓存照存明文，等于缓存层成为 PII 明文存储库。
        final boolean sensitivePayload = isSensitivePayload(cacheValue);
        if (sensitivePayload) {
            logger.debug("响应疑似含个人信息, 放弃本次精确缓存写入: key={}", cacheKey);
        }
        if (!sensitivePayload && cacheKey != null && responseCacheService != null) {
            responseCacheService.store(cacheKey, cacheValue);
        }
        if (tenantScope == null || tenantScope.isBlank() || semanticText == null || semanticText.isBlank()
                || semanticCacheService == null || !semanticCacheService.isEnabled()) {
            return;
        }
        if (sensitivePayload) {
            logger.debug("响应疑似含个人信息, 放弃本次语义缓存写入: scope={}", tenantScope);
            semanticCacheService.countRejectedForPii();
            return;
        }
        // issue #1056：语义缓存的后端可能走 Redis，put 内部会阻塞等待 I/O，
        // 而本方法在响应转换链上（reactor-http-nio 事件循环线程）执行 ⇒ 交给 boundedElastic。
        // 失败只记日志：语义缓存是旁路能力，写失败不应影响已经成功的响应
        // （对照 StreamingRequestProcessor 对同一能力的处理）。
        Mono.fromRunnable(() -> semanticCacheService.put(tenantScope, semanticText, cacheValue))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(ignored -> { },
                        error -> logger.warn("语义缓存写入失败: scope={}, error={}", tenantScope, error.getMessage()));
    }

    /**
     * 将待缓存响应归一化为合法 JSON 文本或结构化对象；非法文本回退到解析后的下游对象.
     *
     * @param transformedData    响应变换器输出
     * @param downstreamFallback 下游解析后的结构化对象
     * @return 可安全写入缓存的响应值；无法安全缓存时返回 {@code null}
     */
    private Object normalizeCacheValue(final Object transformedData, final Object downstreamFallback) {
        if (!(transformedData instanceof String text)) {
            return transformedData;
        }
        if (!text.isBlank()) {
            try {
                objectMapper.readTree(text);
                return text;
            } catch (JacksonException ignored) {
                // 非法 JSON 文本会污染缓存，下面回退到结构化下游对象。
            }
        }
        logger.warn("响应变换结果不是合法 JSON，不写入该文本，回退为结构化下游对象");
        return downstreamFallback;
    }

    /**
     * 处理 4xx 错误。
     *
     * <p>issue #1387 口径（与 5xx 一致）：错误响应体不是模型产出，网关没有交付任何 token 给客户端，
     * 因此这里不做 token 记账（不同于流式中断路径对「已流出内容」的记账 —— 那是真实交付的产出）。
     * 「上游 5xx 可能已消耗资源」不由网关记账：非流式拿不到 usage，按上游成本记账不可实现；
     * 口径统一为「按已交付产出记账」，两侧都可实现且对客户端公平（只为拿到的价值付费）。
     * 配额结算在 {@code BaseAdapter#settleOnFinalGiveUp} 整笔回滚（产出为 0）。</p>
     */
    private Mono<Throwable> handle4xxError(final ClientResponse clientResponse,
                                            final String instanceName,
                                            final String path) {
        final HttpStatusCode statusCode = clientResponse.statusCode();
        final String fallbackMessage;
        if (statusCode.value() == 401) {
            logger.error("下游服务认证失败 (401): instance={}, path={}", instanceName, path);
            fallbackMessage = "下游服务认证失败，请检查下游服务的认证配置";
        } else if (statusCode.value() == 400) {
            logger.error("下游服务请求错误 (400): instance={}, path={}", instanceName, path);
            fallbackMessage = "下游服务请求参数错误，请检查请求内容";
        } else if (statusCode.value() == 503) {
            logger.error("下游服务不可用 (503): instance={}, path={}", instanceName, path);
            fallbackMessage = "下游服务暂时不可用，请稍后重试";
        } else {
            logger.error("下游服务4xx错误: instance={}, path={}, status={}",
                    instanceName, path, statusCode);
            fallbackMessage = "下游服务返回 " + statusCode.value();
        }
        // #717：下游错误体里的 message/code 与 Retry-After 一并透出（此前 4xx 只留状态行）
        return toDownstreamError(clientResponse, fallbackMessage).map(Throwable.class::cast);
    }

    /**
     * #717：读回下游错误体，构造带上游语义的异常。
     *
     * <p>5xx 与 4xx 共用：读 {@code bodyToMono(String.class)}（读失败按空体处理，绝不让读体异常
     * 覆盖掉原始状态码），再把 {@code error.message}/{@code error.code} 与 {@code Retry-After}
     * 挂到 {@link DownstreamServiceException} 上，由全局异常处理器透出给调用方。</p>
     *
     * @param clientResponse 下游响应
     * @param fallbackMessage 下游错误体不可读时的兜底文案
     * @return 承载状态码、上游错误码与退避秒数的异常
     */
    static Mono<DownstreamServiceException> toDownstreamError(final ClientResponse clientResponse,
                                                              final String fallbackMessage) {
        final HttpStatusCode rawStatus = clientResponse.statusCode();
        final HttpStatus status = HttpStatus.resolve(rawStatus.value()) != null
                ? HttpStatus.valueOf(rawStatus.value())
                : HttpStatus.INTERNAL_SERVER_ERROR;
        final org.springframework.http.HttpHeaders headers = clientResponse.headers().asHttpHeaders();
        return clientResponse.bodyToMono(String.class)
                .onErrorReturn("")
                .defaultIfEmpty("")
                .map(body -> {
                    final String parsed = DownstreamErrorParser.extractMessage(body, rawStatus);
                    final String message = parsed != null ? "下游服务错误: " + parsed : fallbackMessage;
                    logger.debug("下游错误体解析: {}", DownstreamErrorParser.describe(rawStatus, parsed));
                    return new DownstreamServiceException(message, status,
                            DownstreamErrorParser.extractCode(body, rawStatus),
                            DownstreamErrorParser.retryAfterSeconds(headers));
                });
    }

    /**
     * 处理客户端错误（记录日志）
     */
    private void handleClientError(final HttpStatusCode statusCode,
                                    final String instanceName,
                                    final String path) {
        if (statusCode.value() == 401) {
            logger.error("下游服务认证失败 (401): instance={}, path={}", instanceName, path);
        } else if (statusCode.value() == 400) {
            logger.error("下游服务请求错误 (400): instance={}, path={}", instanceName, path);
        } else if (statusCode.value() == 503) {
            logger.error("下游服务不可用 (503): instance={}, path={}", instanceName, path);
        }
    }

    /**
     * 构建二进制响应实体
     */
    private ResponseEntity<byte[]> buildBinaryResponseEntity(final ClientResponse clientResponse, final byte[] body) {
        ResponseEntity.BodyBuilder responseBuilder = clientResponse.statusCode().is2xxSuccessful()
                ? ResponseEntity.ok()
                : ResponseEntity.status(clientResponse.statusCode());

        HttpHeaders downstreamHeaders = clientResponse.headers().asHttpHeaders();

        // 复制重要响应头
        if (downstreamHeaders.getContentType() != null) {
            responseBuilder.contentType(downstreamHeaders.getContentType());
        }
        if (downstreamHeaders.getContentLength() > 0) {
            responseBuilder.contentLength(downstreamHeaders.getContentLength());
        }

        // 复制 Content-Disposition（文件下载）
        String contentDisposition = downstreamHeaders.getFirst("Content-Disposition");
        if (contentDisposition != null) {
            responseBuilder.header("Content-Disposition", contentDisposition);
        }

        // 复制缓存相关头
        String cacheControl = downstreamHeaders.getFirst("Cache-Control");
        if (cacheControl != null) {
            responseBuilder.header("Cache-Control", cacheControl);
        }
        String etag = downstreamHeaders.getFirst("ETag");
        if (etag != null) {
            responseBuilder.header("ETag", etag);
        }
        String lastModified = downstreamHeaders.getFirst("Last-Modified");
        if (lastModified != null) {
            responseBuilder.header("Last-Modified", lastModified);
        }

        return responseBuilder.body(body);
    }

    /**
     * 构建空响应实体
     */
    private ResponseEntity<byte[]> buildEmptyResponseEntity(final ClientResponse clientResponse) {
        ResponseEntity.BodyBuilder responseBuilder = clientResponse.statusCode().is2xxSuccessful()
                ? ResponseEntity.ok()
                : ResponseEntity.status(clientResponse.statusCode());

        HttpHeaders downstreamHeaders = clientResponse.headers().asHttpHeaders();
        if (downstreamHeaders.getContentType() != null) {
            responseBuilder.contentType(downstreamHeaders.getContentType());
        }

        return responseBuilder.build();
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
        } catch (JacksonException e) {
            logger.debug("序列化请求体失败: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * V5a：供 token 用量估算读取原始请求，绝不能复用已脱敏或截断到历史长度上限的记录副本。
     * 仅作为瞬时入参传给估算器，不写入日志或调用历史。
     */
    private String serializeRawForEstimation(final Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JacksonException e) {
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
     * 判断响应是否疑似含个人信息.
     *
     * <p>探测与可逆脱敏开关无关：模型自己生成或复述的身份信息也要拦住，
     * 否则会随缓存条目跨请求复用。探测器缺失或异常时一律按敏感处理。</p>
     *
     * @param transformedData 已变换的响应体
     * @return 疑似含个人信息时返回 {@code true}
     */
    boolean isSensitivePayload(final Object transformedData) {
        if (transformedData == null) {
            return false;
        }
        if (piiDetector == null) {
            return true;
        }
        try {
            return piiDetector.containsSensitive(
                    transformedData instanceof String text ? text : objectMapper.writeValueAsString(transformedData));
        } catch (RuntimeException ex) {
            logger.debug("PII 探测失败, 按敏感处理: {}", ex.toString());
            return true;
        }
    }

    /**
     * 在指定 traceId 下执行一次同步的记录调用。
     *
     * <p>调用历史在 {@code recordCompleteCall} 内部读取 traceId；该调用可能发生在
     * boundedElastic 回调线程上，MDC 已被丢弃，因此在调用点临时补回、结束后移除。
     *
     * @param traceId 追踪 ID，空则原样执行
     * @param action  记录动作
     */
    private static void withTraceId(final String traceId, final Runnable action) {
        if (traceId == null || traceId.isEmpty()) {
            action.run();
            return;
        }
        MDC.put(RequestIdWebFilter.MDC_TRACE_ID_KEY, traceId);
        try {
            action.run();
        } finally {
            MDC.remove(RequestIdWebFilter.MDC_TRACE_ID_KEY);
        }
    }

    /**
     * 读取当前线程的追踪 ID。
     *
     * @return traceId，取不到时返回空串
     */
    private static String traceIdOf(final ServerHttpRequest request) {
        if (request != null) {
            final Object attribute = request.getAttributes().get(RequestIdWebFilter.MDC_TRACE_ID_KEY);
            if (attribute != null && !String.valueOf(attribute).isEmpty()) {
                return String.valueOf(attribute);
            }
        }
        return currentTraceId();
    }

    private static String currentTraceId() {
        final String mdc = MDC.get(RequestIdWebFilter.MDC_TRACE_ID_KEY);
        if (mdc != null && !mdc.isEmpty()) {
            return mdc;
        }
        final String ctx = TracingContextHolder.getCurrentTraceId();
        return ctx != null ? ctx : "";
    }

}
