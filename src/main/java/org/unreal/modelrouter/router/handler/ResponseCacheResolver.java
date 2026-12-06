package org.unreal.modelrouter.router.handler;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.util.IpUtils;
import org.unreal.modelrouter.router.cache.CachedStreamingResponse;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticAdmissionPolicy;
import org.unreal.modelrouter.router.cache.SemanticCacheScope;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.cache.SemanticCacheAuditService;
import org.unreal.modelrouter.router.loadbalancer.AffinityKeyResolver;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 响应缓存的读侧：缓存键生成 + 命中回放.
 *
 * <p>从 {@code ServiceRequestHandler} 抽出（issue #604 批次 C）：这一簇是「认证后准备缓存键」
 * 到「实例选择前读缓存」的完整短路路径，与处理器的主流程（配额判定、实例选择、适配器调用、
 * 指标记录）没有耦合，只需缓存门面与可选的 {@link ObjectMapper}。</p>
 *
 * <p><b>三条回放分支必须保持互斥且顺序固定</b>（改动前先读 {@code ServiceRequestHandler}
 * 缓存命中相关用例）：</p>
 * <ol>
 *   <li>{@link CachedStreamingResponse} → 同构 {@code text/event-stream} 逐块回放；</li>
 *   <li>原生面（{@code /v1/**}，见 {@link ServiceRequestHandler#NATIVE_RESPONSE_ATTRIBUTE}）
 *       → 直接返回原生 JSON，<b>不包</b> {@code RouterResponse}；序列化失败时回落第三条；</li>
 *   <li>其余（控制台面 {@code /api/**}）→ {@code RouterResponse} 200 JSON。</li>
 * </ol>
 *
 * <p>缓存门面或 {@link ObjectMapper} 未注入（{@code @Autowired(required = false)} 的空值、
 * 或直接 new 的单测）时对应能力自动退化：无门面则完全不读写缓存，无 ObjectMapper 时原生面
 * 只接受「已是 JSON 文本」的缓存值。</p>
 *
 * @author JAiRouter Team
 * @since 3.5.1
 */
final class ResponseCacheResolver {

    private static final Logger logger = LoggerFactory.getLogger(ResponseCacheResolver.class);

    /** 响应缓存门面；{@code null} 表示缓存未装配（整个读侧短路）。 */
    private final ResponseCacheService responseCacheService;

    /** 原生面 JSON 序列化器；{@code null} 表示未注入（退化为只接受文本缓存值）。 */
    /** 语义缓存（近似请求复用）；{@code null} 表示未装配，语义分支整体短路. */
    private final SemanticCacheService semanticCacheService;

    /** 命中审计，可为 null. */
    private final SemanticCacheAuditService semanticCacheAuditService;

    /** 语义缓存的 L3 准入判定；{@code null} 表示未装配（L3 一律不写）. */
    private final SemanticAdmissionPolicy admissionPolicy;

    private final ObjectMapper objectMapper;

    /**
     * 构造器.
     *
     * @param responseCacheService 响应缓存门面，可为 {@code null}
     * @param objectMapper         全局 ObjectMapper，可为 {@code null}
     */
    ResponseCacheResolver(final ResponseCacheService responseCacheService,
                           final ObjectMapper objectMapper) {
        this(responseCacheService, objectMapper, null, null, null);
    }

    /**
     * 构造器（含 L3 准入判定）.
     *
     * @param responseCacheService 响应缓存门面，可为 {@code null}
     * @param objectMapper         全局 ObjectMapper，可为 {@code null}
     * @param semanticCacheService 语义缓存，可为 {@code null}
     * @param admissionPolicy      L3 准入判定，可为 {@code null}
     */
    ResponseCacheResolver(final ResponseCacheService responseCacheService,
                           final ObjectMapper objectMapper,
                           final SemanticCacheService semanticCacheService,
                           final SemanticAdmissionPolicy admissionPolicy) {
        this(responseCacheService, objectMapper, semanticCacheService, admissionPolicy, null);
    }

    /**
     * 五参构造器（含命中审计）.
     *
     * @param responseCacheService       响应缓存门面，可为 {@code null}
     * @param objectMapper               全局 ObjectMapper，可为 {@code null}
     * @param semanticCacheService       语义缓存，可为 {@code null}
     * @param admissionPolicy            L3 准入判定，可为 {@code null}
     * @param semanticCacheAuditService  命中审计，可为 {@code null}
     */
    ResponseCacheResolver(final ResponseCacheService responseCacheService,
                           final ObjectMapper objectMapper,
                           final SemanticCacheService semanticCacheService,
                           final SemanticAdmissionPolicy admissionPolicy,
                           final SemanticCacheAuditService semanticCacheAuditService) {
        this.responseCacheService = responseCacheService;
        this.objectMapper = objectMapper;
        this.semanticCacheService = semanticCacheService;
        this.admissionPolicy = admissionPolicy;
        this.semanticCacheAuditService = semanticCacheAuditService;
    }

    /**
     * 构造器（含语义缓存）.
     *
     * @param responseCacheService 响应缓存门面，可为 {@code null}
     * @param objectMapper         全局 ObjectMapper，可为 {@code null}
     * @param semanticCacheService 语义缓存，可为 {@code null}
     */
    ResponseCacheResolver(final ResponseCacheService responseCacheService,
                           final ObjectMapper objectMapper,
                           final SemanticCacheService semanticCacheService) {
        this.responseCacheService = responseCacheService;
        this.objectMapper = objectMapper;
        this.semanticCacheService = semanticCacheService;
        this.admissionPolicy = null;
        this.semanticCacheAuditService = null;
    }

    /**
     * 生成响应缓存键并写入 httpRequest attribute（写侧 processor 复用同一个键）.
     *
     * <p>缓存未启用、请求 DTO 缺失、租户键不可得时不生成键——「没有键」即代表本次请求
     * 缓存读写全部关闭，因此写侧不需要额外的开关判断。</p>
     *
     * @param exchange    ServerWebExchange（含 Controller 放入的原始 DTO attribute）
     * @param httpRequest HTTP 请求（缓存键存放处）
     * @param callerId    调用主体标识（API Key ID 或 {@code jwt:<用户名>}）
     * @param endpoint    服务端点
     */
    void prepareKey(final ServerWebExchange exchange,
                    final ServerHttpRequest httpRequest,
                    final String callerId,
                    final ServiceEndpoint endpoint) {
        if (exchange == null || httpRequest == null) {
            return;
        }
        Object requestDto = exchange.getAttribute(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE);
        if (requestDto == null) {
            return;
        }
        // #1575：语义缓存与响应缓存是两套独立能力。此前响应缓存关闭时这里直接 return，
        // 语义比对文本与作用域属性都不会写入 ⇒ 只开语义缓存时永远零命中。
        rememberSemanticText(httpRequest, requestDto, callerId);
        if (responseCacheService == null || !responseCacheService.isEnabled()) {
            return;
        }
        // 租户键: callerId 缺省回退 clientIp（复用 AffinityKeyResolver 语义，防跨租户泄漏）
        String tenantKey = AffinityKeyResolver.resolveTenantKey(callerId, IpUtils.getClientIp(httpRequest));
        if (tenantKey == null) {
            return;
        }
        String cacheKey = responseCacheService.buildKey(tenantKey, endpoint.getServiceType(), requestDto);
        if (cacheKey != null) {
            httpRequest.getAttributes().put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, cacheKey);
        }
    }

    /**
     * 记下语义缓存的比对文本（请求 DTO 的 JSON 文本）.
     *
     * <p>只有语义缓存启用时才做序列化：默认关闭时不留额外开销。序列化失败不抛，
     * 只是让本次请求不参与语义命中。</p>
     *
     * @param httpRequest HTTP 请求（属性写入处）
     * @param requestDto 原始请求 DTO
     */
    private void rememberSemanticText(final ServerHttpRequest httpRequest,
                                      final Object requestDto,
                                      final String callerId) {
        if (semanticCacheService == null || !semanticCacheService.isEnabled() || objectMapper == null) {
            return;
        }
        try {
            final String text = objectMapper.writeValueAsString(requestDto);
            httpRequest.getAttributes().put(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE, text);

            @SuppressWarnings("unchecked")
            final Map<String, Object> body = objectMapper.readValue(text, Map.class);
            final Object model = body.get("model");
            final String modelName = model == null ? "" : String.valueOf(model);
            final Object stream = body.get("stream");
            httpRequest.getAttributes().put(ServiceRequestHandler.SEMANTIC_STREAM_ATTRIBUTE,
                    Boolean.TRUE.equals(stream));
            final Object user = body.get("user");
            final String userKey = user instanceof String value ? value : null;

            // L2 租户 = API Key + 客户端自报的 user（user 只收窄范围，不放宽）
            httpRequest.getAttributes().put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE,
                    SemanticCacheScope.tenant(callerId, userKey, modelName));

            // L3 公共池必须通过准入判定（租户白名单 + 敏感内容，见 #1464）
            if (admissionPolicy != null
                    && admissionPolicy.canEnterPublic(body, SemanticCacheService.normalize(text), callerId)) {
                httpRequest.getAttributes().put(ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE,
                        SemanticCacheScope.publicScope(modelName));
            }
        } catch (RuntimeException ex) {
            logger.debug("语义缓存比对文本序列化失败, 本次请求不参与语义命中: {}", ex.toString());
        }
    }

    /**
     * 读缓存并按值类型回放（未命中 / 不可缓存时返回 {@code null} 继续原流程）.
     *
     * @param httpRequest HTTP 请求（缓存键来源）
     * @param serviceType 服务类型
     * @param modelName   模型名称
     * @param exchange    原始交换对象（读原生面标记），可为 {@code null}
     * @return 缓存命中时的响应实体；未命中或缓存不可用时返回 {@code null}
     */
    ResponseEntity<?> readCached(final ServerHttpRequest httpRequest,
                                 final ServiceType serviceType,
                                 final String modelName,
                                 final ServerWebExchange exchange) {
        if (responseCacheService == null || httpRequest == null) {
            return null;
        }
        Object cacheKey = httpRequest.getAttributes().get(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE);
        String serviceName = serviceType != null ? serviceType.name() : "unknown";
        if (!(cacheKey instanceof String key) || key.isBlank()) {
            // #1575：精确缓存未启用（或流式请求被 skipStreaming 跳过）时，精确键为空，
            // 但语义缓存与精确缓存是两套独立开关 —— 仍按语义文本尝试命中。
            return readSemantic(httpRequest, serviceName, modelName, exchange);
        }
        Optional<Object> cached = responseCacheService.lookup(key, serviceName, modelName);
        if (cached.isEmpty()) {
            return readSemantic(httpRequest, serviceName, modelName, exchange);
        }
        logger.info("Response cache hit: service={}, model={}", serviceName, modelName);
        return replayCachedValue(cached.get(), exchange, httpRequest);
    }

    /**
     * 语义缓存读：精确键未命中时，用相似请求的结论回放.
     *
     * <p>返回 {@code null} 表示继续原流程。任何异常都按未命中处理（缓存是旁路能力）。</p>
     *
     * @param httpRequest HTTP 请求（比对文本来源）
     * @param serviceName 服务名（日志）
     * @param modelName   模型名（语义缓存按模型分桶）
     * @param exchange    原始交换对象（读原生面标记）
     * @return 命中时的响应实体；未命中返回 {@code null}
     */
    private ResponseEntity<?> readSemantic(final ServerHttpRequest httpRequest,
                                           final String serviceName,
                                           final String modelName,
                                           final ServerWebExchange exchange) {
        if (semanticCacheService == null || !semanticCacheService.isEnabled()) {
            return null;
        }
        Object text = httpRequest.getAttributes().get(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE);
        if (!(text instanceof String semanticText) || semanticText.isBlank()) {
            return null;
        }
        Optional<Object> hit = Optional.empty();
        String hitScope = null;
        final Object publicScope = httpRequest.getAttributes()
                .get(ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE);
        if (publicScope instanceof String publicKey && !publicKey.isBlank()) {
            hit = semanticCacheService.find(publicKey, semanticText);
            if (hit.isPresent()) {
                hitScope = publicKey;
            }
        }
        if (hit.isEmpty()) {
            final Object tenantScope = httpRequest.getAttributes()
                    .get(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE);
            if (tenantScope instanceof String tenantKey && !tenantKey.isBlank()) {
                hit = semanticCacheService.find(tenantKey, semanticText);
                if (hit.isPresent()) {
                    hitScope = tenantKey;
                }
            }
        }
        if (hit.isPresent() && hitScope != null && semanticCacheAuditService != null) {
            semanticCacheAuditService.record(hitScope, modelName, 0L, 1);
        }
        if (hit.isEmpty()) {
            return null;
        }
        logger.info("Semantic cache hit: service={}, model={}", serviceName, modelName);
        if (Boolean.TRUE.equals(
                httpRequest.getAttributes().get(ServiceRequestHandler.SEMANTIC_STREAM_ATTRIBUTE))) {
            final ResponseEntity<?> streamed = replaySemanticAsStream(hit.get());
            if (streamed != null) {
                return streamed;
            }
        }
        return replayCachedValue(hit.get(), exchange, httpRequest);
    }

    /**
     * 按缓存值的类型回放（精确命中与语义命中共用）.
     *
     * @param value       缓存值
     * @param exchange    原始交换对象（读原生面标记）
     * @param httpRequest HTTP 请求（读原生面标记）
     * @return 响应实体
     */
    private ResponseEntity<?> replayCachedValue(final Object value,
                                                final ServerWebExchange exchange,
                                                final ServerHttpRequest httpRequest) {
        // v2.9.10: 流式缓存值 → SSE 逐块回放
        if (value instanceof CachedStreamingResponse streamingResponse) {
            return buildStreamingCacheResponse(streamingResponse);
        }
        // v3.1 PR-4c: 原生面缓存命中 → 原生 JSON（不包 RouterResponse）
        if (isNativeResponse(exchange, httpRequest)) {
            ResponseEntity<?> nativeResponse = buildNativeCacheResponse(value);
            if (nativeResponse != null) {
                return nativeResponse;
            }
            logger.warn("原生面缓存命中但缓存值无法序列化为原生 JSON, 回退 RouterResponse 包裹体: type={}",
                    value.getClass().getName());
        }
        // v2.9.9: 非流式缓存值 → RouterResponse JSON（回归；控制台面行为不变）
        RouterResponse<Object> body = RouterResponse.success(value, "请求成功");
        return applyReplayHeaders(ResponseEntity.ok())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    /**
     * 是否原生面请求（{@code /v1/**}）：exchange 与 httpRequest 两处标记任一命中即为原生面.
     *
     * @param exchange    原始交换对象，可为 {@code null}
     * @param httpRequest HTTP 请求，可为 {@code null}
     * @return 原生面返回 {@code true}
     */
    boolean isNativeResponse(final ServerWebExchange exchange, final ServerHttpRequest httpRequest) {
        if (exchange != null
                && Boolean.TRUE.equals(exchange.getAttribute(ServiceRequestHandler.NATIVE_RESPONSE_ATTRIBUTE))) {
            return true;
        }
        return httpRequest != null
                && Boolean.TRUE.equals(httpRequest.getAttributes().get(ServiceRequestHandler.NATIVE_RESPONSE_ATTRIBUTE));
    }

    /**
     * 原生面缓存命中响应（原生 JSON 文本）.
     *
     * @param value 缓存值
     * @return 原生 JSON 响应；无法序列化时返回 {@code null}（调用方回落包裹体，不返回破损响应）
     */
    ResponseEntity<?> buildNativeCacheResponse(final Object value) {
        String json = toNativeJson(value);
        if (json == null) {
            return null;
        }
        return applyReplayHeaders(ResponseEntity.ok())
                .contentType(MediaType.APPLICATION_JSON)
                .body(json);
    }

    /**
     * 缓存值 → 原生 JSON 文本（与 {@code NonStreamingRequestProcessor#nativeJson} 同口径）.
     *
     * @param value 缓存值
     * @return JSON 文本；不可得返回 {@code null}
     */
    String toNativeJson(final Object value) {
        if (objectMapper == null) {
            return value instanceof String text ? text : null;
        }
        if (value instanceof String text) {
            try {
                objectMapper.readTree(text);
                return text;
            } catch (JacksonException e) {
                logger.debug("原生面缓存值非合法 JSON 文本, 转为 JSON 字符串: {}", e.getOriginalMessage());
            }
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            logger.warn("原生面缓存值序列化失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 流式缓存值 → {@code text/event-stream} 响应（逐块包装 {@link ServerSentEvent}）.
     *
     * @param cachedResponse 流式缓存值
     * @return SSE 响应实体
     */
    /**
     * 把语义缓存的非流式响应体包成 SSE 帧回放.
     *
     * <p>语义缓存只存非流式响应（{@code transformedData}）。客户端发的是
     * {@code stream=true} 时，若直接返回 JSON，按 SSE 解析的 SDK 会失败，
     * 所以这里补一帧 data（响应 JSON）与一帧 [DONE]。</p>
     *
     * @param value 缓存值
     * @return SSE 响应，序列化失败时返回 {@code null} 让调用方回退 JSON
     */
    ResponseEntity<?> replaySemanticAsStream(final Object value) {
        // #1448：流式响应写进语义缓存时，值是 StreamingRequestProcessor 组装的
        // CachedStreamingResponse（真实 chunk 列表 + usage 计数），必须按 chunk 回放；
        // 此前把它整体 JSON 序列化成一帧，客户端收到的是「检索记录」而不是 SSE 事件，
        // 既没有 choices 也没有正常的增量正文。
        if (value instanceof CachedStreamingResponse cachedStreaming) {
            return buildStreamingCacheResponse(cachedStreaming);
        }
        final String json;
        try {
            json = objectMapper != null
                    ? objectMapper.writeValueAsString(value)
                    : String.valueOf(value);
        } catch (RuntimeException e) {
            logger.warn("语义缓存命中但无法序列化为 SSE 帧，回退 JSON: type={}",
                    value == null ? "null" : value.getClass().getName(), e);
            return null;
        }
        return buildStreamingCacheResponse(new CachedStreamingResponse(
                List.of(json, "[DONE]"), null, null, null, null, "stop", true));
    }

    ResponseEntity<?> buildStreamingCacheResponse(final CachedStreamingResponse cachedResponse) {
        Flux<ServerSentEvent<String>> flux = Flux.fromIterable(replayChunksWithUsage(cachedResponse))
                .map(chunk -> ServerSentEvent.<String>builder().data(chunk).build());
        return applyReplayHeaders(ResponseEntity.ok())
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(flux);
    }

    /**
     * #1385：回放帧序列 —— {@code chunks} 原样回放，缓存带 usage 计数时按直连路径
     * （{@code StreamingRequestProcessor} 的 {@code buildUsageEvent} + {@code [DONE]} 之前的次序）
     * 同样规则补一帧 usage：OpenAI 语义要求 usage 帧出现在 {@code [DONE]} 之前、
     * {@code choices} 为空数组。
     *
     * <p>补帧只发生在回放响应流里，<b>不写回缓存</b>（{@link CachedStreamingResponse} 是 record，
     * 不可变；写缓存发生在新鲜响应的落缓存路径，与本方法无关）。</p>
     *
     * <p>三字段（{@code promptTokens} / {@code completionTokens} / {@code totalTokens}）全为空
     * 时说明后端从未提供 usage（缓存里存的就是「无 usage」这一事实），此时不补 ——
     * 否则缓存回放会凭空造出直连路径拿不到的计数。任一非空即补，缺失者按 0 计，
     * {@code total_tokens} 为空或 0 时回落 {@code prompt + completion}（与直连口径一致）。</p>
     *
     * @param cachedResponse 流式缓存值
     * @return 回放 data 串序列（含 {@code [DONE]}）
     */
    private List<String> replayChunksWithUsage(final CachedStreamingResponse cachedResponse) {
        final List<String> chunks = cachedResponse.chunks();
        if (chunks == null || chunks.isEmpty()) {
            return chunks == null ? List.of() : chunks;
        }
        if (cachedResponse.promptTokens() == null
                && cachedResponse.completionTokens() == null
                && cachedResponse.totalTokens() == null) {
            return chunks;
        }
        final String usageFrame = buildUsageFrame(cachedResponse);
        // 与直连同序：usage 帧在终止帧 [DONE] 之前；缓存里没有终止帧时追加到末尾
        int doneIndex = -1;
        for (int i = chunks.size() - 1; i >= 0; i--) {
            final String chunk = chunks.get(i);
            if (chunk != null && "[DONE]".equals(chunk.trim())) {
                doneIndex = i;
                break;
            }
        }
        final List<String> replay = new ArrayList<>(chunks.size() + 1);
        if (doneIndex >= 0) {
            replay.addAll(chunks.subList(0, doneIndex));
            replay.add(usageFrame);
            replay.addAll(chunks.subList(doneIndex, chunks.size()));
        } else {
            replay.addAll(chunks);
            replay.add(usageFrame);
        }
        return replay;
    }

    /**
     * #1385：构造 usage 帧（与直连路径 {@code StreamingRequestProcessor#buildUsageEvent} 同形：
     * {@code object=chat.completion.chunk}、{@code choices} 为空数组、usage 三计数）。
     *
     * @param cachedResponse 流式缓存值（三字段至少一个非 null）
     * @return usage 帧的 data 串
     */
    private String buildUsageFrame(final CachedStreamingResponse cachedResponse) {
        final long prompt = cachedResponse.promptTokens() != null ? cachedResponse.promptTokens() : 0L;
        final long completion = cachedResponse.completionTokens() != null
                ? cachedResponse.completionTokens() : 0L;
        final long total = cachedResponse.totalTokens() != null ? cachedResponse.totalTokens() : 0L;

        final Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", prompt);
        usage.put("completion_tokens", completion);
        usage.put("total_tokens", total > 0 ? total : prompt + completion);

        if (objectMapper != null) {
            final Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", "chatcmpl-usage-" + java.util.UUID.randomUUID());
            payload.put("object", "chat.completion.chunk");
            payload.put("created", System.currentTimeMillis() / 1000L);
            payload.put("model", cachedResponse.model() != null ? cachedResponse.model() : "");
            payload.put("choices", List.of());
            payload.put("usage", usage);
            try {
                return objectMapper.writeValueAsString(payload);
            } catch (RuntimeException e) {
                logger.warn("缓存回放 usage 帧序列化失败，回落手写 JSON: {}", e.getMessage());
            }
        }
        return "{\"choices\":[],\"usage\":{\"prompt_tokens\":" + prompt
                + ",\"completion_tokens\":" + completion
                + ",\"total_tokens\":" + usage.get("total_tokens") + "}}";
    }

    /**
     * 给缓存回放响应补回放语义头（issue #1287）.
     *
     * <p>三件事：① {@code X-Cache: HIT} 让客户端与观测链路区分「缓存命中」与「新鲜响应」；
     * ② {@code Vary: Accept-Encoding} 与缓存判定维度对齐，避免中间层把不同编码的响应混存；
     * ③ {@code Cache-Control: no-store}：响应须鉴权，绝不使用 {@code public}；本仓库
     * {@code CacheStore} 不暴露剩余 TTL，拿不到「剩余可缓存时长」，按最安全口径禁用
     * 中间层存储（若未来 {@code CacheStore} 暴露剩余 TTL，可升级为
     * {@code private, max-age=<剩余 TTL>}）。</p>
     *
     * @param builder 响应构造器
     * @return 补好回放头的响应构造器
     */
    private ResponseEntity.BodyBuilder applyReplayHeaders(final ResponseEntity.BodyBuilder builder) {
        return builder
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.VARY, "Accept-Encoding")
                .header("X-Cache", "HIT");
    }
}
