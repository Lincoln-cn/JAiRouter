package org.unreal.modelrouter.auth.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.LoginRequest;
import org.unreal.modelrouter.common.dto.LoginResponse;
import org.unreal.modelrouter.common.dto.TokenRefreshRequest;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.ratelimit.LoginBruteForceGuard;
import org.unreal.modelrouter.auth.security.ratelimit.LoginIpTrustDiagnostics;
import org.unreal.modelrouter.auth.security.service.AccountManager;
import org.unreal.modelrouter.auth.security.service.JwtTokenRefreshService;
import org.unreal.modelrouter.auth.security.service.JwtPersistenceService;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.common.util.ClientIpResolver;
import org.unreal.modelrouter.common.exception.ClientErrors;
import org.unreal.modelrouter.common.exception.SecurityException;

/**
 * JWT认证控制器
 * 提供用户登录和令牌刷新功能
 */
@Slf4j
@RestController
@RequestMapping("/api/auth/jwt")
@RequiredArgsConstructor
@Tag(name = "JWT Authentication", description = "JWT认证API")
@ConditionalOnProperty(name = "jairouter.security.jwt.enabled", havingValue = "true")
public class JwtAuthController {

    private final JwtTokenRefreshService tokenRefreshService;
    private final AccountManager accountManager;
    private final SecurityProperties securityProperties;
    private final LoginBruteForceGuard loginBruteForceGuard;

    /**
     * 登录 IP 信任诊断（#1526 方案 B）：只告警、不参与判定，因此声明为非必需依赖——
     * 手动构造本控制器的测试与旧装配不会注入它。
     */
    @Autowired(required = false)
    private LoginIpTrustDiagnostics loginIpTrustDiagnostics;

    @Autowired(required = false)
    private JwtPersistenceService jwtPersistenceService;

