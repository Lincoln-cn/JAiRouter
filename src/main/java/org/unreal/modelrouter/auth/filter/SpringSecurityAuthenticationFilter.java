package org.unreal.modelrouter.auth.filter;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import org.unreal.modelrouter.common.exception.SecurityAuthenticationException;
import org.unreal.modelrouter.common.util.SecurityUtils;
import org.unreal.modelrouter.auth.security.config.ExcludedPathsConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.util.ClientIpUtils;
import org.unreal.modelrouter.common.dto.AuditEventType;
import reactor.core.publisher.Mono;

import org.unreal.modelrouter.common.exceptionhandler.V1ErrorBodyMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.concurrent.ConcurrentHashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Spring Security集成的认证过滤器
 * 只处理认证相关异常，其他业务异常交由全局异常处理器处理
 *
 * <p>v3.1 PR-4d.1：401 错误体（消息可能为中文，如「请求缺少认证信息…」）显式按
 * {@link StandardCharsets#UTF_8} 编码写出，避免平台默认字符集非 UTF-8 时乱码；
 * 响应形状与状态码不变。</p>
 *
 * <p>issue #404：状态码不再硬编码 401 —— 本仓 {@link AuthenticationException} 携带的状态透传
 * （认证链上唯一非 401 的码是 {@code RATE_LIMITED_API_KEY} = 429），错误体里的 {@code type}
 * 按该状态经 {@link V1ErrorBodyMapper#errorTypeOf(int)} 推导。401 时的输出逐字节不变。</p>
 *
 * <p>issue #420 ②：状态渲染不变，只把**日志口径**分流 —— 限流拒绝（429）打独立文案且不带栈，
 * 不再被记成「认证失败」（见 {@link #logAuthenticationFailure}）。</p>
 *
 * <p>issue #431：multipart 分支**外层** {@code onErrorResume} 的日志也并入同一分流口径（此前它自带
 * 「Multipart请求认证过程中发生认证异常」+ 栈的旧文案，见 {@link #handleMultipartAuthentication}）。</p>
 *
 * <p>issue #686：错误体是 JSON，写体前显式声明 {@code Content-Type: application/json}
 * （此前该头缺失，客户端与中间件只能依赖内容嗅探）。错误体形状与状态码不变。</p>
 */
@Slf4j
public class SpringSecurityAuthenticationFilter implements WebFilter {

    /**
     * 与 {@code ApiKeyConfig.headerName} 的字段默认值一致。
     *
     * <p>提示文案里再兜一层：配置对象可能被 mock 或未完全绑定（{@code getHeaderName()} 返回
     * {@code null}），而把「请通过 null 请求头提供凭据」写给客户端比不给提示更糟。</p>
     */
    private static final String DEFAULT_API_KEY_HEADER = "X-API-Key";

    /**
     * 与 {@code JwtConfig.jwtHeader} 的字段默认值一致，兜底理由同上。
     */
    private static final String DEFAULT_JWT_HEADER = "X-Jairouter-Token";

    /**
     * 认证失败审计事件的 action 常量（issue #1394）——复用既有 {@link AuditEventType#SUSPICIOUS_ACTIVITY}
     * 事件类型，仅以 action 区分失败形态，避免新增枚举值带来的迁移面。
     */
    private static final String ACTION_AUTH_FAILED_MISSING_TOKEN = "AUTH_FAILED_MISSING_TOKEN";
    private static final String ACTION_AUTH_FAILED_INVALID_TOKEN = "AUTH_FAILED_INVALID_TOKEN";

    /**
     * 认证失败审计的节流窗口：同一 IP 每分钟最多一条（issue #1394，热路径：每个未认证请求都会进来）。
     */
    private static final long AUTH_FAILURE_AUDIT_WINDOW_MS = 60_000L;
    private static final int AUTH_FAILURE_AUDIT_MAX_TRACKED_IPS = 10_000;

    private final SecurityProperties securityProperties;
    private final ServerAuthenticationConverter authenticationConverter;
    private final ReactiveAuthenticationManager authenticationManager;
    /**
     * 审计写入（issue #1394）：可空——缺省时跳过审计而不阻断认证；审计异常与写入失败一律吞掉，不影响 401。
     */
    private final SecurityAuditService auditService;
    /**
     * 认证失败审计节流状态：IP → 上次审计时刻（epoch millis）。{@code compute} 保证同 IP 并发放行一条。
     */
    private final ConcurrentHashMap<String, Long> lastAuthFailureAuditByIp = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 兼容旧签名的构造器（不启用认证失败审计），供既有测试与无审计场景使用。
     */
    public SpringSecurityAuthenticationFilter(
            final SecurityProperties securityProperties,
            final ServerAuthenticationConverter authenticationConverter,
            final ReactiveAuthenticationManager authenticationManager) {
        this(securityProperties, authenticationConverter, authenticationManager, null);
    }

    public SpringSecurityAuthenticationFilter(
            final SecurityProperties securityProperties,
            final ServerAuthenticationConverter authenticationConverter,
            final ReactiveAuthenticationManager authenticationManager,
            final SecurityAuditService auditService) {
        this.securityProperties = securityProperties;
        this.authenticationConverter = authenticationConverter;
        this.authenticationManager = authenticationManager;
        this.auditService = auditService;
    }

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final WebFilterChain chain) {
        // 首先检查是否已经认证，如果已认证则直接继续执行过滤器链
        return requiresAuthentication(exchange)
                .flatMap(authRequired -> {
                    if (!authRequired) {
                        return chain.filter(exchange);
                    }

                    // 如果API Key和JWT都未启用，则跳过认证
                    if (!securityProperties.getApiKey().isEnabled() && !securityProperties.getJwt().isEnabled()) {
                        return chain.filter(exchange);
                    }

                    // 对于multipart请求，使用特殊的处理逻辑
                    if (isMultipartRequest(exchange)) {
                        log.debug("检测到multipart请求，使用特殊处理逻辑: {}", exchange.getRequest().getPath().value());
                        return handleMultipartAuthentication(exchange, chain);
                    }

                    // 转换请求为认证对象并执行认证
                    return performAuthentication(exchange, chain);
                });
    }

    /**
     * 执行实际的认证逻辑
     */
    private Mono<Void> performAuthentication(final ServerWebExchange exchange, final WebFilterChain chain) {
        // 凭据缺失判定必须挂在 convert() 上：只有 convert() 返回空序列才代表"未提供凭据"。
        // 若挂在外层（即包含 chain.filter(exchange) 的那个 Mono 上），由于 Mono<Void> 只
        // complete empty、永不 emit 值，认证成功的请求同样会命中该分支并写出伪 401，覆盖
        // 尚未提交的真实响应（典型表现：/v1/** 代理与流式调用恒回 AUTH_MISSING）。
        return authenticationConverter.convert(exchange)
                .switchIfEmpty(writeMissingCredentialsError(exchange, missingCredentialsMessage()))
                // 使用认证管理器进行实际认证
                .flatMap(authentication -> authenticationManager.authenticate(authentication))
                .flatMap(authenticated -> {
                    // 创建已认证的安全上下文，并在该安全上下文中继续执行过滤器链
                    SecurityContextImpl securityContext = new SecurityContextImpl(authenticated);
                    // 审计过滤器排在本过滤器之前，读不到这里的 Reactor Context，
                    // 所以把用户名放到 exchange 属性里供 ConsoleAuditWebFilter 记录操作人（#1160）
                    if (authenticated.getName() != null) {
                        exchange.getAttributes().put(SecurityUtils.USER_ID_ATTRIBUTE, authenticated.getName());
                    }
                    return chain.filter(exchange).contextWrite(
                            ReactiveSecurityContextHolder.withSecurityContext(Mono.just(securityContext)));
                })
                // 只捕获认证相关异常，其它异常放行
                .onErrorResume(throwable -> {
                    if (isAuthException(throwable)) {
                        return handleAuthenticationError(exchange, throwable);
                    }
                    return Mono.error(throwable);
                });
    }

    /**
     * 凭据缺失时的提示文案。
     *
     * <p>头名取自配置而不是写死：API Key 走 {@code SecurityProperties.ApiKey.headerName}
     * （默认 {@code X-API-Key}），JWT 走 {@code JwtConfig.jwtHeader}（默认
     * {@code X-Jairouter-Token}）。{@code Authorization} 头刻意<b>不</b>参与网关认证 ——
     * 它要原样透传给下游 AI 服务（见 {@link DefaultAuthenticationConverter} 的
     * {@code extractJwtToken} javadoc），因此文案必须点名可用的头，否则调用方按 OpenAI
     * 习惯发 {@code Authorization: Bearer ...} 只会看到 401，却不知道该换哪个头。</p>
     *
     * @return 面向客户端的中文提示
     */
    private String missingCredentialsMessage() {
        final List<String> acceptedHeaders = new ArrayList<>(2);
        if (securityProperties.getApiKey().isEnabled()) {
            acceptedHeaders.add(headNameOrFallback(
                    securityProperties.getApiKey().getHeaderName(), DEFAULT_API_KEY_HEADER));
        }
        if (securityProperties.getJwt().isEnabled()) {
            acceptedHeaders.add(headNameOrFallback(
                    securityProperties.getJwt().getJwtHeader(), DEFAULT_JWT_HEADER));
        }
        if (acceptedHeaders.isEmpty()) {
            return "请求缺少认证信息";
        }
        return "请求缺少认证信息，请通过 " + String.join(" 或 ", acceptedHeaders)
                + " 请求头提供凭据（Authorization 头不参与网关认证，原样透传给下游服务）";
    }

    /**
     * 头名为空白时回落到默认常量（理由见 {@link #DEFAULT_API_KEY_HEADER}）。
     */
    private static String headNameOrFallback(final String configured, final String fallback) {
        return configured == null || configured.isBlank() ? fallback : configured;
    }

    /**
     * 检查是否应该进行认证
     */
    private Mono<Boolean> requiresAuthentication(final ServerWebExchange exchange) {
        String path = exchange.getRequest().getPath().value();
        // 使用ExcludedPathsConfig.AUTH_EXCLUDED_PATHS判断是否需要认证
        boolean isExcluded = ExcludedPathsConfig.isAuthExcluded(path);
        log.debug("认证检查: path={}, isExcluded={}, requiresAuth={}", path, isExcluded, !isExcluded);
        // 如果路径不在排除列表中，则需要认证
        return Mono.just(!isExcluded);
    }

    /**
     * 检查是否为multipart请求
     */
    private boolean isMultipartRequest(final ServerWebExchange exchange) {
        MediaType contentType = exchange.getRequest().getHeaders().getContentType();
        return contentType != null && contentType.isCompatibleWith(MediaType.MULTIPART_FORM_DATA);
    }

    /**
     * 处理multipart请求的认证
     * 只捕获认证相关异常，其它异常放行
     *
     * <p><b>内层/外层两层 {@code onErrorResume} 的分工</b>（issue #431 取证结论）：</p>
     * <ul>
     *   <li><b>内层</b>只包住 {@code authenticationManager.authenticate(...)} 及其后续，且**包在
     *       {@code flatMap} 的映射函数内部** ⇒ {@code authenticate()} 返回 {@code Mono.error}
     *       的常规认证失败（含限流 429）在这里就被吃掉，走不到外层；</li>
     *   <li><b>外层</b>包住整条链（含 {@code authenticationConverter.convert(...)}）。它拿到
     *       认证异常只有两种情形：① {@code convert()} 自身以 {@code Mono.error} 返回认证异常；
     *       ② 内层映射函数**同步抛出**（例如 {@code authenticate()} 不是返回 {@code Mono.error}
     *       而是直接 throw）—— 此时内层 {@code onErrorResume} 根本没被装配进错误链，
     *       异常只能由外层兜底。</li>
     * </ul>
     *
     * <p>两种情形下的客户端可见结果都必须是「认证异常携带的状态」（429），因此外层的日志口径
     * 不能与内层不一致：统一交给 {@link #handleAuthenticationError} →
     * {@link #logAuthenticationFailure}（详见那里的分流规则）。</p>
     */
    private Mono<Void> handleMultipartAuthentication(final ServerWebExchange exchange, final WebFilterChain chain) {
        log.debug("开始处理multipart请求认证: {}", exchange.getRequest().getPath().value());

        // 对于multipart请求，直接从请求头中提取认证信息，避免读取请求体。
        // 凭据缺失判定同样只能挂在 convert() 上（原因见 performAuthentication），且必须用
        // Mono.defer 延迟构造：辅助方法内含"装配期不应执行"的告警与响应写入逻辑，若作为
        // switchIfEmpty 的实参被提前求值，认证成功的请求也会被打出"缺少认证信息"告警。
        return authenticationConverter.convert(exchange)
                .switchIfEmpty(writeMissingCredentialsError(exchange, missingCredentialsMessage()))
                .flatMap(authentication -> authenticationManager.authenticate(authentication)
                        .flatMap(authenticated -> continueWithSecurityContext(authenticated, exchange, chain))
                        // 只捕获认证相关异常，其它异常放行
                        .onErrorResume(throwable -> {
                            if (isAuthException(throwable)) {
                                return handleAuthenticationError(exchange, throwable);
                            }
                            return Mono.error(throwable);
                        }))
                // 只捕获认证相关异常，其它异常放行
                .onErrorResume(throwable -> {
                    if (isAuthException(throwable)) {
                        // issue #431：外层兜底不再自带一份日志。此前这里是
                        // log.error("Multipart请求认证过程中发生认证异常: {}", msg, throwable)（带栈），
                        // ① 属旧口径（429 限流被记成「认证异常」）、② 与紧接着的
                        // handleAuthenticationError 重复打印同一异常。日志口径统一由
                        // handleAuthenticationError → logAuthenticationFailure 决定：
                        // 429/限流码 ⇒ 独立文案且不带栈；其余 ⇒ 「认证失败」WARN + 栈（可诊断性不丢）。
                        return handleAuthenticationError(exchange, throwable);
                    }
                    // issue #435：文案不得含「认证异常」/「认证失败」子串 —— 按旧文案做子串匹配的
                    // 告警/统计会把非本仓异常（例如下游抛出的 ResponseStatusException(429)）误计成认证异常。
                    log.error("Multipart 请求处理中发生非认证类异常: {}", throwable.getMessage(), throwable);
                    return Mono.error(throwable);
                });
    }

    /**
     * 工具方法：判断是否为认证相关异常
     */
    private boolean isAuthException(final Throwable throwable) {
        return throwable instanceof AuthenticationException
                || throwable instanceof SecurityAuthenticationException;
    }

    /**
     * 在安全上下文中继续执行过滤器链
     * 优化版本：设置上下文后直接继续，不会重复进入认证流程
     */
    private Mono<Void> continueWithSecurityContext(
            final Authentication authenticated,
            final ServerWebExchange exchange,
            final WebFilterChain chain) {
        log.debug("设置认证上下文并继续执行过滤器链: {} - 用户: {}",
                exchange.getRequest().getPath().value(),
                authenticated.getName());

        SecurityContextImpl securityContext = new SecurityContextImpl(authenticated);
        return chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(Mono.just(securityContext)));
    }

    /**
     * 写出"缺少认证信息"的 401 响应，并返回 {@link Authentication} 型空序列.
     *
     * <p>该值作为 {@code switchIfEmpty} 的实参直接挂在 {@code convert()} 上，类型必须与
     * {@code Mono<Authentication>} 一致，故不能返回 {@code Mono<Void>}；写出 401 属订阅期
     * 副作用，空序列会让后续 {@code flatMap} 自然跳过。</p>
     *
     * <p>整体用 {@code Mono.defer} 包裹：否则 {@code switchIfEmpty} 的实参在装配期即被求值，
     * 认证成功的请求也会打出"缺少认证信息"告警。</p>
     *
     * @param message 401 错误消息（区分 multipart 与标准请求的既有文案）
     */
    private Mono<Authentication> writeMissingCredentialsError(
            final ServerWebExchange exchange, final String message) {
        return Mono.defer(() -> {
            log.warn("请求缺少认证信息: {}", exchange.getRequest().getPath().value());
            // issue #1394：缺令牌是认证失败的一种，发审计（热路径节流，不影响 401）
            auditAuthFailure(exchange, ACTION_AUTH_FAILED_MISSING_TOKEN, ErrorCode.AUTH_MISSING.code());
            return createAuthenticationErrorResponse(exchange, message, ErrorCode.AUTH_MISSING.code(),
                    HttpStatus.UNAUTHORIZED)
                    .then(Mono.<Authentication>empty());
        });
    }

    /**
     * 处理认证错误
     *
     * <p><b>本方法是认证链状态的唯一渲染点</b>（issue #404 取证结论）：{@code ApiKeyService.validateApiKey}
     * 抛出的 {@link AuthenticationException} 经 {@code CustomReactiveAuthenticationManager} 回到本过滤器、
     * 被下面的 {@code onErrorResume} 吃掉，因此 {@code /v1/**}、{@code /api/**} 与其它需认证路径的状态码
     * 都由这里决定（两个 {@code @RestControllerAdvice} 在这条链上到不了）。</p>
     *
     * <ul>
     *   <li>{@link AuthenticationException}（本仓类型，携带状态）⇒ 状态 = {@link AuthenticationException#getHttpStatus()}，
     *       于是 {@code RATE_LIMITED_API_KEY} 的 429 得以透出；</li>
     *   <li>{@link SecurityAuthenticationException}（Spring Security 类型，不携带状态）与未知异常
     *       ⇒ 固定 {@link HttpStatus#UNAUTHORIZED}（既有行为）。</li>
     * </ul>
     *
     * <p><b>两个 {@code onErrorResume}（内层与外层）都收敛到本方法</b>（issue #431）：日志口径
     * （{@link #logAuthenticationFailure}）与响应渲染（{@link #createAuthenticationErrorResponse}）
     * 各自只有一处实现，避免同一异常被打成两种口径、或写出两个错误体。</p>
     */
    private Mono<Void> handleAuthenticationError(final ServerWebExchange exchange, final Throwable throwable) {
        final String path = exchange.getRequest().getPath().value();

        String message = "认证失败";
        String errorCode = ErrorCode.AUTH_FAILED.code();
        HttpStatus status = HttpStatus.UNAUTHORIZED;

        // 根据具体异常类型提供更具体的错误信息
        if (throwable instanceof AuthenticationException authException) {
            message = authException.getMessage();
            errorCode = authException.getErrorCode();
            if (authException.getHttpStatus() != null) {
                status = authException.getHttpStatus();
            }
        } else if (throwable instanceof SecurityAuthenticationException authException) {
            message = authException.getMessage();
            errorCode = authException.getErrorCode();
        } else {
            message = "认证过程中发生未知错误";
            errorCode = ErrorCode.AUTH_ERROR.code();
        }

        // issue #1394：认证失败（非限流）发审计事件；限流拒绝不在审计面（那是限流/配额语义）。
        final boolean rateLimited = status == HttpStatus.TOO_MANY_REQUESTS
                || ErrorCode.RATE_LIMITED_API_KEY.code().equals(errorCode);
        if (!rateLimited) {
            auditAuthFailure(exchange, ACTION_AUTH_FAILED_INVALID_TOKEN, errorCode);
        }

        logAuthenticationFailure(path, status, errorCode, message, throwable);

        return createAuthenticationErrorResponse(exchange, message, errorCode, status);
    }

    /**
     * 认证失败的日志分流（issue #420 ②）.
     *
     * <p><b>为什么分流</b>：限流拒绝（{@code RATE_LIMITED_API_KEY} = 429）此前与真正的认证失败共用
     * {@code log.warn("认证失败: {}", path, throwable)}（带完整栈）⇒ ① 按该文案做的告警/统计会把**限流**
     * 计入**认证失败**、② 高频限流会按「每次一条栈」放大日志量。这是**日志口径**问题，响应体与状态码
     * 一概不受影响（状态的唯一渲染点是 {@link #createAuthenticationErrorResponse}）。</p>
     *
     * <p><b>口径</b>：限流的判据 = 状态 {@link HttpStatus#TOO_MANY_REQUESTS} <b>或</b>码为
     * {@link ErrorCode#RATE_LIMITED_API_KEY}（防「码对但状态在构造时掉了」这类半边异常仍被记成认证失败）；
     * 命中则用独立文案（点明 429 与码，**不带栈**）且仍是 {@code WARN} —— 限流尖峰对运维是可行动信号
     * （配额配置错误 / 滥用），降成 INFO/DEBUG 会把它藏起来，去掉栈即消除了放大效应。其余认证失败保持
     * 原样（同文案、同栈），既有告警口径与日志断言不变。</p>
     *
     * <p><b>新文案刻意不含「认证失败」四个字</b>：按旧文案做的告警/统计多是子串匹配，
     * 写成「非认证失败」仍会被它们命中 —— 那就等于没分流。</p>
     *
     * @param path      请求路径
     * @param status    客户端可见状态码
     * @param errorCode 错误码
     * @param message   错误消息（仅限流文案使用）
     * @param throwable 原始异常（仅非限流路径用于打印栈）
     */
    private void logAuthenticationFailure(final String path, final HttpStatus status, final String errorCode,
                                          final String message, final Throwable throwable) {
        final boolean rateLimited = status == HttpStatus.TOO_MANY_REQUESTS
                || ErrorCode.RATE_LIMITED_API_KEY.code().equals(errorCode);
        if (rateLimited) {
            log.warn("限流拒绝（429）: {} - {}: {}", path, errorCode, message);
        } else {
            log.warn("认证失败: {}", path, throwable);
        }
    }

    /**
     * 认证失败审计（issue #1394）：复用 {@link AuditEventType#SUSPICIOUS_ACTIVITY}，action 区分失败形态。
     *
     * <p><b>热路径节流</b>：每个未认证请求都会进来，同一 IP 每分钟最多一条（{@link #shouldAuditAuthFailure}），
     * 防审计洪泛。</p>
     *
     * <p><b>绝不阻断 401</b>：审计为 fire-and-forget，写入失败或抛异常一律吞掉（{@code onErrorResume} + try-catch），
     * 认证失败响应的返回路径不受影响。</p>
     */
    private void auditAuthFailure(final ServerWebExchange exchange, final String action, final String errorCode) {
        if (auditService == null) {
            return;
        }
        try {
            final String clientIp = ClientIpUtils.getClientIpAddress(exchange);
            if (!shouldAuditAuthFailure(clientIp)) {
                return;
            }
            final String path = exchange.getRequest().getPath().value();
            final SecurityAuditEvent event = SecurityAuditEvent.builder()
                    .eventType(AuditEventType.SUSPICIOUS_ACTIVITY.name())
                    .action(action)
                    .clientIp(clientIp)
                    .resource(path)
                    .success(false)
                    .failureReason(errorCode)
                    .timestamp(LocalDateTime.now())
                    .details("认证失败审计（issue #1394）：" + action)
                    .build();
            auditService.recordEvent(event)
                    .onErrorResume(e -> {
                        // 审计写入失败：降级为 debug，不影响 401
                        log.debug("认证失败审计写入失败（不影响 401）: {}", e.toString());
                        return Mono.empty();
                    })
                    .subscribe();
        } catch (RuntimeException e) {
            // 审计异常兜底：绝不影响 401
            log.debug("认证失败审计异常（不影响 401）: {}", e.toString());
        }
    }

    /**
     * 认证失败审计节流：同一 IP 在 {@link #AUTH_FAILURE_AUDIT_WINDOW_MS} 窗口内只放行一条。
     */
    private boolean shouldAuditAuthFailure(final String clientIp) {
        final long now = System.currentTimeMillis();
        final String key = (clientIp == null) ? "" : clientIp;
        final boolean[] allowed = {false};
        lastAuthFailureAuditByIp.compute(key, (k, last) -> {
            if (last == null || now - last >= AUTH_FAILURE_AUDIT_WINDOW_MS) {
                allowed[0] = true;
                return now;
            }
            return last;
        });
        // 防 map 无限增长：超过阈值时清理已过期项
        if (lastAuthFailureAuditByIp.size() > AUTH_FAILURE_AUDIT_MAX_TRACKED_IPS) {
            lastAuthFailureAuditByIp.entrySet().removeIf(e -> now - e.getValue() >= AUTH_FAILURE_AUDIT_WINDOW_MS);
        }
        return allowed[0];
    }

    /**
     * 创建认证错误响应.
     *
     * <p>按请求路径选择错误体形状：{@code /v1/messages}（含子路径）→ Anthropic 形状；
     * 其余 {@code /v1/**} → OpenAI 形状；非 {@code /v1} 路径沿用既有硬编码形状。
     * 路径判定复用 {@link V1ErrorBodyMapper}（与 {@code SecurityExceptionHandler} 同源）。</p>
     *
     * <p>状态码由调用方传入（认证异常携带的状态，见 {@link #handleAuthenticationError}）；
     * 三种形状里的 {@code type} 一律按该状态经 {@link V1ErrorBodyMapper#errorTypeOf(int)} 推导
     * —— 与 {@code /v1} 协议面映射表**同源**，不再各写一份。401 的取值仍是
     * {@code authentication_error}，因此既有 401 形状逐字节不变；429 则得到
     * {@code rate_limit_error}（issue #404：状态改了、type 必须跟着改，否则自相矛盾）。</p>
     *
     * @param exchange  当前交换对象
     * @param message   错误消息
     * @param errorCode 错误码
     * @param status    客户端可见状态码（认证异常携带；缺省为 401）
     */
    private Mono<Void> createAuthenticationErrorResponse(
            final ServerWebExchange exchange,
            final String message,
            final String errorCode,
            final HttpStatus status) {
        // 延迟到订阅时再写响应：本方法含 setStatusCode 等副作用，若在装配期被求值，
        // 会把认证成功请求的响应也改写成 401（见 handleMultipartAuthentication 注释）。
        return Mono.defer(() -> {
            ServerHttpResponse response = exchange.getResponse();

            // 检查响应是否已经提交
            if (response.isCommitted()) {
                log.warn("响应已提交，无法创建认证错误响应");
                return Mono.empty();
            }

            response.setStatusCode(status);
            // issue #686：错误体是 JSON，必须显式声明 Content-Type（此前缺失，客户端只能靠嗅探）
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            final String errorType = V1ErrorBodyMapper.errorTypeOf(status.value());
            final String path = exchange.getRequest().getPath().value();
            final String errorResponse;

            if (V1ErrorBodyMapper.isAnthropicPath(path)) {
                errorResponse = buildAnthropicAuthErrorBody(message, errorType);
            } else if (V1ErrorBodyMapper.isV1Path(path)) {
                errorResponse = buildOpenAiAuthErrorBody(errorCode, message, errorType);
            } else {
                // #1876：非 /v1 路径改由 Jackson 序列化，避免手工转义遗漏反斜杠/换行等控制字符。
                errorResponse = buildRouterAuthErrorBody(message, errorType, errorCode);
            }

            return response.writeWith(Mono.just(response.bufferFactory()
                            .wrap(errorResponse.getBytes(StandardCharsets.UTF_8))))
                    .onErrorResume(throwable -> {
                        log.error("写入认证错误响应时发生异常: {}", throwable.getMessage(), throwable);
                        return Mono.empty();
                    });
        });
    }

    /**
     * 构建 Anthropic 协议形状的认证错误体 JSON.
     *
     * @param message   错误消息
     * @param errorType 状态映射出的错误类型（401 → {@code authentication_error}，429 → {@code rate_limit_error}）
     * @return Anthropic 形状 JSON 文本
     */
    private String buildAnthropicAuthErrorBody(final String message, final String errorType) {
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "error");
        final Map<String, Object> error = new LinkedHashMap<>();
        error.put("type", errorType);
        error.put("message", message);
        body.put("error", error);
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JacksonException e) {
            log.error("序列化 Anthropic 认证错误体失败", e);
            return "{\"type\":\"error\","
                    + "\"error\":{\"type\":\"" + errorType + "\","
                    + "\"message\":\"internal serialization error\"}}";
        }
    }

    /**
     * 构建非 /v1 路径的认证错误体（Jackson 序列化，反转义/控制字符由 Jackson 负责）。
     *
     * @param message   错误消息
     * @param errorType 错误类型
     * @param errorCode 错误码
     * @return JSON 文本
     */
    private String buildRouterAuthErrorBody(final String message, final String errorType,
                                            final String errorCode) {
        try {
            // 保持既有非 /v1 错误体的字节形状（冒号/逗号后带空格），转义交给 Jackson，
            // 避免手工拼接遗漏反斜杠/换行等控制字符（#1876）。
            return "{\"error\": {\"message\": " + objectMapper.writeValueAsString(message)
                    + ", \"type\": " + objectMapper.writeValueAsString(errorType)
                    + ", \"code\": " + objectMapper.writeValueAsString(errorCode) + "}}";
        } catch (JacksonException e) {
            log.error("序列化认证错误体失败", e);
            return "{\"error\":{\"message\":\"internal serialization error\","
                    + "\"type\":\"" + errorType + "\",\"code\":\"" + errorCode + "\"}}";
        }
    }

    /**
     * 构建 OpenAI 协议形状的认证错误体 JSON.
     *
     * @param errorCode 错误码（写入 code 字段）
     * @param message   错误消息
     * @param errorType 状态映射出的错误类型（401 → {@code authentication_error}，429 → {@code rate_limit_error}）
     * @return OpenAI 形状 JSON 文本
     */
    private String buildOpenAiAuthErrorBody(final String errorCode, final String message,
                                            final String errorType) {
        final Map<String, Object> body = new LinkedHashMap<>();
        final Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", errorType);
        error.put("code", errorCode);
        body.put("error", error);
        try {
            return objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            log.error("序列化 OpenAI 认证错误体失败", e);
            return "{\"error\":{\"message\":\"internal serialization error\","
                    + "\"type\":\"" + errorType + "\",\"code\":\"INTERNAL\"}}";
        }
    }
}
