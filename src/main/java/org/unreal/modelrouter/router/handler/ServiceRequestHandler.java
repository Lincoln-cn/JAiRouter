/*
 * Copyright 2024 JAiRouter Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.unreal.modelrouter.router.handler;

import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import org.unreal.modelrouter.auth.security.quota.QuotaEnforcementService;
import org.unreal.modelrouter.auth.security.quota.QuotaLimitViolation;
import org.unreal.modelrouter.auth.security.quota.QuotaReservation;
import org.unreal.modelrouter.auth.security.quota.QuotaTokenEstimator;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import org.unreal.modelrouter.common.util.IpUtils;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.rejection.RejectionEventRecorder;
import org.unreal.modelrouter.monitor.rejection.RejectionReason;
import org.unreal.modelrouter.monitor.tracing.TracingConstants;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.interceptor.ControllerTracingInterceptor;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.adapter.ServiceCapability;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.cache.SemanticAdmissionPolicy;
import org.unreal.modelrouter.router.cache.SemanticCacheService;
import org.unreal.modelrouter.router.capability.Capability;
import org.unreal.modelrouter.router.capability.CapabilityInference;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.ratelimit.ConcurrentStreamLimiter;
import org.unreal.modelrouter.router.ratelimit.RateLimitContext;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.ratelimit.ServiceRateLimitHolder;
import org.unreal.modelrouter.router.ratelimit.apikey.ApiKeyMinuteRateLimitService;
import org.unreal.modelrouter.router.ratelimit.enduser.EndUserRateLimitCounter;
import org.unreal.modelrouter.router.ratelimit.enduser.EndUserRateLimitProperties;
import org.unreal.modelrouter.router.ratelimit.enduser.EndUserRateLimitService;
import org.unreal.modelrouter.router.rule.RuleDecision;
import org.unreal.modelrouter.router.rule.RuleDecisionHolder;
import org.unreal.modelrouter.router.loadbalancer.AffinityContextHolder;
import org.unreal.modelrouter.router.loadbalancer.SelectedInstanceHolder;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 通用服务请求处理器.
 *
 * <p>封装所有服务端点的通用处理逻辑，包括：
 * <ul>
 *   <li>服务健康状态检查</li>
 *   <li>实例选择与负载均衡</li>
 *   <li>适配器获取与调用</li>
 *   <li>追踪信息记录</li>
 *   <li>指标收集</li>
 * </ul>
 *
 * @author JAiRouter Team
 * @since 2.10.0
 */
@Component
public class ServiceRequestHandler {

    private static final Logger logger = LoggerFactory.getLogger(ServiceRequestHandler.class);

    /**
     * ServerWebExchange attribute key for storing the authenticated API Key ID.
     */
    public static final String API_KEY_ID_ATTRIBUTE = "API_KEY_ID";

    /**
     * issue #77: 请求属性 key —— 解析后的调用主体标识.
     *
     * <p>API Key 调用 = {@code keyId}；控制台 JWT 登录态 = {@code jwt:<用户名>}。仅供粘性路由键
     * 与响应缓存租户键使用（避免控制台用户间共用缓存租户）。</p>
     *
     * <p>JWT 身份<b>不</b>写入 {@link #API_KEY_ID_ATTRIBUTE}：该属性会被用量归因链路
     * （{@code TokenUsageExtractor} / {@code StreamingRequestProcessor}）当作 API Key ID
     * 读取，而 JWT 用户名在 API Key 存储中不存在，会产生无意义的 WARN 与错误归属。</p>
     */
    public static final String CALLER_ID_ATTRIBUTE = "JAIR_CALLER_ID";

    /**
     * issue #77: JWT 调用主体标识前缀（与 API Key ID 的键空间隔离）。
     */
    private static final String JWT_CALLER_ID_PREFIX = "jwt:";

    /**
     * issue #77: 控制台 AI 面准入权限码.
     *
     * <p>与 URL 层 RBAC 对 {@code /api/**} 的门槛同源（{@code PermissionRuleRegistry} 的
     * {@code ai:playground:use}）。控制台登录态不再要求 {@code ROLE_<SERVICE>}，否则非 ADMIN
     * 角色（持有该权限码但无服务角色）使用 Playground 会被判 403。</p>
     */
    private static final String AI_PLAYGROUND_PERMISSION = "ai:playground:use";

    /**
     * ADMIN 角色 authority（JwtAuthentication/ApiKeyAuthentication 均以 {@code ROLE_} 前缀写入）。
     */
    private static final String ROLE_ADMIN_AUTHORITY = "ROLE_ADMIN";

    /**
     * v2.9.9: ServerWebExchange attribute key for storing the original request DTO.
     * Controller 在调用 handleRequest 前放入，handler 认证后读取以构建缓存键。
     */
    public static final String REQUEST_DTO_ATTRIBUTE = "JAIR_REQUEST_DTO";

    /**
     * v3.11 A3: 由网关一次性推断出的本次请求能力需求，随请求属性跨线程带到适配器重选.
     *
     * <p>重试/故障重选发生在 handler 清理 ThreadLocal 之后，且重试线程不一定能重读请求体；
     * 适配器从 {@code RoutingContext} 快照回放该集合，而不是再次解析请求。</p>
     */
    public static final String REQUIRED_CAPABILITIES_ATTRIBUTE = "JAIR_REQUIRED_CAPABILITIES";

    /**
     * v2.9.9: ServerHttpRequest attribute key for storing the response cache key.
     * handler 认证后生成并放入，processor 写缓存前读取（仿 API_KEY_ID_ATTRIBUTE 传递先例）。
     */
    public static final String CACHE_KEY_ATTRIBUTE = "JAIR_RESPONSE_CACHE_KEY";

    /**
     * 语义缓存的比对文本（请求 DTO 的 JSON），由缓存读侧在生成精确键时一并写入.
     * 
     * <p>写侧（响应生成后）用它把结果放进语义缓存，读侧（精确键未命中时）用它做相似度查找。
     * </p>
     */
    public static final String SEMANTIC_TEXT_ATTRIBUTE = "JAIR_SEMANTIC_TEXT";

    /** 语义缓存 L2（租户内）scope，见 SemanticCacheScope. */
    public static final String SEMANTIC_TENANT_SCOPE_ATTRIBUTE = "JAIR_SEMANTIC_TENANT_SCOPE";

    /** 语义缓存 L3（公共）scope；仅当准入判定通过时写入. */
    public static final String SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE = "JAIR_SEMANTIC_PUBLIC_SCOPE";

    /** 本次请求是否流式（语义缓存的流式命中要按 SSE 帧回放）. */
    public static final String SEMANTIC_STREAM_ATTRIBUTE = "JAIR_SEMANTIC_STREAM";

    /**
     * issue #1285: 本请求命中了「改变响应目标维度」的规则，已跳过缓存读写。
     *
     * <p>写侧同样要据此跳过——否则被规则重写到其它目标的响应会以原模型/原适配器的键
     * 落进缓存，之后未触发规则的同类请求就会读到错目标的响应（串目标）。</p>
     */
    public static final String RULE_SKIPS_CACHE_ATTRIBUTE = "JAIR_RULE_SKIPS_CACHE";

    /**
     * v3.1: OpenAI 原生响应标记（{@code /v1} 原生面）.
     *
     * <p>由 {@code OpenAiNativeController} 在 exchange 上置为 {@link Boolean#TRUE}。非流式处理器
     * 读到该标记时不再包 {@code RouterResponse}，直接返回下游原生 JSON，使 {@code /v1/**} 可直接
     * 作为 OpenAI SDK / LangChain / LlamaIndex 的 {@code base_url}；{@code /api/v1/**}（控制台面）
     * 不受影响。</p>
     */
    public static final String NATIVE_RESPONSE_ATTRIBUTE = "JAIR_NATIVE_RESPONSE";

    /**
     * #1847: 入站协议标记 —— 本请求来自 Anthropic 原生 {@code /v1/messages} 面.
     *
     * <p>由 {@code AnthropicMessagesController} 在 exchange 上置为 {@link Boolean#TRUE}。
     * 流式链路读到该标记且上游是 claude 适配器时，响应侧跳过适配器的「Anthropic 事件 →
     * OpenAI chunk」转换，让 Anthropic 原生事件直达 {@code AnthropicStreamingTranslator}
     * 的直通分支（保留 usage 精确值、ping 与 thinking 块）。</p>
     */
    public static final String ANTHROPIC_INBOUND_ATTRIBUTE = "JAIR_ANTHROPIC_INBOUND";

