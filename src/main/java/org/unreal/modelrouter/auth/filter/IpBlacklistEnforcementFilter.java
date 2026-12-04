package org.unreal.modelrouter.auth.filter;

import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.auth.security.service.SecurityBlacklistService;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.common.exceptionhandler.V1ErrorBodyMapper;
import org.unreal.modelrouter.common.util.ClientIpResolver;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * IP 黑名单请求拦截过滤器（issue #1342）。
 *
 * <p>挂载在 Spring Security 过滤器链的 {@code AUTHORIZATION} 之后（= 认证成功、授权通过之后、
 * 进入路由之前）。来源 IP 由 {@link ClientIpResolver} 解析（默认不信任 {@code X-Forwarded-For}，
 * 见 #151），命中 {@code security_blacklist} 的 IP 名单（{@code blacklist_type=IP}、ACTIVE、未过期）
 * 时拒绝请求（HTTP 403）并记一条审计事件。</p>
 *
 * <p><b>配置开关</b>：{@code jairouter.security.blacklist.ip-enforcement-enabled}，默认
 * {@code false}（只记录、不拦截，行为与历史版本完全一致）。开关关闭时本过滤器不做任何事，
 * 也不触发黑名单查询。</p>
 *
 * <p><b>判定范围 = 已认证请求</b>：未认证请求（匿名放行路径，如健康检查、登录、SLA 接入端点）
 * 不触发黑名单查询 —— issue #1342 明确要求「不要放在认证之前（否则未认证请求也会触发数据库
 * 查询）」，本过滤器把这条约束贯彻为「未认证请求连查询都不发生」。对应的语义边界是：
 * <strong>黑名单 IP 仍可访问匿名放行路径</strong>，但那些路径不进入路由（登录端点另有
 * 暴力破解防护，健康检查无敏感面）。</p>
 *
 * <p><b>DEVICE 维度仅记录、不参与拦截</b>：设备标识（{@code X-Device-Id} 之类请求头）可由
 * 客户端任意伪造，因此 {@code isDeviceInBlacklist} 不参与任何拦截判定。</p>
 *
 * <p><b>失败语义 = 降级不阻断</b>：黑名单判定（含缓存 miss 后的查库）异常时放行请求并打
 * WARN，不让数据库抖动把请求变成 5xx。</p>
 *
 * <p>判定查询是同步 JPA 调用，经 {@code Schedulers.boundedElastic()} 调度，不阻塞 event loop。</p>
 */
@Slf4j
public class IpBlacklistEnforcementFilter implements WebFilter {

    /**
     * 审计事件里记录的操作名（{@code security_audit.action} 列）。
     */
    private static final String ACTION_IP_BLACKLIST_BLOCKED = "IP_BLACKLIST_BLOCKED";

