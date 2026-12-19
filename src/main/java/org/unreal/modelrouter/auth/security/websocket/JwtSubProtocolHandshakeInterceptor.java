package org.unreal.modelrouter.auth.security.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.permission.PermissionCodes;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.common.ws.WsTokenSubProtocol;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * WebSocket 握手 JWT 校验拦截器（issue #1292）。
 *
 * <p>契约见 {@link WsTokenSubProtocol}：握手携带
 * {@code Sec-WebSocket-Protocol: jairrouter.v1, bearer.<jwt>}。本拦截器在握手阶段用
 * {@link JwtTokenValidator} 校验令牌，失败一律 401 且不建立会话（fail-closed）；
 * 校验通过把用户名 / 角色 / 权限写入握手 attributes 供 handler 使用。</p>
 *
 * <p>兼容口：不带 JWT、但带 API Key 凭据（{@code X-API-Key} 等头或 {@code api_key}/
 * {@code apiKey} query）的握手不再「有凭据即放行」，而是在本拦截器内用
 * {@link ApiKeyService} 校验 Key 本身的效力，并按订阅分支要求与 REST 面对齐的读权限
 * （路由监控 {@code monitoring:routing:read}、熔断监控 {@code cb:monitoring:read}，issue #1455）。
 * 其余一律拒绝 —— 包括已废除的 {@code ?token=} /
 * {@code ?access_token=} 通道（#1292 起 query 里的凭据不再是凭据：它会随 URL 落入
 * 日志与浏览器历史，且从不被服务端信任）。</p>
 *
 * <p>拦截器恒注册（#1508）：此前类级 {@code @ConditionalOnProperty} 让它在
 * {@code jairouter.security.jwt.enabled=false} 的纯 API Key 部署下整个缺失，外层
 * 包装随之被跳过，监控分支的读权限校验不再执行。现在校验器以 {@link Nullable}
 * 注入：校验器缺席时携带 JWT 的握手一律 401 并打 warn，API Key 分支照常做效力与
 * 分支权限校验，未知/无凭据握手仍拒绝。</p>
 */
@Component
public class JwtSubProtocolHandshakeInterceptor {

    private static final Logger log = LoggerFactory.getLogger(JwtSubProtocolHandshakeInterceptor.class);

    /** 路由监控分支路径前缀，需要 {@code monitoring:routing:read}。 */
    private static final String ROUTING_BRANCH = "/ws/routing";
    /** 熔断监控分支路径前缀，需要 {@code cb:monitoring:read}。 */
    private static final String CIRCUIT_BREAKER_BRANCH = "/ws/circuit-breaker";
    /** 路由监控订阅所需的读权限（大小写/前缀归一化后比较）。 */
    private static final List<String> ROUTING_READ_PERMISSIONS = List.of(PermissionCodes.MONITORING_ROUTING_READ);
    /** 熔断监控订阅所需的读权限。 */
    private static final List<String> CIRCUIT_BREAKER_READ_PERMISSIONS = List.of(PermissionCodes.CB_MONITORING_READ);

    /** 握手 attributes 键：认证用户名。 */
    public static final String ATTR_USERNAME = "jairrouter.ws.auth.username";
    /** 握手 attributes 键：角色列表（含 {@code ROLE_} 前缀）。 */
    public static final String ATTR_ROLES = "jairrouter.ws.auth.roles";
    /** 握手 attributes 键：权限码列表（无前缀）。 */
    public static final String ATTR_PERMISSIONS = "jairrouter.ws.auth.permissions";

    /**
     * ADMIN 角色 authority：与 {@code PermissionAuthorizationManager} 的 ADMIN 直通语义保持一致。
     */
    private static final String ADMIN_ROLE_AUTHORITY = "ROLE_ADMIN";

    private final JwtTokenValidator jwtTokenValidator;
    private final SecurityProperties securityProperties;
    private final ApiKeyService apiKeyService;

    public JwtSubProtocolHandshakeInterceptor(@Nullable final JwtTokenValidator jwtTokenValidator,
                                              final SecurityProperties securityProperties,
                                              final ApiKeyService apiKeyService) {
        this.jwtTokenValidator = jwtTokenValidator;
        this.securityProperties = securityProperties;
        this.apiKeyService = apiKeyService;
    }