    /**
     * v3.1 PR-2: 429 响应头 — 本次命中的限额值（{@code ApiKey} 限额配置值）。
     */
    public static final String QUOTA_HEADER_LIMIT = "X-Quota-Limit";

    /**
     * v3.1 PR-2: 429 响应头 — 判定时该窗口剩余额度（非负钳制）。
     */
    public static final String QUOTA_HEADER_REMAINING = "X-Quota-Remaining";

    /**
     * v3.1 PR-2: 429 响应头 — 被命中的窗口（{@code DAY} / {@code MINUTE}）。
     */
    public static final String QUOTA_HEADER_WINDOW = "X-Quota-Window";

    /**
     * v3.5.2: 终端用户级限流 429 响应头 — 该窗口允许的请求数。
     *
     * <p>与配额层的 {@code X-Quota-*} 刻意分开命名：两层语义不同（配额 = 计量额度，
     * 限流 = 速率），客户端可据前缀稳定分流。</p>
     */
    public static final String END_USER_HEADER_LIMIT = "X-RateLimit-Limit";

    /**
     * v3.5.2: 终端用户级限流 429 响应头 — 本窗口剩余可放行数。
     */
    public static final String END_USER_HEADER_REMAINING = "X-RateLimit-Remaining";

    /**
     * v3.5.2: 终端用户级限流 429 响应头 — 窗口重置的绝对时刻（epoch 秒）。
     */
    public static final String END_USER_HEADER_RESET = "X-RateLimit-Reset";

    /**
     * v3.5.2: 服务级 / 实例级限流拒绝时的 {@code Retry-After} 秒数（#624）。
     *
     * <p>这两层由 {@link org.unreal.modelrouter.router.ratelimit.RateLimitManager} 的限流器判定，
     * 对外不暴露剩余量，因此只补一个保守的退避提示：滑动窗口实现的窗口是 1 秒，取「1 秒」
     * 对更快的补充速率（token-bucket）也是安全上界。{@code X-RateLimit-*} 需要限流器暴露
     * 剩余量，不在本次射程内（见 #624）。</p>
     */
    private static final String SERVICE_RATE_LIMIT_RETRY_AFTER_SECONDS = "1";

    private final AdapterRegistry adapterRegistry;
    private final ModelServiceRegistry registry;
    private final ServiceStateManager serviceStateManager;
    private final MetricsCollector metricsCollector;
    private final ControllerTracingInterceptor tracingInterceptor;

    /**
     * v2.9.9: 响应缓存门面（可选注入，监控/缓存未装配时为空则跳过缓存路径）
     */
    @Autowired(required = false)
    private ResponseCacheService responseCacheService;

    /** 语义缓存（近似请求复用）；{@code null} 表示未装配，整个语义分支短路. */
    @Autowired(required = false)
    private SemanticCacheService semanticCacheService;

    /** L3（公共池）准入判定；{@code null} 表示不装配，此时语义缓存只有 L2. */
    @Autowired(required = false)
    private SemanticAdmissionPolicy semanticAdmissionPolicy;

    @Autowired(required = false)
    private org.unreal.modelrouter.router.cache.SemanticCacheAuditService semanticCacheAuditService;

    /**
     * v2.9.10: 限流管理器（可选注入，用于缓存命中前服务级限流预扣）。
     * 未注入时缓存路径不执行预扣——限流由 selectInstance 内部执行（行为与现状一致）。
     */
    @Autowired(required = false)
    private RateLimitManager rateLimitManager;

    /**
     * v3.1 PR-2: 配额限额判定服务（可选注入）。
     *
     * <p>未注入或账本未启用（{@code jairouter.quota.enabled=false}，默认）时不做任何判定、
     * 不记账、不设置响应头——请求行为与 v3.0.x 完全一致。判定开启且超限时返回 429 +
     * {@code Retry-After} / {@code X-Quota-*} 响应头（响应体沿用全局异常处理器的既有错误格式）。</p>
     */
    @Autowired(required = false)
    private QuotaEnforcementService quotaEnforcementService;

    /**
     * v3.5.2: 终端用户级限流服务（可选注入）。
     *
     * <p>未注入或 {@code jairouter.ratelimit.end-user.enabled=false}（默认）时不判定、不设响应头，
     * 请求行为与 v3.5.1 完全一致。判定开启后按 (API Key, 终端用户) 的固定分钟窗口计数，
     * 超限返回 429 + {@code Retry-After} / {@code X-RateLimit-*}。</p>
     */
    @Autowired(required = false)
    private EndUserRateLimitService endUserRateLimitService;

    /**
     * v3.8.6: API Key 级每分钟限流服务（默认装配）。
     *
     * <p>它是 {@code ApiKey.rateLimitPerMinute} 的<b>唯一</b>判定点：此前该阈值分散在认证侧的
     * 进程内滑动窗口（{@code ApiKeyValidator#validateRateLimit}）与配额账本的 {@code MINUTE}
     * 窗口两处，前者多副本时各算各的、后者按自然分钟固定窗口，叠加起来既重复计数又互相矛盾。
     * 未注入（{@code jairouter.ratelimit.api-key.enabled=false}）时不判定、不设响应头。</p>
     */
    @Autowired(required = false)
    private ApiKeyMinuteRateLimitService apiKeyMinuteRateLimitService;

    /**
     * issue #1246: 单调用主体的并发请求上限（默认 100，0 表示不限制）。
     *
     * <p>分钟级配额管「打了多少次」，管不住「同时挂着多少条」。一个租户可以用很低的目标 QPS 起
     * 几百条长连接流式请求，把全站共享的 {@code WebClientPool} 连接池占满，其它租户排队到
     * {@code pending-acquire-timeout} 之后才拿到连接，表现为大面积 504 / 502。
     * 未注入（直接 new 的单测）时不做并发限制。</p>
     */
    @Autowired(required = false)
    private ConcurrentStreamLimiter concurrentStreamLimiter;

    /**
     * v3.1 PR-4c: 全局 ObjectMapper（可选注入）。
     *
     * <p>仅用于「原生面（{@code /v1/**}）+ 响应缓存命中」时把缓存值序列化为<b>原生 JSON</b>
     * （而非 {@code RouterResponse} 包裹体）。未注入（如直接 new 的单测）时该分支退化为
     * 既有包裹行为，控制台面（{@code /api/**}）行为完全不受影响。</p>
     */
    @Autowired(required = false)
    private ObjectMapper objectMapper;

    /**
     * v3.13.1 R (#2180): 限流/配额拒绝事件记录器（可选注入）。
     *
     * <p>未注入（直接 new 的单测）时拒绝路径不记录，响应行为不变；记录器内部非阻塞入队，
     * 任何记录异常都被吞掉，绝不把 429 变成 500。</p>
     */
    @Autowired(required = false)
    private RejectionEventRecorder rejectionEventRecorder;

    /**
     * 构造函数.
     *
     * @param adapterRegistry 适配器注册表
     * @param registry 模型服务注册表
     * @param serviceStateManager 服务状态管理器
     * @param metricsCollector 指标收集器（可选）
     * @param tracingInterceptor 追踪拦截器（可选）
     */
    public ServiceRequestHandler(
            final AdapterRegistry adapterRegistry,
            final ModelServiceRegistry registry,
            final ServiceStateManager serviceStateManager,
            @Autowired(required = false) final MetricsCollector metricsCollector,
            @Autowired(required = false) final ControllerTracingInterceptor tracingInterceptor) {
        this.adapterRegistry = adapterRegistry;
        this.registry = registry;
        this.serviceStateManager = serviceStateManager;
        this.metricsCollector = metricsCollector;
        this.tracingInterceptor = tracingInterceptor;
    }