    private final SecurityProperties securityProperties;
    private final SecurityBlacklistService blacklistService;
    private final SecurityAuditService auditService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public IpBlacklistEnforcementFilter(
            final SecurityProperties securityProperties,
            final SecurityBlacklistService blacklistService,
            final SecurityAuditService auditService) {
        this.securityProperties = securityProperties;
        this.blacklistService = blacklistService;
        this.auditService = auditService;
    }

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final WebFilterChain chain) {
        // 开关关闭（默认）：行为与历史版本完全一致，不做任何判定、不查库
        if (!securityProperties.getBlacklist().isIpEnforcementEnabled()) {
            return chain.filter(exchange);
        }

        // 只对「已认证」请求判定：未认证请求（匿名放行路径）不触发数据库查询（issue #1342）
        // 认证主体经 Reactor Context 传播（SpringSecurityAuthenticationFilter 在认证成功后 contextWrite），
        // 此处按 WebFlux 标准姿势读取 SecurityContext。
        // 注意：下游均为 Mono<Void>（恒无元素），「未认证⇒放行」必须用 defaultIfEmpty 在元素空间
        // 表达，不能用 switchIfEmpty 挂在 Mono<Void> 上（会对已认证路径重复放行）。
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(this::isAuthenticated)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(authOpt -> authOpt
                        .map(auth -> enforceIpBlacklist(exchange, chain, auth))
                        .orElseGet(() -> chain.filter(exchange)));
    }

    /**
     * 认证主体存在且已认证（排除空认证/匿名）。
     */
    private boolean isAuthenticated(final Authentication authentication) {
        return authentication != null && authentication.isAuthenticated();
    }

    /**
     * 解析来源 IP、判定黑名单，命中则拒绝并审计；未命中放行。
     */
    private Mono<Void> enforceIpBlacklist(final ServerWebExchange exchange, final WebFilterChain chain,
                                          final Authentication auth) {
        final String clientIp = ClientIpResolver.resolve(exchange);
        if ("unknown".equals(clientIp)) {
            // 无法判定来源 IP（如 TCP 层拿不到对端地址）：无从判定即放行，与「降级不阻断」一致
            return chain.filter(exchange);
        }

        return Mono.fromSupplier(() -> blacklistService.isIpInBlacklist(clientIp))
                // 同步 JPA 判定走 boundedElastic，不阻塞 event loop
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(ex -> {
                    log.warn("IP黑名单判定异常，降级放行: ip={}, error={}", clientIp, ex.getMessage());
                    return Mono.just(false);
                })
                .flatMap(blocked -> {
                    if (!Boolean.TRUE.equals(blocked)) {
                        return chain.filter(exchange);
                    }
                    log.warn("IP黑名单拦截: ip={}, path={}", clientIp, exchange.getRequest().getPath().value());
                    return auditService.recordEvent(buildBlockedEvent(exchange, clientIp, auth.getName()))
                            .subscribeOn(Schedulers.boundedElastic())
                            .onErrorResume(ex -> {
                                // 审计失败不阻断拦截本身
                                log.warn("IP黑名单拦截的审计事件记录失败: ip={}, error={}",
                                        clientIp, ex.getMessage());
                                return Mono.empty();
                            })
                            .then(writeForbidden(exchange));
                });
    }

    /**
     * 拒绝响应（HTTP 403）：错误体形状与中央处理器一致 ——
     * {@code /v1/**} 用 {@link V1ErrorBodyMapper} 的协议形状，其余用 {@link RouterResponse} 形状。
     */
    private Mono<Void> writeForbidden(final ServerWebExchange exchange) {
        final ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        final String path = exchange.getRequest().getPath().value();
        final String message = "请求被拒绝：来源 IP 在安全黑名单中";
        final Object body = V1ErrorBodyMapper.isV1Path(path)
                ? V1ErrorBodyMapper.toErrorBody(path, HttpStatus.FORBIDDEN.value(), message,
                        ErrorCode.FORBIDDEN.name())
                : RouterResponse.error(message, ErrorCode.FORBIDDEN.name());

        final byte[] bytes = objectMapper.writeValueAsBytes(body);
        return response.writeWith(Mono.just(
                response.bufferFactory().wrap(bytes)));
    }

    /**
     * 拦截审计事件：使用独立类型 {@link AuditEventType#IP_BLACKLIST_BLOCKED}（#1396）。
     * 语义 = 来源 IP 在安全黑名单中、请求被拒绝；与「异常行为检测」分开，便于按类型统计。
     */
    private SecurityAuditEvent buildBlockedEvent(final ServerWebExchange exchange,
                                                 final String clientIp, final String userName) {
        return SecurityAuditEvent.builder()
                .eventId(UUID.randomUUID().toString())
                .eventType(AuditEventType.IP_BLACKLIST_BLOCKED.name())
                .userId(userName)
                .clientIp(clientIp)
                .userAgent(exchange.getRequest().getHeaders().getFirst(HttpHeaders.USER_AGENT))
                .timestamp(LocalDateTime.now())
                .resource(exchange.getRequest().getPath().value())
                .action(ACTION_IP_BLACKLIST_BLOCKED)
                .success(false)
                .failureReason("来源 IP 在安全黑名单中")
                .details("IP 黑名单拦截（issue #1342）：来源 IP 命中 security_blacklist 的 IP 名单，请求被拒绝")
                .build();
    }
}