    /**
     * 握手前置校验。
     *
     * @param exchange   当前握手交换
     * @param handler    目标 WebSocket handler（仅透传，未使用）
     * @param attributes 握手 attributes，校验成功后写入 {@code ATTR_*} 键
     * @return {@code true} 放行握手；{@code false} 已把响应置 401，握手终止
     */
    public Mono<Boolean> beforeHandshake(final ServerWebExchange exchange,
                                         final WebSocketHandler handler,
                                         final Map<String, Object> attributes) {
        final String token = WsTokenSubProtocol.extractJwt(exchange);
        if (token != null) {
            if (!WsTokenSubProtocol.declaresSupportedProtocol(exchange)) {
                // 有凭据子协议却缺契约标识 ⇒ 不是按 #1292 契约构造的握手，拒绝
                return reject(exchange);
            }
            return validateJwt(exchange, token, attributes);
        }
        if (hasApiKeyCredentials(exchange)) {
            // #1455：API Key 握手在本拦截器内完成鉴权 + 分支权限校验，不再交给外层「已认证即放行」
            return authorizeApiKey(exchange, attributes);
        }
        return reject(exchange);
    }

    /**
     * 校验仅带 API Key 凭据的握手（#1455）。
     *
     * <p>只信任 API Key 头/query 里的原始值，用 {@link ApiKeyService#validateApiKey(String)}
     * 做一次真实校验（含吊销、过期、IP 白名单等既有语义），再按订阅分支要求对应的读权限；
     * 未知分支一律拒绝，不保留「其余放行」的口子。</p>
     */
    private Mono<Boolean> authorizeApiKey(final ServerWebExchange exchange,
                                          final Map<String, Object> attributes) {
        final String rawKey = extractApiKey(exchange);
        if (rawKey == null) {
            log.warn("WebSocket 握手携带 API Key 凭据但取不到值");
            return reject(exchange);
        }
        final String path = exchange.getRequest().getPath().value();
        final List<String> required = requiredPermissions(path);
        if (required.isEmpty()) {
            log.warn("WebSocket 握手被拒绝：未知订阅分支 {}", path);
            return reject(exchange);
        }
        return apiKeyService.validateApiKey(rawKey)
                .flatMap(apiKey -> {
                    if (!hasAnyPermission(apiKey.getPermissions(), required)) {
                        log.warn("WebSocket 握手被拒绝：API Key {} 缺少分支 {} 所需权限 {}", apiKey.getKeyId(), path, required);
                        return reject(exchange, HttpStatus.FORBIDDEN);
                    }
                    attributes.put(ATTR_USERNAME, apiKey.getKeyId() != null ? apiKey.getKeyId() : "api-key");
                    attributes.put(ATTR_ROLES, List.of());
                    attributes.put(ATTR_PERMISSIONS, apiKey.getPermissions() == null
                            ? List.of() : List.copyOf(apiKey.getPermissions()));
                    return Mono.just(true);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("WebSocket 握手被拒绝：API Key 无效");
                    return reject(exchange);
                }))
                .onErrorResume(error -> {
                    log.warn("WebSocket 握手 API Key 校验失败: {}", error.getMessage());
                    return reject(exchange);
                });
    }

    /**
     * 订阅分支所需的读权限；未知分支返回空列表（调用方据此拒绝）。
     */
    private static List<String> requiredPermissions(final String path) {
        if (path == null) {
            return List.of();
        }
        if (path.startsWith(ROUTING_BRANCH)) {
            return ROUTING_READ_PERMISSIONS;
        }
        if (path.startsWith(CIRCUIT_BREAKER_BRANCH)) {
            return CIRCUIT_BREAKER_READ_PERMISSIONS;
        }
        return List.of();
    }

    /**
     * 权限集合是否覆盖任一所需权限（忽略 {@code ROLE_} 前缀与大小写，兼容
     * {@code MONITORING_ROUTING_READ} 这类历史写法）。
     */
    private static boolean hasAnyPermission(final List<String> permissions, final List<String> required) {
        if (permissions == null || permissions.isEmpty() || required.isEmpty()) {
            return false;
        }
        return permissions.stream()
                .map(JwtSubProtocolHandshakeInterceptor::normalizePermission)
                .filter(value -> !value.isEmpty())
                .anyMatch(required.stream()
                        .map(JwtSubProtocolHandshakeInterceptor::normalizePermission)
                        .toList()::contains);
    }

    private static String normalizePermission(final String permission) {
        if (permission == null) {
            return "";
        }
        final String trimmed = permission.trim();
        final String withoutRole = trimmed.startsWith("ROLE_") ? trimmed.substring(5) : trimmed;
        return withoutRole.toLowerCase(Locale.ROOT);
    }

    /**
     * 从握手请求中取原始 API Key（头优先，其次 query），取不到返回 {@code null}。
     */
    private String extractApiKey(final ServerWebExchange exchange) {
        final String headerName = securityProperties.getApiKey().getHeaderName();
        if (headerName != null) {
            final List<String> headerValues = exchange.getRequest().getHeaders().get(headerName);
            if (headerValues != null) {
                for (String value : headerValues) {
                    if (value != null && !value.isBlank()) {
                        return value.trim();
                    }
                }
            }
        }
        for (String queryName : new String[]{"api_key", "apiKey"}) {
            final String queryValue = exchange.getRequest().getQueryParams().getFirst(queryName);
            if (queryValue != null && !queryValue.isBlank()) {
                return queryValue.trim();
            }
        }
        return null;
    }

    private Mono<Boolean> validateJwt(final ServerWebExchange exchange,
                                      final String token,
                                      final Map<String, Object> attributes) {
        if (jwtTokenValidator == null) {
            log.warn("WebSocket 握手携带 JWT 凭据，但 jairouter.security.jwt.enabled=false（无 JWT 校验器），拒绝握手");
            return reject(exchange);
        }
        return jwtTokenValidator.validateToken(token)
                .flatMap(authentication -> {
                    final String path = exchange.getRequest().getPath().value();
                    final List<String> required = requiredPermissions(path);
                    if (required.isEmpty()) {
                        log.warn("WebSocket 握手被拒绝：未知订阅分支 {}", path);
                        return reject(exchange);
                    }
                    // #1572：JWT 分支此前只校验令牌有效性，不比对手握分支所需权限，
                    // 与 API Key 分支（authorizeApiKey）和 REST 面的 URL 权限矩阵不一致。
                    final List<String> authorities = authentication.getAuthorities().stream()
                            .map(org.springframework.security.core.GrantedAuthority::getAuthority)
                            .toList();
                    final boolean admin = authorities.contains(ADMIN_ROLE_AUTHORITY);
                    final List<String> permissions = authorities.stream()
                            .filter(authority -> !authority.startsWith("ROLE_"))
                            .toList();
                    if (!admin && !hasAnyPermission(permissions, required)) {
                        log.warn("WebSocket 握手被拒绝：{} 缺少分支 {} 所需权限 {}",
                                authentication.getName(), path, required);
                        return reject(exchange, HttpStatus.FORBIDDEN);
                    }
                    populateAttributes(authentication, attributes);
                    return Mono.just(true);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("WebSocket 握手令牌校验失败：验证器返回空结果");
                    return reject(exchange);
                }))
                .onErrorResume(error -> {
                    log.warn("WebSocket 握手令牌校验失败: {}", error.getMessage());
                    return reject(exchange);
                });
    }

    private static void populateAttributes(final Authentication authentication,
                                           final Map<String, Object> attributes) {
        attributes.put(ATTR_USERNAME, authentication.getName());
        final List<String> authorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();
        attributes.put(ATTR_ROLES, authorities.stream()
                .filter(authority -> authority.startsWith("ROLE_"))
                .toList());
        attributes.put(ATTR_PERMISSIONS, authorities.stream()
                .filter(authority -> !authority.startsWith("ROLE_"))
                .toList());
    }

    /**
     * 是否携带 API Key 凭据（头或 query，按 {@code SecurityProperties} 配置判定）。
     * 只判定「带没带」，有效性由外层 Security 过滤链负责。
     */
    private boolean hasApiKeyCredentials(final ServerWebExchange exchange) {
        if (!securityProperties.getApiKey().isEnabled()) {
            return false;
        }
        final String headerName = securityProperties.getApiKey().getHeaderName();
        final List<String> headerValues = exchange.getRequest().getHeaders().get(headerName);
        if (headerValues != null && headerValues.stream().anyMatch(value -> value != null && !value.isBlank())) {
            return true;
        }
        for (String queryName : new String[]{"api_key", "apiKey"}) {
            final String queryValue = exchange.getRequest().getQueryParams().getFirst(queryName);
            if (queryValue != null && !queryValue.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static Mono<Boolean> reject(final ServerWebExchange exchange) {
        return reject(exchange, HttpStatus.UNAUTHORIZED);
    }

    private static Mono<Boolean> reject(final ServerWebExchange exchange, final HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return Mono.just(false);
    }
}