    /**
     * 处理服务请求（模板方法）.
     *
     * <p>统一的请求处理流程，适用于所有服务类型。
     *
     * @param endpoint 服务端点配置
     * @param modelName 模型名称
     * @param authorization 认证头信息
     * @param exchange ServerWebExchange对象
     * @param executor 服务请求执行器
     * @return 响应实体的Mono
     */
    public Mono<ResponseEntity<?>> handleRequest(
            final ServiceEndpoint endpoint,
            final String modelName,
            final String authorization,
            final ServerWebExchange exchange,
            final ServiceRequestExecutor executor) {

        ServerHttpRequest httpRequest = exchange.getRequest();
        TracingContext tracingContext = getTracingContext(exchange);

        return ReactiveSecurityContextHolder.getContext()
            .map(ctx -> ctx.getAuthentication())
            .flatMap(auth -> {
                // issue #77: 控制台 JWT 登录态与 API Key 同为合法调用主体，此处不再只认
                // ApiKeyAuthentication（曾用 instanceof 过滤，导致页面请求全部走不通）。
                String callerId = resolveCallerId(auth);
                if (callerId == null) {
                    logger.warn("请求缺少可识别的认证主体: {}",
                        httpRequest.getPath().value());
                    return Mono.error(new ResponseStatusException(
                        HttpStatus.UNAUTHORIZED, "Authentication required"));
                }

                // 检查服务类型权限
                if (!hasServicePermission(auth, endpoint.getServiceType())) {
                    logger.warn("调用主体 '{}' 无权访问服务类型: {}",
                        callerId, endpoint.getServiceType());
                    return Mono.error(new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Caller does not have permission for service: " + endpoint.getServiceType()));
                }

                // API Key 调用保留原属性（用量归因链路依赖）；JWT 登录态只写 CALLER_ID_ATTRIBUTE，
                // 避免用户名被当作不存在的 API Key ID 记账。
                if (!isJwtCaller(callerId)) {
                    exchange.getAttributes().put(API_KEY_ID_ATTRIBUTE, callerId);
                    httpRequest.getAttributes().put(API_KEY_ID_ATTRIBUTE, callerId);
                }
                exchange.getAttributes().put(CALLER_ID_ATTRIBUTE, callerId);
                httpRequest.getAttributes().put(CALLER_ID_ATTRIBUTE, callerId);

                // v2.9.9: 认证通过后为可缓存请求生成响应缓存键并放入请求属性
                // （供 handleWithInstanceAdapter 缓存读短路与 processor 写缓存使用）
                cacheResolver().prepareKey(exchange, httpRequest, callerId, endpoint);

                return handleWithInstanceAdapter(
                    endpoint,
                    modelName,
                    authorization,
                    httpRequest,
                    tracingContext,
                    executor,
                    exchange
                );
            });
    }

    /**
     * 处理服务请求（简化版本，不带ServerWebExchange）.
     *
     * @param endpoint 服务端点配置
     * @param modelName 模型名称
     * @param authorization 认证头信息
     * @param httpRequest HTTP请求对象
     * @param executor 服务请求执行器
     * @return 响应实体的Mono
     */
    public Mono<ResponseEntity<?>> handleRequest(
            final ServiceEndpoint endpoint,
            final String modelName,
            final String authorization,
            final ServerHttpRequest httpRequest,
            final ServiceRequestExecutor executor) {

        return handleWithInstanceAdapter(
            endpoint,
            modelName,
            authorization,
            httpRequest,
            null,
            executor,
            null
        );
    }

    /**
     * 支持实例级适配器选择的服务请求处理器.
     *
     * <p>v3.1 PR-2: 在 {@code selectInstance} 之前插入配额限额判定与预留；超限时以
     * {@link HttpStatus#TOO_MANY_REQUESTS} 短路（响应头 {@code Retry-After} /
     * {@code X-Quota-Limit} / {@code X-Quota-Remaining} / {@code X-Quota-Window}
     * 直接写在响应上，响应体由全局异常处理器按既有错误格式渲染）。
     * 判定发生在响应缓存读之后，因此缓存命中不消耗配额、也不产生预留凭据。</p>
     *
     * @param exchange 原始交换对象（读取原始 DTO 属性、写 429 响应头），可为 {@code null}
     */
    private Mono<ResponseEntity<?>> handleWithInstanceAdapter(
            final ServiceEndpoint endpoint,
            final String modelName,
            final String authorization,
            final ServerHttpRequest httpRequest,
            final TracingContext tracingContext,
            final ServiceRequestExecutor executor,
            final ServerWebExchange exchange) {

        // 限流/缓存/配额/实例选择均为同步逻辑（含可能的 JPA/Redis block），订阅时放到
        // boundedElastic，避免在 Netty EventLoop 上执行并卡死整条 IO 线程
        // issue #119: 预留之后（selectInstance / 适配器解析 / 处理器链路）的任何错误统一回滚预留。
        // 回滚入口为 QuotaReservation 的恰一次结算，与处理器自身的 settleFailure 叠加不会重复冲正。
        // issue #1246: 单主体并发上限。位置刻意选在所有早退分支之前——限流/配额/缓存命中
        // 都算占用了连接，提前短路请求照样会占着连接池。
        // issue #1246：名额申请按 concurrent-scope 决定本地还是 Redis 计数，因此先拿到租约再跑主链路。
        final Mono<ConcurrentStreamLimiter.Lease> leaseMono = concurrentStreamLimiter == null
                ? Mono.just(ConcurrentStreamLimiter.Lease.unlimited())
                : concurrentStreamLimiter.acquireMono(extractCallerId(httpRequest));

        return leaseMono.flatMap(concurrencyLease -> {
            if (!concurrencyLease.granted()) {
                if (exchange != null) {
                    applyRateLimitRetryHints(exchange, HttpStatus.TOO_MANY_REQUESTS.value());
                }
                recordRejection(RejectionReason.CONCURRENCY_LIMIT, extractCallerId(httpRequest),
                        endpoint.getServiceType(), modelName, null, null);
                return Mono.error(new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        concurrencyRejectionMessage(concurrencyLease,
                                concurrentStreamLimiter.maxConcurrentPerKey(),
                                concurrentStreamLimiter.maxConcurrentStreams())));
            }

            return Mono.defer(() -> handleWithInstanceAdapterSync(
                            endpoint, modelName, authorization, httpRequest,
                            tracingContext, executor, exchange))
                    .subscribeOn(Schedulers.boundedElastic())
                    .doOnError(error -> QuotaReservation.settleFailure(QuotaReservation.from(httpRequest)))
                    // 非流式：Mono 完成即名额归还；流式：把归还挂到响应的 Flux 终止信号上，
                    // 否则「Mono 完成」时下游才开始读流，名额会被提前释放。
                    .<ResponseEntity<?>>map(response -> releaseConcurrencyAfter(response, concurrencyLease))
                    .doOnError(error -> closeConcurrencyLease(concurrencyLease))
                    .doOnCancel(() -> closeConcurrencyLease(concurrencyLease));
        });
    }

    /**
     * 把并发名额的归还挂到响应的终止点上（issue #1246）。
     *
     * <p>流式响应体是 {@code Flux} 时，{@code Mono<ResponseEntity>} 完成只代表响应头就绪，
     * 正文还在往后写——此时不能归还名额，否则限制形同虚设；因此把 {@code close()} 交给
     * {@code doFinally}（完成、异常、取消三种终止都会触发）。</p>
     *
     * @param response 处理器返回的响应
     * @param lease    进入时申请到的租约，可为 {@code null}（未注入限制器）
     * @return 原响应，或把正文包了一层终止回调的响应
     */
    /**
     * 并发拒绝时下发给客户端的 429 文案（issue #1717）。
     *
     * <p>单调用方超限与全站超限此前共用一条指向 {@code max-concurrent-per-key} 的文案，
     * 全站名额打满时会把运维引到一个与该次拒绝无关的配置键上。这里按租约携带的拒绝来源
     * 分别给出对应的键名与限值。</p>
     *
     * @param lease             被拒绝的租约，可为 {@code null}
     * @param maxConcurrentPerKey 单调用方上限
     * @param maxConcurrentStreams 全站上限
     * @return 给人看的拒绝原因
     */
    static String concurrencyRejectionMessage(final ConcurrentStreamLimiter.Lease lease,
                                              final int maxConcurrentPerKey,
                                              final int maxConcurrentStreams) {
        if (lease != null
                && lease.rejectReason() == ConcurrentStreamLimiter.Lease.RejectReason.GLOBAL) {
            return "网关同时处理的请求数已达全站上限（jairouter.ratelimit.max-concurrent-streams="
                    + maxConcurrentStreams + "），请稍后重试";
        }
        return "Too many concurrent requests for this caller: at most "
                + maxConcurrentPerKey
                + " may be in flight at once (jairouter.ratelimit.max-concurrent-per-key)";
    }

    static ResponseEntity<?> releaseConcurrencyAfter(
            final ResponseEntity<?> response, final ConcurrentStreamLimiter.Lease lease) {
        if (lease == null) {
            return response;
        }
        final Object body = response.getBody();
        if (body instanceof Flux<?> flux) {
            @SuppressWarnings("unchecked")
            final Flux<Object> wrapped =
                    ((Flux<Object>) flux).doFinally(signal -> lease.close());
            return ResponseEntity.status(response.getStatusCode())
                    .headers(response.getHeaders())
                    .body(wrapped);
        }
        lease.close();
        return response;
    }

    static void closeConcurrencyLease(final ConcurrentStreamLimiter.Lease lease) {
        if (lease != null) {
            lease.close();
        }
    }