    /**
     * 用户登录获取JWT令牌
     */
    @PostMapping("/login")
    @Operation(summary = "用户登录", description = "使用用户名和密码登录获取JWT令牌")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "登录成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "请求参数错误"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "用户名或密码错误")
    })
    public Mono<RouterResponse<LoginResponse>> login(
            @Parameter(description = "登录请求") @RequestBody final LoginRequest request,
            final org.springframework.web.server.ServerWebExchange exchange) {

        log.info("收到用户登录请求: username={}", request.getUsername());

        final ClientIpResolver.ResolvedClientIp resolved = ClientIpResolver.resolveWithTrust(exchange);
        if (loginIpTrustDiagnostics != null) {
            loginIpTrustDiagnostics.onLoginRequest(resolved);
        }
        String clientIp = resolved.ip();
        String userAgent = exchange != null ? exchange.getRequest().getHeaders().getFirst("User-Agent") : null;

        // issue #697：先查锁定态；accountManager 的调用放进 defer，锁定期间不会碰凭据校验
        return loginBruteForceGuard.checkNotLocked(request.getUsername(), clientIp, resolved.isolatable())
                .then(Mono.defer(() -> accountManager.authenticateAndGenerateToken(
                        request.getUsername(), request.getPassword(),
                        securityProperties, clientIp, userAgent)))
                .doOnNext(token -> loginBruteForceGuard.recordSuccess(request.getUsername(), clientIp))
                .flatMap(token -> {
                    LoginResponse response = new LoginResponse();
                    response.setToken(token);
                    response.setTokenType("Bearer");
                    response.setExpiresIn(securityProperties.getJwt().getExpirationMinutes() * 60L);

                    if (jwtPersistenceService != null) {
                        log.info("保存令牌元数据到H2数据库: username={}, ip={}", request.getUsername(), clientIp);
                        return tokenRefreshService.saveTokenMetadata(
                                token, request.getUsername(),
                                userAgent, clientIp, userAgent)
                                .doOnSuccess(v -> log.info("✓ 令牌元数据已成功保存到H2数据库: username={}", request.getUsername()))
                                .then(Mono.just(RouterResponse.success(response, "登录成功")))
                                .onErrorResume(ex -> {
                                    log.error("✗ 保存令牌元数据失败: {}", ex.getMessage(), ex);
                                    return Mono.just(RouterResponse.success(response, "登录成功"));
                                });
                    } else {
                        log.warn("!!! JwtPersistenceService不可用，令牌未持久化 !!!");
                        return Mono.just(RouterResponse.success(response, "登录成功"));
                    }
                })
                .onErrorResume(ex -> {
                    if (ex instanceof ApiException apiEx
                            && ErrorCode.RATE_LIMITED_LOGIN.code().equals(apiEx.getErrorCode())) {
                        // 锁定态原样返回 429，且不计入失败次数（否则锁定会被自己的拒绝无限延长）
                        return Mono.error(apiEx);
                    }
                    loginBruteForceGuard.recordFailure(request.getUsername(), clientIp, resolved.isolatable());
                    // #1197：登录接口未认证可达，异常原文只进日志（避免账号枚举 / 连接串外泄）
                    log.warn("用户登录失败: {}", ex.getMessage(), ex);
                    return Mono.error(ClientErrors.api(ex, ErrorCode.LOGIN_FAILED, "登录失败"));
                });
    }

    /**
     * 刷新JWT令牌
     *
     * <p>issue #1278：本端点此前既不在 {@code ExcludedPathsConfig.AUTH_EXCLUDED_PATHS} 也不在
     * {@code SecurityConfiguration} 的 permitAll 清单里，{@code SpringSecurityAuthenticationFilter}
     * 在授权判定之前就以 {@code AUTH_MISSING} 写 401 —— 它要求 Authorization 头，而前端
     * {@code frontend/src/utils/request.ts} 恰恰把 {@code /auth/jwt/refresh} 排除在「带 Authorization
     * 头」之外（刷新要用<b>已过期</b>的 token 换新 token），请求根本走不到这里：前端每 30 分钟
     * 刷新必然失败并被清 token 登出，{@code jwt.refresh-expiration-days} 在 HTTP 链路上形同虚设。
     * 现两处清单同时放行该路径，令牌校验全部由本方法与刷新链自行完成，任一项失败返回
     * <b>401 且不签发任何新令牌</b>：</p>
     * <ul>
     *   <li>验签 + 算法白名单 + 签发者：jjwt {@code verifyWith} / {@code requireIssuer} 严格解析
     *       （{@code DefaultJwtTokenValidator.parseClaimsForRefresh}），不自行解析 payload；</li>
     *   <li>刷新窗口（{@code jwt.refresh-expiration-days}）：过期后超出窗口即拒；</li>
     *   <li>账号状态（issue #704）：被删除 / 被禁用的账户不得续期；</li>
     *   <li>未撤销（issue #694）：走真实黑名单存储（增强黑名单服务 / Redis），不依赖
     *       {@code JwtTokenRefreshService} 的内存兜底 Map。</li>
     * </ul>
     *
     * <p>issue #1060 的「令牌主体 == 调用者」属主比对在本形态下<b>不再适用</b>：端点现在匿名可达，
     * 调用方唯一凭据就是请求体里的令牌本身（bearer 自证），没有第二主体可比对。防「代人续期」
     * 由上述四关 + 旧令牌拉黑兜底 —— 持有他人仍在刷新窗口内的令牌即可续期，与 bearer 令牌
     * 「持有即代表本人」的既有语义一致。</p>
     */
    @PostMapping("/refresh")
    @Operation(summary = "刷新JWT令牌", description = "使用请求体里的令牌换取新JWT令牌（令牌自证，无需 Authorization 头）")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "令牌刷新成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "令牌缺失、验签失败、已被撤销、超出刷新窗口或账号不可用")
    })
    public Mono<RouterResponse<JwtTokenInfo>> refreshToken(
            @Parameter(description = "令牌刷新请求") @RequestBody final TokenRefreshRequest request,
            final org.springframework.web.server.ServerWebExchange exchange) {

        String clientIp = getClientIpAddress(exchange);
        String userAgent = exchange != null ? exchange.getRequest().getHeaders().getFirst("User-Agent") : null;

        log.debug("收到JWT令牌刷新请求: ip={}", clientIp);

        return doRefreshToken(request, clientIp, userAgent);
    }

    private Mono<RouterResponse<JwtTokenInfo>> doRefreshToken(
            final TokenRefreshRequest request,
            final String clientIp,
            final String userAgent) {
        return tokenRefreshService.refreshToken(request.getToken(), clientIp, userAgent)
                .flatMap(newToken -> {
                    JwtTokenInfo response = new JwtTokenInfo();
                    response.setToken(newToken);
                    response.setTokenType("Bearer");
                    response.setMessage("令牌刷新成功");
                    response.setTimestamp(LocalDateTime.now());

                    if (jwtPersistenceService != null) {
                        return tokenRefreshService.saveTokenOnRefreshWithContext(
                                request.getToken(), newToken,
                                userAgent, clientIp, userAgent)
                                .then(Mono.just(RouterResponse.success(response, "令牌刷新成功")))
                                .onErrorResume(ex -> {
                                    log.warn("刷新时保存令牌元数据失败: {}", ex.getMessage());
                                    return Mono.just(RouterResponse.success(response, "令牌刷新成功"));
                                });
                    } else {
                        return Mono.just(RouterResponse.success(response, "令牌刷新成功"));
                    }
                })
                .onErrorResume(ex -> {
                    if (ex instanceof SecurityException securityEx) {
                        // 刷新链已判定出具体拒绝原因（令牌不能为空 / 已被列入黑名单 / 超出刷新窗口 /
                        // 账户被禁用 / 验签与签发者不符…），语义错误码与 401 原样透传，不再被改写成
                        // 「令牌刷新失败」（issue #1073 的教训：改写后错误码与日志都失去分辨力）。
                        return Mono.error(securityEx);
                    }
                    // #1197：异常原文只进日志；未识别的失败统一 401 JWT_REFRESH_FAILED，不签发任何令牌
                    log.warn("JWT令牌刷新失败: {}", ex.getMessage(), ex);
                    return Mono.error(ClientErrors.api(ex, ErrorCode.JWT_REFRESH_FAILED, "令牌刷新失败"));
                });
    }

    private String getClientIpAddress(final org.springframework.web.server.ServerWebExchange exchange) {
        return org.unreal.modelrouter.auth.security.util.ClientIpUtils.getClientIpAddress(exchange);
    }
}