    private Mono<ResponseEntity<?>> handleWithInstanceAdapterSync(
            final ServiceEndpoint endpoint,
            final String modelName,
            final String authorization,
            final ServerHttpRequest httpRequest,
            final TracingContext tracingContext,
            final ServiceRequestExecutor executor,
            final ServerWebExchange exchange) {

        String clientIp = IpUtils.getClientIp(httpRequest);
        ServiceType serviceType = endpoint.getServiceType();

        // v2.9.0: 存储亲和性上下文原始组件(callerId, clientIp, serviceType, modelName)
        // 在 ModelServiceRegistry 中按 sticky.scope 配置动态解析为正确粒度的亲和性键
        String callerId = extractCallerId(httpRequest);
        // #689: 亲和性上下文在进入任何早退分支之前就写入，因此用 try/finally 保证
        // 「写入了就一定清理」—— 限流 429 的三处早退也曾跳过清理，把上一个请求的标识
        // 留给复用同一 boundedElastic 线程的下一个请求。
        try {
            AffinityContextHolder.set(callerId, clientIp, serviceType.name(), modelName);

            // v2.8.5: 提取请求头用于规则引擎路由(仅用于规则匹配,不影响出站转发)
            Map<String, String> requestHeaders = new HashMap<>();
            if (httpRequest.getHeaders() != null) {
                httpRequest.getHeaders().forEach((key, values) -> {
                    if (!values.isEmpty()) {
                        requestHeaders.put(key, values.get(0));
                    }
                });
            }

            // v3.11 A3 (#2054): 能力需求在网关内只推断一次，非空才写入请求属性 —— 适配器重选
            // 在 ThreadLocal 清理之后进行，靠请求属性携带的不可变集合回放同一份需求，不重读 body。
            final Object capabilitySourceDto = httpRequest != null
                    ? httpRequest.getAttributes().get(REQUEST_DTO_ATTRIBUTE) : null;
            final Set<Capability> requiredCapabilities =
                    CapabilityInference.infer(serviceType, capabilitySourceDto);
            if (httpRequest != null && !requiredCapabilities.isEmpty()) {
                httpRequest.getAttributes().put(REQUIRED_CAPABILITIES_ATTRIBUTE, requiredCapabilities);
            }

            // v3.8.6: API Key 级每分钟限流（默认开启）——按单个 API Key 的固定分钟窗口计数，
            // 后端为 Redis（跨副本共享）或本地内存（单副本）。这是 rateLimitPerMinute 的唯一
            // 判定点：认证侧的进程内滑动窗口与配额账本的 MINUTE 窗口都已移除。
            // 位置刻意早于终端用户级限流：L1 是「整个 Key 的上限」，先给所有调用方一个一致的
            // 全局边界，再由 L2 判定单用户公平性；反过来的话，一个用户打满 L2 时他看到的
            // 「剩余」与 Key 的全局剩余无关，客户端无法据此推断整体是否接近上限。
            if (apiKeyMinuteRateLimitService != null) {
                final Optional<EndUserRateLimitCounter.Decision> apiKeyDecision =
                        apiKeyMinuteRateLimitService.evaluate(callerId, serviceType, isJwtCaller(callerId));
                if (apiKeyDecision.isPresent() && !apiKeyDecision.get().allowed()) {
                    recordRejection(RejectionReason.API_KEY_MINUTE_LIMIT, callerId,
                            serviceType, modelName, null, null);
                    return rejectByApiKeyMinuteLimit(exchange, apiKeyDecision.get());
                }
            }

            // v3.5.2: 终端用户级限流（默认关闭）——按 (API Key, 终端用户) 的固定分钟窗口计数。
            // 位置刻意早于缓存预扣与缓存读：限流是硬边界，超限 429 不得被缓存命中绕过。
            // 未装配该服务（或 enabled=false）时此块整段跳过，零行为变更。
            if (endUserRateLimitService != null) {
                final String endUserHeader = httpRequest.getHeaders() == null
                        ? null : httpRequest.getHeaders().getFirst(EndUserRateLimitProperties.HEADER_NAME);
                final Optional<EndUserRateLimitCounter.Decision> endUserDecision = endUserRateLimitService.evaluate(
                        callerId,
                        httpRequest.getAttributes().get(REQUEST_DTO_ATTRIBUTE),
                        endUserHeader,
                        serviceType,
                        isJwtCaller(callerId));
                if (endUserDecision.isPresent() && !endUserDecision.get().allowed()) {
                    recordRejection(RejectionReason.END_USER_LIMIT, callerId,
                            serviceType, modelName, null, null);
                    return rejectByEndUserLimit(exchange, endUserDecision.get());
                }
            }

            // issue #1368: 全局限流兜底 —— 之前实现完整但主链路从未调用（唯一引用 globalLimiter 的
            // tryAcquireWithPriority 全仓只有测试调用），配置/启动日志/监控回显的全局桶实际从未生效。
            // 位置在所有下游开销之前：全局是最后一道防线，洪峰时先于规则求值/缓存读/实例选择拦下，
            // 且与客户端维度限流一样，超限是硬边界，不得被缓存命中绕过。
            // 计数语义：handleWithInstanceAdapterSync 每请求恰执行一次，全局桶恰扣一次；服务级
            // （缓存预扣或 selectInstance 内）、实例级（selectInstance 多实例尝试）、规则级各有自己的
            // 桶与扣减点，都不在这里触达，因此不会重复计数。
            if (rateLimitManager != null
                    && rateLimitManager.isGlobalLimiterEnabled()
                    && !rateLimitManager.tryAcquireGlobal(
                            new RateLimitContext(serviceType, modelName, clientIp, 1, null, null))) {
                recordRejection(RejectionReason.GLOBAL_LIMIT, callerId,
                        serviceType, modelName, null, null);
                applyRateLimitRetryHints(exchange, HttpStatus.TOO_MANY_REQUESTS.value());
                return Mono.error(new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Global rate limit exceeded for service type '" + serviceType + "'"));
            }

            // v3.5.2 (#623): 客户端维度限流（client-ip / api-key / tenant）—— 之前实现完整但主链路
            // 从未调用（tryAcquireClientIp 只被测试调用），配置与文档口径因此长期失真。
            // 是否生效由 model.rate-limit.client-ip-enable（或服务级同名开关）决定，仓库默认全部为
            // false：集群 + 无反代场景下所有客户端共用一个出口 IP，按 IP 计数会把它们合并限流。
            // 与终端用户层同理，位置早于缓存预扣与缓存读（限流是硬边界）。
            if (rateLimitManager != null
                    && !rateLimitManager.tryAcquireClientIp(
                            new RateLimitContext(serviceType, modelName, clientIp, 1, null, null))) {
                recordRejection(RejectionReason.CLIENT_IP_LIMIT, callerId,
                        serviceType, modelName, null, null);
                applyRateLimitRetryHints(exchange, HttpStatus.TOO_MANY_REQUESTS.value());
                return Mono.error(new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Client-dimension rate limit exceeded for service type '" + serviceType + "'"));
            }

            // issue #1285: 规则引擎前置判定 — 必须早于缓存命中生效。
            // 修复前规则引擎只在 selectInstance 内部执行，缓存命中直接 return ⇒ 命中缓存的请求
            // 完全绕过规则引擎：被规则限流(RATE_LIMIT)的调用方蹭到缓存就能无限调；被规则重写目标
            // (TARGET_*/LB_STRATEGY)的请求拿到原目标的缓存响应（缓存键不含目标维度）。
            // 现在读缓存之前先求值：
            //   1. 访问控制(RATE_LIMIT)先于缓存生效：超限 429 —— 不读缓存、不预扣配额/服务级限流；
            //   2. 改变响应目标维度的规则命中时跳过缓存读取（缓存键不含目标维度，命中会串目标；
            //      跳过后规则在 selectInstance 内正常生效，语义缓存分支一并跳过）；
            //   3. 求值结果经 RuleDecisionHolder 传给 selectInstance 复用：规则命中统计(recordHit)
            //      与 RATE_LIMIT 扣减都只在决策生效点执行一次，防双计/双扣。
            RuleDecision ruleDecision = registry.evaluateRules(
                    serviceType, modelName, clientIp, requestHeaders);
            RuleDecisionHolder.setEvaluated(ruleDecision);
            final boolean ruleSkipsCache = ruleDecision != null && ruleDecision.changesRoutingTarget();
            if (ruleSkipsCache && httpRequest != null) {
                // issue #1285: 跳过读缓存不够，写缓存同样要跳过。精确缓存键与语义缓存 scope/文本
                // 都挂在请求属性上（处理器在请求开始时读取），命中规则时先摘除它们，再打标记，
                // 让处理器在写缓存阶段也整体跳过（非流式的语义 scope 是就地构造的，单靠摘属性盖不住）。
                httpRequest.getAttributes().remove(CACHE_KEY_ATTRIBUTE);
                httpRequest.getAttributes().remove(SEMANTIC_TEXT_ATTRIBUTE);
                httpRequest.getAttributes().remove(SEMANTIC_TENANT_SCOPE_ATTRIBUTE);
                httpRequest.getAttributes().remove(SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE);
                httpRequest.getAttributes().remove(SEMANTIC_STREAM_ATTRIBUTE);
                httpRequest.getAttributes().put(RULE_SKIPS_CACHE_ATTRIBUTE, Boolean.TRUE);
            }
            try {
                registry.enforceRuleRateLimit(ruleDecision, serviceType, modelName, clientIp);
            } catch (ResponseStatusException ruleLimitError) {
                if (ruleLimitError.getStatusCode().value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
                    recordRejection(RejectionReason.RULE_LIMIT, callerId,
                            serviceType, modelName, null, null);
                }
                // 与 selectInstance 内限流拒绝同形：补 Retry-After 后以 429 终止
                applyRateLimitRetryHints(exchange, ruleLimitError.getStatusCode().value());
                return Mono.error(ruleLimitError);
            }

            // v2.9.10: 服务级限流预扣 + 缓存提前短路
            // 当缓存键存在时（缓存启用+请求可缓存），在 selectInstance 前：
            //   1. 预扣服务级限流（限流是硬边界，超限 429 优先于缓存——即使缓存有值也不放行）
            //   2. 标记已限流（selectInstance 内部跳过重复扣减，保持恰一次语义）
            //   3. 查缓存：命中直接返回（省去实例选择开销）；未命中继续 selectInstance
            // 无缓存键时（disabled/非确定性/无 DTO）：不预扣、不标记——selectInstance 内部限流（行为与现状完全一致）
            // issue #1285: 目标重写类规则命中(ruleSkipsCache)时视为非缓存路径 —— 不预扣、不读缓存，
            // 服务级限流改由 selectInstance 内部扣减（与无缓存键路径一致）
            Object cacheKey = httpRequest != null
                    ? httpRequest.getAttributes().get(CACHE_KEY_ATTRIBUTE) : null;
            boolean cachePathActive = cacheKey instanceof String key && !key.isBlank() && !ruleSkipsCache;

            if (cachePathActive && rateLimitManager != null) {
                if (!rateLimitManager.tryAcquireService(serviceType, clientIp, modelName)) {
                    recordRejection(RejectionReason.SERVICE_LIMIT, callerId,
                            serviceType, modelName, null, null);
                    // v3.5.2 (#624): 服务级限流拒绝补退避提示，客户端才知道该等多久
                    applyRateLimitRetryHints(exchange, HttpStatus.TOO_MANY_REQUESTS.value());
                    return Mono.error(new ResponseStatusException(
                            HttpStatus.TOO_MANY_REQUESTS,
                            "Service rate limit exceeded for service type '" + serviceType + "'"));
                }
                ServiceRateLimitHolder.markAcquired();
            }

            try {
                // v2.9.10: 响应缓存读 — 限流预扣后、selectInstance 之前(命中直接跳过实例选择)
                // issue #1285: 目标重写类规则命中(ruleSkipsCache)时不读缓存 —— 缓存键不含目标维度，
                // 命中会返回原目标的响应；语义缓存分支同样跳过，规则在 selectInstance 内正常生效
                ResponseEntity<?> cachedResponse = ruleSkipsCache ? null
                        : cacheResolver().readCached(httpRequest, serviceType, modelName, exchange);
                if (cachedResponse != null) {
                    // issue #1649: 缓存命中同样受请求数配额约束 —— 否则反复打命中可无限绕过限额。
                    // 命中不产生上游 token 消耗，因此按 0 token 预留后立即结算（只计请求数）。
                    final Optional<QuotaLimitViolation> cacheHitViolation =
                            reserveQuotaForCacheHit(httpRequest, callerId);
                    if (cacheHitViolation.isPresent()) {
                        recordQuotaRejection(cacheHitViolation.get(), callerId, serviceType, modelName);
                        return rejectByQuota(exchange, cacheHitViolation.get());
                    }
                    return Mono.just(cachedResponse);
                }

                // v3.1 PR-2: 配额限额判定 + 预留 — selectInstance 之前（缓存命中已先行短路）
                Optional<QuotaLimitViolation> quotaViolation =
                        reserveQuota(exchange, httpRequest, callerId);
                if (quotaViolation.isPresent()) {
                    recordQuotaRejection(quotaViolation.get(), callerId, serviceType, modelName);
                    return rejectByQuota(exchange, quotaViolation.get());
                }

                // 1. 选择实例
                ModelRouterProperties.ModelInstance selectedInstance;
                try {
                    selectedInstance = selectInstance(
                            serviceType, modelName, clientIp, tracingContext, requestHeaders,
                            requiredCapabilities);
                } catch (Exception e) {
                    logger.error("Failed to select instance for service: {}, model: {}",
                            serviceType, modelName, e);
                    // v3.5.2 (#624): selectInstance 内部的限流拒绝（服务级 429 / 实例全限 503）
                    // 也只带状态码与消息，这里补 Retry-After；其余异常不受影响
                    if (e instanceof ResponseStatusException statusError) {
                        // v3.13.1 R (#2180): 规则/服务级拒绝是 429，实例全限流是 503 —— 两类都归到
                        // recordRegistryRateLimit，由消息前缀判定具体 reason；未知 503 不记录。
                        final int status = statusError.getStatusCode().value();
                        if (status == HttpStatus.TOO_MANY_REQUESTS.value()
                                || status == HttpStatus.SERVICE_UNAVAILABLE.value()) {
                            recordRegistryRateLimit(statusError, callerId, serviceType, modelName);
                        }
                        applyRateLimitRetryHints(exchange, statusError.getStatusCode().value());
                    }
                    return Mono.error(e);
                }

                // #1886: 首次选路成功即表示本请求已通过（或已预扣）服务级限流。
                // 异步重选发生在 finally 清理 ThreadLocal 之后，靠该请求属性跨线程携带「已获取」状态。
                if (httpRequest != null) {
                    httpRequest.getAttributes().put(ServiceRateLimitHolder.REQUEST_ATTRIBUTE, Boolean.TRUE);
                }

                // 2. 获取适配器
                ServiceCapability adapter;
                String adapterName;
                try {
                    // v2.8.5: 规则引擎 TARGET_ADAPTER 动作 — 规则指定适配器名时按名取用
                    String ruleAdapterName = registry.resolveRuleAdapterName(
                            serviceType, modelName, clientIp, requestHeaders);
                    if (ruleAdapterName != null && !ruleAdapterName.isBlank()) {
                        ServiceCapability ruleAdapter = adapterRegistry.getAdapterByName(ruleAdapterName);
                        if (ruleAdapter != null) {
                            adapter = ruleAdapter;
                            adapterName = ruleAdapterName;
                            logger.info("Rule selected adapter '{}' for instance '{}' in service '{}'",
                                    adapterName, selectedInstance.getName(), serviceType);
                        } else {
                            logger.warn("Rule target adapter '{}' not registered, fallback to instance adapter",
                                    ruleAdapterName);
                            adapter = adapterRegistry.getAdapter(serviceType, selectedInstance);
                            adapterName = selectedInstance.getAdapter() != null
                                    ? selectedInstance.getAdapter()
                                    : "default";
                        }
                    } else {
                        adapter = adapterRegistry.getAdapter(serviceType, selectedInstance);
                        adapterName = selectedInstance.getAdapter() != null
                            ? selectedInstance.getAdapter()
                            : "default";
                    }
                    logger.info("Selected adapter '{}' for instance '{}' in service '{}'",
                               adapterName, selectedInstance.getName(), serviceType);
                } catch (Exception e) {
                    logger.error("Failed to get adapter for instance: {}", selectedInstance.getName(), e);
                    return Mono.error(e);
                }

                // 3. 执行请求（带追踪和指标收集）
                return executeWithTracingAndMetrics(
                    endpoint,
                    adapter,
                    adapterName,
                    authorization,
                    httpRequest,
                    tracingContext,
                    selectedInstance,
                    executor
                );
            } finally {
                // v2.9.10: 清理服务级限流预扣标志（防 ThreadLocal 泄漏）
                ServiceRateLimitHolder.clear();
                // 清理请求级已选实例（适配器已同步复用完毕）
                SelectedInstanceHolder.clear();
            }
        } finally {
            // #689: 亲和性上下文的唯一清理点 —— 覆盖限流早退、缓存命中、异常与正常返回
            AffinityContextHolder.clear();
            // issue #1285: 规则求值暂存的唯一清理点 —— 同样覆盖限流早退(429)、缓存命中、异常与
            // 正常返回；必须放在这一层（规则限流拒绝发生在内层 try 之前，内层 finally 覆盖不到）
            RuleDecisionHolder.clear();
        }
    }

    /**
     * 选择实例.
     */
    private ModelRouterProperties.ModelInstance selectInstance(
            final ServiceType serviceType,
            final String modelName,
            final String clientIp,
            final TracingContext tracingContext,
            final Map<String, String> requestHeaders,
            final Set<Capability> requiredCapabilities) {

        // #2054: 能力需求为空时继续走旧重载（零新增要求 ⇒ 完全回到有过滤前的旧路径），
        // 非空时才进入带能力过滤的选路；null 的规则/亲和性快照让选路层沿用当前上下文。
        ModelRouterProperties.ModelInstance instance = requiredCapabilities.isEmpty()
                ? registry.selectInstance(serviceType, modelName, clientIp, requestHeaders)
                : registry.selectInstance(serviceType, modelName, clientIp, requestHeaders,
                        null, null, requiredCapabilities);
        // 透传给适配器复用，避免同一请求内二次选择（重复推进 LB 状态、重复计入路由监控）
        SelectedInstanceHolder.set(instance);
        // 追踪实例选择
        if (tracingInterceptor != null && tracingContext != null && tracingContext.isActive()) {
            tracingInterceptor.traceInstanceSelection(tracingContext, serviceType, modelName, clientIp, instance);
        }

        return instance;
    }

    /**
     * 执行请求（带追踪和指标收集）.
     */
    private Mono<ResponseEntity<?>> executeWithTracingAndMetrics(
            final ServiceEndpoint endpoint,
            final ServiceCapability adapter,
            final String adapterName,
            final String authorization,
            final ServerHttpRequest httpRequest,
            final TracingContext tracingContext,
            final ModelRouterProperties.ModelInstance instance,
            final ServiceRequestExecutor requestExecutor) {

        ServiceType serviceType = endpoint.getServiceType();
        String serviceName = serviceType.name();
        long startTime = System.currentTimeMillis();
        String method = httpRequest.getMethod().name();

        // 检查服务健康状态
        if (!serviceStateManager.isServiceHealthy(serviceName)) {
            long duration = System.currentTimeMillis() - startTime;
            recordRequestMetrics(serviceName, method, duration, "503", 0, 0);
            return Mono.error(new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                serviceName + " service is currently unavailable"
            ));
        }

        // 执行请求
        return executeRequest(adapter, authorization, httpRequest,
                tracingContext, adapterName, serviceType, instance, requestExecutor)
            .doOnSuccess(response -> {
                long duration = System.currentTimeMillis() - startTime;
                String status = getResponseStatus(response);
                long requestSize = estimateRequestSize(httpRequest);
                long responseSize = estimateResponseSize(response);
                recordRequestMetrics(serviceName, method, duration, status, requestSize, responseSize);
            })
            .doOnError(error -> {
                long duration = System.currentTimeMillis() - startTime;
                String status = getErrorStatus(error);
                long requestSize = estimateRequestSize(httpRequest);
                recordRequestMetrics(serviceName, method, duration, status, requestSize, 0);
            })
            .onErrorMap(UnsupportedOperationException.class, e ->
                new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
                    "Service not supported by current adapter: " + e.getMessage()))
            .onErrorMap(IllegalArgumentException.class, e ->
                new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Adapter configuration error: " + e.getMessage()));
    }

    /**
     * 执行请求（带追踪包装）.
     */
    private Mono<ResponseEntity<?>> executeRequest(
            final ServiceCapability adapter,
            final String authorization,
            final ServerHttpRequest httpRequest,
            final TracingContext tracingContext,
            final String adapterName,
            final ServiceType serviceType,
            final ModelRouterProperties.ModelInstance instance,
            final ServiceRequestExecutor requestExecutor) {

        try {
            if (tracingInterceptor != null && tracingContext != null && tracingContext.isActive()) {
                return tracingInterceptor.traceAdapterCall(
                    tracingContext,
                    adapterName,
                    serviceType,
                    instance,
                    () -> {
                        try {
                            return requestExecutor.execute(adapter, authorization, httpRequest);
                        } catch (Exception e) {
                            return Mono.error(e);
                        }
                    }
                );
            } else {
                return requestExecutor.execute(adapter, authorization, httpRequest);
            }
        } catch (Exception e) {
            return Mono.error(e);
        }
    }

    /**
     * 从请求属性中提取调用主体标识.
     *
     * <p>v2.9.0: 用于会话亲和性键解析；issue #77 起主体可能是 API Key ID 或
     * {@code jwt:<用户名>}（{@link #CALLER_ID_ATTRIBUTE} 优先，兼容仍只写
     * {@link #API_KEY_ID_ATTRIBUTE} 的调用路径）。</p>
     */
    private String extractCallerId(final ServerHttpRequest httpRequest) {
        if (httpRequest == null) {
            return null;
        }
        Object callerId = httpRequest.getAttributes().get(CALLER_ID_ATTRIBUTE);
        if (!(callerId instanceof String value) || value.isBlank()) {
            callerId = httpRequest.getAttributes().get(API_KEY_ID_ATTRIBUTE);
        }
        if (callerId instanceof String key && !key.isBlank()) {
            return key;
        }
        return null;
    }

    /**
     * 解析调用主体标识（issue #77）.
     *
     * <p>只接受网关实际产生的两种认证对象：API Key 取 {@code keyId}（原语义不变）；控制台 JWT
     * 登录态取用户名并加 {@link #JWT_CALLER_ID_PREFIX} 前缀，与 API Key ID 的键空间隔离。
     * 其他认证类型一律返回 {@code null}（拒绝），不因 principal 恰为字符串而放宽准入。</p>
     *
     * @param authentication 已认证主体
     * @return 调用主体标识；不可识别时返回 {@code null}
     */
    /**
     * 把 {@link #CALLER_ID_ATTRIBUTE} 的主体标识还原成「账号名」（issue #1189）。
     *
     * <p>异常记录要按账号切割，而 exchange 属性里的主体标识有两种形态：API Key 调用是
     * {@code keyId}，控制台 JWT 调用是带 {@code jwt:} 前缀的用户名。只有后者能还原成账号；
     * 前者（keyId）的属主信息不在这条链路上，调用方应改用 {@link #API_KEY_ID_ATTRIBUTE}。</p>
     *
     * @param callerId {@link #CALLER_ID_ATTRIBUTE} 的取值，可为 {@code null}
     * @return 账号名；无法还原（空值或 keyId 形态）时返回 {@code null}
     */
    public static String toAccountName(final String callerId) {
        if (callerId == null || callerId.isBlank() || !callerId.startsWith(JWT_CALLER_ID_PREFIX)) {
            return null;
        }
        String name = callerId.substring(JWT_CALLER_ID_PREFIX.length()).trim();
        return name.isEmpty() ? null : name;
    }

    private static String resolveCallerId(final Authentication authentication) {
        if (authentication == null) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (!(principal instanceof String value) || value.isBlank()) {
            return null;
        }
        if (authentication instanceof JwtAuthentication) {
            return JWT_CALLER_ID_PREFIX + value;
        }
        return authentication instanceof ApiKeyAuthentication ? value : null;
    }

    /**
     * 判断调用主体是否来自控制台 JWT 登录态（issue #77）.
     */
    private static boolean isJwtCaller(final String callerId) {
        return callerId != null && callerId.startsWith(JWT_CALLER_ID_PREFIX);
    }

    /**
     * v3.13.1 R (#2180): 记录一条限流/配额拒绝事件（尽力而为，不影响响应）。
     *
     * <p>调用主体为 JWT 登录态时记 {@code userId}（去掉 {@code jwt:} 前缀），API Key 主体记
     * {@code apiKeyId}；API Key 的属主不在热路径查库解析。</p>
     */
    private void recordRejection(final RejectionReason reason, final String callerId,
                                 final ServiceType serviceType, final String modelName,
                                 final String quotaMetric, final String quotaWindow) {
        final RejectionEventRecorder recorder = this.rejectionEventRecorder;
        if (recorder == null || reason == null) {
            return;
        }
        String userId = null;
        String apiKeyId = null;
        if (callerId != null && !callerId.isBlank()) {
            if (isJwtCaller(callerId)) {
                userId = toAccountName(callerId);
            } else {
                apiKeyId = callerId;
            }
        }
        try {
            recorder.record(reason,
                    serviceType != null ? serviceType.name() : null,
                    modelName, apiKeyId, userId, quotaMetric, quotaWindow);
        } catch (RuntimeException e) {
            logger.debug("记录限流拒绝事件失败: {}", e.getMessage());
        }
    }

    /** v3.13.1 R (#2180): 配额超限拒绝（携带 metric 与 window 小写名）。 */
    private void recordQuotaRejection(final QuotaLimitViolation violation, final String callerId,
                                      final ServiceType serviceType, final String modelName) {
        if (violation == null) {
            return;
        }
        recordRejection(RejectionReason.QUOTA_LIMIT, callerId, serviceType, modelName,
                violation.metric(), violation.window().name().toLowerCase(Locale.ROOT));
    }

    /**
     * v3.13.1 R (#2180): selectInstance 内部的 429 由消息前缀归类（最小改动 + 去重）。
     *
     * <p>规则限流只在 {@code enforceRuleRateLimit} 早检通过后、进入 selectInstance 的内部重检
     * 时才会在这里出现；服务限制与实例限制同样只由选路内部抛出。</p>
     */
    private void recordRegistryRateLimit(final ResponseStatusException statusError, final String callerId,
                                         final ServiceType serviceType, final String modelName) {
        final String message = statusError.getReason();
        if (message == null) {
            return;
        }
        if (message.startsWith("Rate limit rule exceeded")) {
            recordRejection(RejectionReason.RULE_LIMIT, callerId, serviceType, modelName, null, null);
        } else if (message.startsWith("Service rate limit exceeded")) {
            recordRejection(RejectionReason.SERVICE_LIMIT, callerId, serviceType, modelName, null, null);
        } else if (message.startsWith("All instances rate limited")) {
            recordRejection(RejectionReason.INSTANCE_LIMIT, callerId, serviceType, modelName, null, null);
        }
    }

    /**
     * v3.1 PR-2: 配额限额判定与预留.
     *
     * <p>开关前置判断：配额服务未装配或账本未启用（默认）时立即返回，不估算 token、
     * 不访问账本、不挂载结算凭据——零行为变更。判定与记账过程中的异常由
     * {@link QuotaEnforcementService} 内部按 fail-open 吞掉，本方法不会抛出。</p>
     *
     * <p>估算输入取认证前 Controller 放入的原始请求 DTO（{@link #REQUEST_DTO_ATTRIBUTE}）；
     * 简化入口（无 exchange）或不可估算的服务类型按 0 处理，预留只计请求数。</p>
     *
     * @param exchange   原始交换对象（读取原始 DTO），可为 {@code null}
     * @param httpRequest HTTP 请求（挂载结算凭据）
     * @param callerId   调用主体标识（API Key ID 或 {@code jwt:<用户名>}）
     * @return 超限结果；放行（含降级放行）时为 {@link Optional#empty()}
     */
    private Optional<QuotaLimitViolation> reserveQuota(final ServerWebExchange exchange,
                                                       final ServerHttpRequest httpRequest,
                                                       final String callerId) {
        if (quotaEnforcementService == null || !quotaEnforcementService.isEnabled()) {
            return Optional.empty();
        }
        // issue #77: 控制台 JWT 登录态（页面请求，无 API Key）不参与 API Key 配额账本，
        // 既不预留也不产生结算凭据；调用历史仍按 jwt:<用户名> 记归属。
        if (isJwtCaller(callerId)) {
            return Optional.empty();
        }
        Object requestDto = exchange != null ? exchange.getAttribute(REQUEST_DTO_ATTRIBUTE) : null;
        long estimatedTokens = QuotaTokenEstimator.estimate(requestDto);
        return quotaEnforcementService.tryReserve(httpRequest, callerId, estimatedTokens);
    }

    /**
     * issue #1649: 缓存命中路径的配额记账 —— 只计请求数、不计 token.
     *
     * <p>缓存命中不会产生上游 token 消耗，因此按 0 token 预留后立即按 0 token 结算
     * （净效果 = 请求数 +1、token 不变）；请求数限额判定与普通请求一致，超限同样 429。
     * JWT 控制台调用方与账本未启用时维持既有行为（不预留、不记账）。</p>
     *
     * @param httpRequest HTTP 请求（挂载结算凭据）
     * @param callerId   调用主体标识（API Key ID 或 {@code jwt:<用户名>}）
     * @return 超限结果；放行（含降级放行）时为 {@link Optional#empty()}
     */
    private Optional<QuotaLimitViolation> reserveQuotaForCacheHit(final ServerHttpRequest httpRequest,
                                                                 final String callerId) {
        if (quotaEnforcementService == null || !quotaEnforcementService.isEnabled()
                || isJwtCaller(callerId)) {
            return Optional.empty();
        }
        // 结算凭据由 tryReserve 挂载；立即按 0 token 结算，请求数保留、token 冲正为 0
        // （结算凭据自带恰一次守卫，链路末端重复结算不会二次生效）
        final Optional<QuotaLimitViolation> violation =
                quotaEnforcementService.tryReserve(httpRequest, callerId, 0L);
        if (violation.isEmpty()) {
            QuotaReservation.settleSuccess(QuotaReservation.from(httpRequest), 0L);
        }
        return violation;
    }

    /**
     * v3.1 PR-2: 配额超限响应（429 + Retry-After + X-Quota-*）.
     *
     * <p>响应头直接写在响应对象上（全局异常处理器只设置状态码与 Content-Type，不清空已有头），
     * 响应体沿用仓库既有 429 惯例——{@link ResponseStatusException} 交给
     * {@code ReactiveGlobalExceptionHandler} 渲染为 {@code RouterResponse.error(...)}。
     * 无 exchange（简化入口）时降级为“无响应头 + 相同状态码/响应体”。</p>
     *
     * @param exchange  原始交换对象，可为 {@code null}
     * @param violation 超限结果
     * @return 429 错误的 Mono
     */
    private Mono<ResponseEntity<?>> rejectByQuota(final ServerWebExchange exchange,
                                                  final QuotaLimitViolation violation) {
        if (exchange != null) {
            try {
                HttpHeaders headers = exchange.getResponse().getHeaders();
                headers.set(QUOTA_HEADER_LIMIT, String.valueOf(violation.limit()));
                headers.set(QUOTA_HEADER_REMAINING, String.valueOf(violation.remaining()));
                headers.set(QUOTA_HEADER_WINDOW, violation.window().name());
                headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(violation.retryAfterSeconds()));
            } catch (Exception e) {
                logger.debug("设置配额超限响应头失败: {}", e.getMessage());
            }
        }
        logger.warn("API Key 配额超限，返回 429: {}", violation.describe());
        return Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, violation.describe()));
    }

    /**
     * v3.5.2: 终端用户限流超限响应（429 + Retry-After + X-RateLimit-*）.
     *
     * <p>与 {@link #rejectByQuota} 同形：头写在响应对象上，响应体交给全局异常处理器，
     * 消息只含限额值、不含终端用户标识（标识是调用方自报的，回显它等于把它写进日志与响应）。</p>
     *
     * @param exchange 原始交换对象，可为 {@code null}
     * @param decision 拒绝判定
     * @return 429 错误的 Mono
     */
    private Mono<ResponseEntity<?>> rejectByEndUserLimit(final ServerWebExchange exchange,
                                                         final EndUserRateLimitCounter.Decision decision) {
        if (exchange != null) {
            try {
                final HttpHeaders headers = exchange.getResponse().getHeaders();
                headers.set(END_USER_HEADER_LIMIT, String.valueOf(decision.limit()));
                headers.set(END_USER_HEADER_REMAINING, String.valueOf(decision.remaining()));
                headers.set(END_USER_HEADER_RESET,
                        String.valueOf(Instant.now().getEpochSecond() + decision.retryAfterSeconds()));
                headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(decision.retryAfterSeconds()));
            } catch (RuntimeException e) {
                logger.debug("设置终端用户限流响应头失败: {}", e.getMessage());
            }
        }
        return Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "End-user rate limit exceeded (limit=" + decision.limit() + "/min)"));
    }

    /**
     * v3.8.6: API Key 每分钟限流超限响应（429 + Retry-After + X-RateLimit-*）.
     *
     * <p><b>为什么抛 {@link AuthenticationException} 而不是 {@link ResponseStatusException}</b>：
     * 该阈值此前由认证链产生，对外错误体固定为 {@code code=RATE_LIMITED_API_KEY}（429）——
     * 客户端与既有测试都按这个码分流。{@code ResponseStatusException} 会被全局处理器渲染成
     * {@code code="429"}，等于悄悄改了对外契约；因此这里沿用它原来的码与文案，只把判定点
     * 从认证链搬到主链路。代价是日志里会被记成「认证失败」，是既有分派顺序的措辞偏差，
     * 不影响客户端可见行为。</p>
     *
     * <p>响应头写入手法与 {@link #rejectByQuota} / {@link #rejectByEndUserLimit} 一致：
     * 先写头，再抛异常；全局处理器只设置状态码与 Content-Type，不清空已有头。</p>
     *
     * @param exchange 原始交换对象，可为 {@code null}
     * @param decision 拒绝判定
     * @return 429 错误的 Mono
     */
    private Mono<ResponseEntity<?>> rejectByApiKeyMinuteLimit(final ServerWebExchange exchange,
                                                              final EndUserRateLimitCounter.Decision decision) {
        if (exchange != null) {
            try {
                final HttpHeaders headers = exchange.getResponse().getHeaders();
                headers.set(END_USER_HEADER_LIMIT, String.valueOf(decision.limit()));
                headers.set(END_USER_HEADER_REMAINING, String.valueOf(decision.remaining()));
                headers.set(END_USER_HEADER_RESET,
                        String.valueOf(Instant.now().getEpochSecond() + decision.retryAfterSeconds()));
                headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(decision.retryAfterSeconds()));
            } catch (RuntimeException e) {
                logger.debug("设置 API Key 每分钟限流响应头失败: {}", e.getMessage());
            }
        }
        logger.warn("API Key 每分钟限流超限，返回 429: limit={}/min", decision.limit());
        return Mono.error(new AuthenticationException("请求频率超过限制，请稍后再试",
                ErrorCode.RATE_LIMITED_API_KEY.code(), HttpStatus.TOO_MANY_REQUESTS));
    }

    /**
     * v3.5.2: 给服务级 / 实例级的限流拒绝补 {@code Retry-After}（#624）.
     *
     * <p>两处拒绝原本只有状态码与消息，客户端无法判断该等多久。这里在抛异常前把
     * {@code Retry-After} 写到响应头（与 {@link #rejectByQuota} / {@link #rejectByEndUserLimit}
     * 同一手法：全局异常处理器只负责渲染响应体，不会补业务头）。</p>
     *
     * <p>只处理 429（服务级超限）与 503（实例全被限流）两种状态，其余异常原样放行；
     * 若上游已设置过 {@code Retry-After} 则不覆盖。</p>
     *
     * @param exchange   原始交换对象，可为 {@code null}
     * @param statusCode 拒绝的状态码
     */
    private static void applyRateLimitRetryHints(final ServerWebExchange exchange, final int statusCode) {
        if (exchange == null) {
            return;
        }
        if (statusCode != HttpStatus.TOO_MANY_REQUESTS.value()
                && statusCode != HttpStatus.SERVICE_UNAVAILABLE.value()) {
            return;
        }
        try {
            final HttpHeaders headers = exchange.getResponse().getHeaders();
            if (!headers.containsHeader(HttpHeaders.RETRY_AFTER)) {
                headers.set(HttpHeaders.RETRY_AFTER, SERVICE_RATE_LIMIT_RETRY_AFTER_SECONDS);
            }
        } catch (RuntimeException e) {
            logger.debug("设置服务级限流 Retry-After 失败: {}", e.getMessage());
        }
    }

    /**
     * 响应缓存读侧（缓存键生成 + 命中回放），实现见 {@link ResponseCacheResolver}。
     *
     * <p>每次按当前注入的可选依赖构造（缓存门面与 ObjectMapper 都是
     * {@code @Autowired(required = false)} 的字段注入，构造期还拿不到）。这里只做一次
     * 轻量对象分配，读侧真正的工作是缓存查询与响应构造，分配开销可忽略。</p>
     *
     * @return 绑定当前可选依赖的缓存读侧
     */
    private ResponseCacheResolver cacheResolver() {
        return new ResponseCacheResolver(responseCacheService, objectMapper, semanticCacheService,
                semanticAdmissionPolicy, semanticCacheAuditService);
    }

    /**
     * 从 ServerWebExchange 获取追踪上下文.
     */
    private TracingContext getTracingContext(final ServerWebExchange exchange) {
        if (exchange != null) {
            return exchange.getAttribute(TracingConstants.ContextKeys.TRACING_CONTEXT);
        }
        return null;
    }

    /**
     * 检查调用主体是否具有访问指定服务类型的权限.
     *
     * <p>权限检查逻辑：
     * <ul>
     *   <li>API Key：具有 ADMIN 权限则放行所有服务；否则要求对应服务类型权限
     *       （如 ROLE_CHAT, ROLE_EMBEDDING 等）</li>
     *   <li>控制台 JWT（issue #77）：ADMIN 或 {@code ai:playground:use} 放行
     *       （与 URL 层 RBAC 对 {@code /api/**} 的门槛同源）</li>
     * </ul>
     *
     * @param authentication 已认证主体（API Key 或 JWT）
     * @param serviceType 服务类型
     * @return 是否具有权限
     */
    private boolean hasServicePermission(final Authentication authentication, final ServiceType serviceType) {
        // issue #77: 控制台登录态（JWT）按控制台语义判定 —— 与 URL 层 RBAC 对 /api/** 的门槛同源
        // （ROLE_ADMIN 或 ai:playground:use），不要求 ROLE_<SERVICE>，否则持有该权限码但无服务
        // 角色的控制台用户使用 Playground 会被误判 403。
        if (authentication instanceof JwtAuthentication) {
            return hasAuthority(authentication, ROLE_ADMIN_AUTHORITY)
                    || hasAuthority(authentication, AI_PLAYGROUND_PERMISSION);
        }

        String requiredRole = "ROLE_" + serviceType.name().toUpperCase();

        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String authorityName = authority.getAuthority();

            // ADMIN 权限允许访问所有服务
            if (ROLE_ADMIN_AUTHORITY.equals(authorityName)) {
                return true;
            }

            // 检查是否具有对应服务类型的权限
            if (requiredRole.equals(authorityName)) {
                return true;
            }
        }

        return false;
    }

    /**
     * 判断已认证主体是否携带指定 authority.
     */
    private static boolean hasAuthority(final Authentication authentication, final String authority) {
        if (authentication.getAuthorities() == null) {
            return false;
        }
        for (GrantedAuthority grantedAuthority : authentication.getAuthorities()) {
            if (authority.equals(grantedAuthority.getAuthority())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 记录请求指标.
     */
    private void recordRequestMetrics(
            final String service,
            final String method,
            final long duration,
            final String status,
            final long requestSize,
            final long responseSize) {
        if (metricsCollector == null) {
            return;
        }
        try {
            metricsCollector.recordRequest(service, method, duration, status);
            if (requestSize > 0 || responseSize > 0) {
                metricsCollector.recordRequestSize(service, requestSize, responseSize);
            }
        } catch (Exception e) {
            logger.debug("Failed to record metrics: {}", e.getMessage());
        }
    }

    /**
     * 获取响应状态码.
     */
    private String getResponseStatus(final ResponseEntity<?> response) {
        if (response == null) {
            return "unknown";
        }
        return String.valueOf(response.getStatusCode().value());
    }

    /**
     * 获取错误状态码.
     */
    private String getErrorStatus(final Throwable error) {
        if (error instanceof ResponseStatusException) {
            return String.valueOf(((ResponseStatusException) error).getStatusCode().value());
        }
        if (error instanceof org.springframework.web.reactive.function.client.WebClientResponseException webEx) {
            return String.valueOf(webEx.getStatusCode().value());
        }
        if (error instanceof org.unreal.modelrouter.common.exception.DownstreamServiceException dsEx) {
            return String.valueOf(dsEx.getStatusCode().value());
        }
        return "500";
    }

    /**
     * 估算请求大小.
     */
    private long estimateRequestSize(final ServerHttpRequest request) {
        try {
            String contentLength = request.getHeaders().getFirst("Content-Length");
            if (contentLength != null) {
                return Long.parseLong(contentLength);
            }
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 估算响应大小.
     */
    private long estimateResponseSize(final ResponseEntity<?> response) {
        try {
            if (response == null || response.getBody() == null) {
                return 0;
            }
            String body = response.getBody().toString();
            return body.getBytes().length;
        } catch (Exception e) {
            return 0;
        }
    }
}
