package org.unreal.modelrouter.auth.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.BatchRevokeResult;
import org.unreal.modelrouter.common.dto.BatchTokenRevokeRequest;
import org.unreal.modelrouter.common.dto.JwtApiResponse;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.PagedResult;
import org.unreal.modelrouter.common.dto.TokenRevokeRequest;
import org.unreal.modelrouter.common.dto.TokenStatus;
import org.unreal.modelrouter.common.dto.TokenValidationRequest;
import org.unreal.modelrouter.common.dto.TokenValidationResponse;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.service.JwtTokenRefreshService;
import org.unreal.modelrouter.auth.security.service.JwtPersistenceService;
import org.unreal.modelrouter.auth.security.service.JwtCleanupService;
import org.unreal.modelrouter.auth.security.service.JwtTokenManagementService;
import org.unreal.modelrouter.auth.security.service.JwtTokenQueryService;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Map;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.common.exception.ClientErrors;

/**
 * JWT令牌管理控制器
 * 提供令牌撤销、验证、查询等管理功能的REST API
 * 
 * @see JwtAuthController 认证相关功能（登录、刷新）
 */
@Slf4j
@RestController
@RequestMapping("/api/auth/jwt")
@RequiredArgsConstructor
@Tag(name = "JWT Token Management", description = "JWT令牌管理API")
@ConditionalOnProperty(name = "jairouter.security.jwt.enabled", havingValue = "true")
public class JwtTokenController {

    private final JwtTokenRefreshService tokenRefreshService;
    private final JwtTokenValidator jwtTokenValidator;

    @Autowired(required = false)
    private JwtPersistenceService jwtPersistenceService;

    @Autowired(required = false)
    private JwtCleanupService jwtCleanupService;

    @Autowired(required = false)
    private JwtTokenManagementService jwtTokenManagementService;

    @Autowired(required = false)
    private JwtTokenQueryService jwtTokenQueryService;

    // #1248：validate 必须保持匿名（前端未登录时也用它判断本地令牌），
    // 于是它天然是「令牌有效性探针」。这里按来源 IP 计失败次数并在越阈值时熔断 + 留痕。
    @Autowired(required = false)
    private org.unreal.modelrouter.auth.security.ratelimit.JwtValidateProbeGuard jwtValidateProbeGuard;

    @jakarta.annotation.PostConstruct
    public void init() {
        log.info("=== JwtTokenController initialized ===");
        log.info("JwtPersistenceService available: {}", jwtPersistenceService != null);
        log.info("JwtCleanupService available: {}", jwtCleanupService != null);
        log.info("JwtTokenManagementService available: {}", jwtTokenManagementService != null);
    }

    /**
     * 撤销JWT令牌
     */
    @PostMapping("/revoke")
    @Operation(summary = "撤销JWT令牌", description = "将指定的JWT令牌加入黑名单")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "令牌撤销成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "请求参数错误"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    // #696：授权不再依赖请求体自报的 userId —— 它与被撤销的令牌无关，填成自己即可通过。
    // 真正的属主判定在方法体里按「令牌自身的属主」做，见 assertTokenOwnership(...)。
    @PreAuthorize("isAuthenticated()")
    public Mono<RouterResponse<JwtApiResponse>> revokeToken(
            @Parameter(description = "令牌撤销请求") @RequestBody final TokenRevokeRequest request,
            final Authentication authentication) {

        log.debug("收到JWT令牌撤销请求: user={}, targetToken={}",
                authentication != null ? authentication.getName() : "anonymous",
                request.getToken() != null
                        ? request.getToken().substring(0, Math.min(10, request.getToken().length())) + "..."
                        : "tokenHash");

        // 检查是否是tokenHash（通常是Base64编码，长度较短）还是完整token
        String tokenToRevoke = request.getToken();
        boolean isTokenHash = tokenToRevoke != null && !tokenToRevoke.contains(".") && tokenToRevoke.length() < 100;
        
        // #696：撤销动作惰性构造 —— 属主校验不通过时，连「查哈希 / 更新状态」都不应发生
        Mono<Void> revokeMono = Mono.defer(() -> {
            if (isTokenHash) {
                // 直接使用tokenHash进行撤销
                if (jwtTokenManagementService == null) {
                    // issue #1301：持久化管理服务未启用时按哈希撤销不可能生效，
                    // 原先返回 Mono.empty() 会让接口报「令牌撤销成功」而什么都没撤销（假成功）
                    return Mono.error(new IllegalStateException("令牌持久化管理服务未启用，无法按哈希撤销"));
                }
                return jwtTokenManagementService.revokeTokenByHash(tokenToRevoke, request.getReason(),
                        authentication != null ? authentication.getName() : "system");
            }
            // 使用完整token进行撤销
            return tokenRefreshService.revokeToken(tokenToRevoke)
                    .then(jwtTokenManagementService != null
                            ? jwtTokenManagementService.updateTokenStatus(tokenToRevoke, TokenStatus.REVOKED,
                                    request.getReason() != null ? request.getReason() : "手动撤销",
                                    authentication != null ? authentication.getName() : "system")
                            : Mono.empty());
        });

        // #696：先按目标令牌自身的属主判权（ADMIN 放行；非 ADMIN 只能撤本人令牌）
        return assertTokenOwnership(tokenToRevoke, authentication)
                .then(revokeMono)
                .then(Mono.fromCallable(() -> {
                    JwtApiResponse response = new JwtApiResponse();
                    response.setSuccess(true);
                    response.setMessage("令牌撤销成功");
                    response.setTimestamp(LocalDateTime.now());

                    return RouterResponse.success(response, "令牌撤销成功");
                }))
                .onErrorResume(ex -> {
                    // #696：属主校验失败必须原样以 403 返回，不能被下面改写成 500 TOKEN_REVOKE_FAILED；
                    // #1301：同理，无法解析目标令牌的 400 INVALID_TOKEN_ID 也必须原样透传
                    if (ex instanceof ApiException apiEx
                            && apiEx.getStatus() != null
                            && apiEx.getStatus().is4xxClientError()) {
                        return Mono.error(apiEx);
                    }
                    // #1197：异常原文只进日志；此前这里创建的 JwtApiResponse 从未被返回，一并删除
                    log.warn("JWT令牌撤销失败: {}", ex.getMessage(), ex);

                    return Mono.error(ClientErrors.api(ex, ErrorCode.TOKEN_REVOKE_FAILED, "令牌撤销失败"));
                });
    }

    /**
     * 校验调用者有权撤销目标令牌（#696）。
     *
     * <p>旧实现把属主校验写进 {@code @PreAuthorize}：{@code hasRole('ADMIN') or
     * authentication.name == #request.userId}。其中 {@code userId} 是请求体里自报的字段，
     * 与真正被撤销的 {@code token} 毫无关系 —— 填成自己即可通过，能否拉黑他人令牌只取决于
     * 是否拿到了对方的令牌（tokenHash 形态同理）。</p>
     *
     * <p>现在一律以<b>令牌自身的属主</b>为准：ADMIN 可撤销任意令牌；其余主体只能撤销
     * 本人令牌；属主解析不出来（令牌畸形、持久化里查不到、服务不可用）时一律拒绝，
     * 不放行也不 500。</p>
     *
     * @param tokenOrHash 完整 JWT 或 tokenHash（Base64，无 {@code .} 且短于 100 字符）
     * @param authentication 当前认证主体
     * @return 允许时完成于空；否则以 {@code FORBIDDEN} 终止
     */
    private Mono<Void> assertTokenOwnership(final String tokenOrHash, final Authentication authentication) {
        if (isAdmin(authentication)) {
            // issue #1301：管理员也不再对「无法解析的令牌」无条件放行 —— 这类令牌谁的属性都定位不到，
            // 撤销必然什么都不发生，若照常返回「令牌撤销成功」就是假成功。可解析性判定见 assertTokenResolvable。
            return assertTokenResolvable(tokenOrHash);
        }
        final String caller = authentication != null ? authentication.getName() : null;
        return resolveTokenOwner(tokenOrHash)
                .defaultIfEmpty("")
                .flatMap(owner -> isSameOwner(owner, caller)
                        ? Mono.<Void>empty()
                        : Mono.error(ApiException.of(ErrorCode.FORBIDDEN.code(),
                                "只能撤销本人令牌：目标令牌的属主与当前主体不一致")));
    }

    /**
     * 校验待撤销令牌「可解析」（issue #1301）。
     *
     * <p>管理员可撤销任意用户的令牌，但目标必须是<b>能定位的令牌</b>：tokenHash 能在持久化记录里
     * 找到，或完整 JWT 能解析出属主（userId/subject）或有效 jti。既非 jti 也拿不到属主的令牌
     * 无法定位要撤销的对象（撤销必然什么都不发生），此时返回明确的 {@code 400 INVALID_TOKEN_ID}
     * 而不是「令牌撤销成功」的假成功响应。</p>
     *
     * @param tokenOrHash 完整 JWT 或 tokenHash
     * @return 可解析时完成于空；否则以 {@code INVALID_TOKEN_ID}（400）终止
     */
    private Mono<Void> assertTokenResolvable(final String tokenOrHash) {
        if (tokenOrHash == null || tokenOrHash.isBlank()) {
            return Mono.error(ApiException.of(ErrorCode.INVALID_TOKEN_ID.code(),
                    "令牌为空，无法定位要撤销的令牌"));
        }
        final boolean isTokenHash = !tokenOrHash.contains(".") && tokenOrHash.length() < 100;
        final Mono<String> locatable;
        if (isTokenHash) {
            // tokenHash 只能靠持久化记录定位
            locatable = jwtPersistenceService != null
                    ? nullSafe(jwtPersistenceService.findByTokenHash(tokenOrHash).map(JwtTokenInfo::getUserId))
                    : Mono.empty();
        } else {
            // 完整 JWT：属主或 jti 之一存在即视为可定位
            locatable = nullSafe(jwtTokenValidator.extractUserIdAllowExpired(tokenOrHash))
                    .switchIfEmpty(nullSafe(jwtTokenValidator.extractJtiAllowExpired(tokenOrHash)));
        }
        return locatable.hasElement()
                .flatMap(has -> has
                        ? Mono.<Void>empty()
                        : Mono.error(ApiException.of(ErrorCode.INVALID_TOKEN_ID.code(),
                                "无法解析出待撤销令牌的属主或 jti，无法定位要撤销的令牌")))
                .onErrorResume(ex -> ex instanceof ApiException apiEx
                        ? Mono.error(apiEx)
                        : Mono.error(ApiException.of(ErrorCode.INVALID_TOKEN_ID.code(),
                                "待撤销令牌无法解析，无法定位要撤销的令牌")));
    }

    /**
     * 包装可能为 {@code null} 的 Mono（Mockito 未打桩的 mock 方法返回 null，不能直接接操作符）。
     */
    private static Mono<String> nullSafe(final Mono<String> mono) {
        return mono == null ? Mono.empty() : mono;
    }

    /**
     * 解析目标令牌的属主（用户 ID）。
     *
     * @param tokenOrHash 完整 JWT 或 tokenHash
     * @return 属主；解析不出或解析失败时为空
     */
    private Mono<String> resolveTokenOwner(final String tokenOrHash) {
        if (tokenOrHash == null || tokenOrHash.isBlank()) {
            return Mono.empty();
        }
        final Mono<String> owner;
        final boolean isTokenHash = !tokenOrHash.contains(".") && tokenOrHash.length() < 100;
        if (isTokenHash) {
            // tokenHash 无法从令牌本身解析 subject，只能回查持久化记录
            owner = jwtPersistenceService != null
                    ? jwtPersistenceService.findByTokenHash(tokenOrHash).map(JwtTokenInfo::getUserId)
                    : Mono.empty();
        } else {
            // issue #1318：属主判定也要容忍过期 —— 待撤销的令牌常是「已过期但仍在刷新窗口内」，
            // 严格 extractUserId 抛错会落回「属主为空 ⇒ 拒绝」，用户就撤不掉自己的过期令牌。
            // 只容忍 exp 过期：伪造/畸形令牌仍解析不出属主，照旧拒绝（安全底线不放宽）。
            owner = jwtTokenValidator.extractUserIdAllowExpired(tokenOrHash);
        }
        return owner.onErrorResume(ex -> {
            // 令牌畸形 / 已过期 / 服务不可用时不算通过，落回「属主为空 ⇒ 拒绝」
            log.warn("无法解析待撤销令牌的属主，按拒绝处理（#696）: {}", ex.getMessage());
            return Mono.empty();
        });
    }

    /**
     * 主体名与令牌属主是否一致。
     */
    private static boolean isSameOwner(final String owner, final String caller) {
        return caller != null && !caller.isBlank() && caller.equals(owner);
    }

    /**
     * 当前主体是否管理员。
     */
    private static boolean isAdmin(final Authentication authentication) {
        return authentication != null
                && authentication.getAuthorities() != null
                && authentication.getAuthorities().stream()
                        .anyMatch(granted -> "ROLE_ADMIN".equals(granted.getAuthority()));
    }

    /**
     * 批量撤销JWT令牌（issue #1297）
     *
     * <p>等待全部令牌撤销完成后才返回，响应体携带聚合摘要
     * （{@link BatchRevokeResult}：total/succeeded/failed/failures）：
     * 全部成功返回摘要；部分失败返回摘要并在 failures 里逐条留痕；
     * 全部失败返回 {@code BATCH_TOKEN_REVOKE_FAILED} 错误，不得吞错假成功。</p>
     */
    @PostMapping("/revoke/batch")
    @Operation(summary = "批量撤销JWT令牌", description = "批量将多个JWT令牌加入黑名单，等待全部完成后返回聚合摘要（total/succeeded/failed/failures）")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "批量撤销完成（全部成功，或部分失败时返回失败留痕摘要）"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "请求参数错误或全部令牌撤销失败"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @PreAuthorize("hasRole('ADMIN')")
    public Mono<RouterResponse<BatchRevokeResult>> revokeTokensBatch(
            @Parameter(description = "批量令牌撤销请求") @RequestBody final BatchTokenRevokeRequest request,
            final Authentication authentication) {

        log.debug("收到批量JWT令牌撤销请求: user={}, tokenCount={}",
                authentication != null ? authentication.getName() : "anonymous",
                request.getTokens().size());

        // 检查是否是tokenHash还是完整token
        boolean areTokenHashes = request.getTokens().stream()
                .allMatch(token -> token != null && !token.contains(".") && token.length() < 100);
        
        Mono<BatchRevokeResult> batchRevokeMono;
        if (areTokenHashes) {
            // 批量撤销tokenHash；管理服务缺失时如实记为全部失败（issue #1297：不得吞错假成功）
            batchRevokeMono = jwtTokenManagementService != null
                    ? jwtTokenManagementService.batchRevokeTokensByHash(request.getTokens(), request.getReason(),
                            authentication != null ? authentication.getName() : "system")
                    : Mono.just(BatchRevokeResult.allFailed(request.getTokens().size(), "令牌管理服务未启用"));
        } else {
            // 批量撤销完整token（撤销本体 = 黑名单；持久化状态同步的失败保留原语义只记日志）
            batchRevokeMono = tokenRefreshService.revokeTokens(request.getTokens())
                    .flatMap(revokeResult -> jwtTokenManagementService != null
                            ? jwtTokenManagementService
                                    .batchUpdateTokenStatus(request.getTokens(), TokenStatus.REVOKED,
                                            request.getReason() != null ? request.getReason() : "批量撤销",
                                            authentication != null ? authentication.getName() : "system")
                                    .thenReturn(revokeResult)
                            : Mono.just(revokeResult));
        }
        
        return batchRevokeMono
                .flatMap(result -> {
                    if (result.getTotal() > 0 && result.getSucceeded() == 0) {
                        // issue #1297：全部失败不得假成功
                        log.warn("批量JWT令牌撤销全部失败: total={}, failures={}", result.getTotal(), result.getFailures());
                        return Mono.error(ClientErrors.api(
                                new IllegalStateException("批量撤销全部失败"),
                                ErrorCode.BATCH_TOKEN_REVOKE_FAILED,
                                String.format("批量撤销失败：0/%d个令牌撤销成功", result.getTotal())));
                    }
                    String message = result.getFailed() > 0
                            ? String.format("批量撤销完成：成功%d个，失败%d个", result.getSucceeded(), result.getFailed())
                            : String.format("成功撤销%d个令牌", result.getSucceeded());
                    return Mono.just(RouterResponse.success(result, message));
                })
                .onErrorResume(ex -> {
                    // #1197：异常原文只进日志
                    log.warn("批量JWT令牌撤销失败: {}", ex.getMessage(), ex);

                    return Mono.error(ClientErrors.api(
                            ex, ErrorCode.BATCH_TOKEN_REVOKE_FAILED, "批量撤销失败"));
                });
    }

    /**
     * 验证JWT令牌
     */
    @PostMapping("/validate")
    @Operation(summary = "验证JWT令牌", description = "检查JWT令牌的有效性")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "令牌验证完成"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "请求参数错误")
    })
    public Mono<RouterResponse<TokenValidationResponse>> validateToken(
            @Parameter(description = "令牌验证请求") @RequestBody final TokenValidationRequest request,
            final org.springframework.web.server.ServerWebExchange exchange) {

        log.debug("收到JWT令牌验证请求");

        final String validateClientIp = exchange == null ? null : getClientIpAddress(exchange);
        // #1248：同一来源短时间内连续失败到阈值后直接拒绝，让批量试令牌不再是零成本。
        // 契约不变（仍然匿名），只是把「无条件可探测」收紧为「有限次可探测」。
        if (jwtValidateProbeGuard != null && jwtValidateProbeGuard.isBlocked(validateClientIp)) {
            return Mono.error(org.unreal.modelrouter.common.exception.ApiException.of(
                    ErrorCode.RATE_LIMIT_EXCEEDED.code(),
                    "令牌验证失败次数过多，请稍后再试",
                    ErrorCode.RATE_LIMIT_EXCEEDED.status()));
        }

        return tokenRefreshService.isTokenValid(request.getToken())
                .flatMap(isValid -> {
                    if (isValid) {
                        // 令牌基本有效，进一步检查持久化状态
                        return (jwtTokenQueryService != null
                                ? jwtTokenQueryService.checkTokenPersistenceStatus(request.getToken())
                                : Mono.just(true))
                                .flatMap(persistenceValid -> {
                                    if (persistenceValid) {
                                        // 令牌有效，提取用户信息
                                        return jwtTokenValidator.extractUserId(request.getToken())
                                                .map(userId -> {
                                                    TokenValidationResponse response = new TokenValidationResponse();
                                                    response.setValid(true);
                                                    response.setUserId(userId);
                                                    response.setMessage("令牌有效");
                                                    response.setTimestamp(LocalDateTime.now());

                                                    return RouterResponse.success(response, "令牌有效");
                                                });
                                    } else {
                                        // 持久化状态显示令牌无效
                                        if (jwtValidateProbeGuard != null) {
                                            jwtValidateProbeGuard.recordFailure(validateClientIp, "persistence-invalid");
                                        }
                                        TokenValidationResponse response = new TokenValidationResponse();
                                        response.setValid(false);
                                        response.setMessage("令牌已被撤销或过期");
                                        response.setTimestamp(LocalDateTime.now());

                                        return Mono.just(RouterResponse.success(response, "令牌已被撤销或过期"));
                                    }
                                });
                    } else {
                        // 令牌无效
                        if (jwtValidateProbeGuard != null) {
                            jwtValidateProbeGuard.recordFailure(validateClientIp, "invalid");
                        }
                        TokenValidationResponse response = new TokenValidationResponse();
                        response.setValid(false);
                        response.setMessage("令牌无效或已被撤销");
                        response.setTimestamp(LocalDateTime.now());

                        return Mono.just(RouterResponse.success(response, "令牌无效或已被撤销"));
                    }
                })
                .onErrorResume(ex -> {
                    // #1197：校验失败的原文只进日志（JWT 内部细节不外显）
                    log.warn("JWT令牌验证失败: {}", ex.getMessage(), ex);
                    if (jwtValidateProbeGuard != null) {
                        jwtValidateProbeGuard.recordFailure(validateClientIp, "error");
                    }

                    TokenValidationResponse response = new TokenValidationResponse();
                    response.setValid(false);
                    response.setMessage("令牌验证失败");
                    response.setTimestamp(LocalDateTime.now());

                    return Mono.just(RouterResponse.success(response, "令牌验证失败"));
                });
    }

    /**
     * 获取黑名单统计信息
     */
    @GetMapping("/blacklist/stats")
    @Operation(summary = "获取黑名单统计", description = "获取JWT令牌黑名单的统计信息")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "统计信息获取成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @PreAuthorize("hasRole('ADMIN')")
    public Mono<RouterResponse<Map<String, Object>>> getBlacklistStats(final Authentication authentication) {

        log.debug("收到黑名单统计信息请求: user={}",
                authentication != null ? authentication.getName() : "anonymous");

        return tokenRefreshService.getBlacklistStats()
                .flatMap(stats -> {
                    // 如果持久化服务可用，添加持久化统计信息
                    if (jwtPersistenceService != null && jwtTokenQueryService != null) {
                        return jwtTokenQueryService.enhanceBlacklistStats(stats)
                                .map(enhancedStats -> RouterResponse.success(enhancedStats, "获取黑名单统计信息成功"));
                    } else {
                        return Mono.just(RouterResponse.success(stats, "获取黑名单统计信息成功"));
                    }
                })
                .onErrorResume(ex -> {
                    log.warn("获取黑名单统计信息失败: {}", ex.getMessage());
                    return Mono.error(ApiException.of(ErrorCode.BLACKLIST_STATS_FAILED.code(), "获取黑名单统计信息失败"));
                });
    }

    // ========================================
    // 新增的令牌管理API端点 (Task 7.1)
    // ========================================

    /**
     * 获取令牌列表
     */
    @GetMapping("/tokens")
    @Operation(summary = "获取令牌列表", description = "分页获取JWT令牌列表，支持按用户ID和状态过滤")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "令牌列表获取成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "请求参数错误"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @PreAuthorize("hasRole('ADMIN') or (hasRole('USER') and #userId == authentication.name)")
    public Mono<RouterResponse<PagedResult<JwtTokenInfo>>> getTokens(
            @Parameter(description = "页码，从0开始")
            @RequestParam(defaultValue = "0") final int page,
            @Parameter(description = "页大小")
            @RequestParam(defaultValue = "20") final int size,
            @Parameter(description = "用户ID过滤")
            @RequestParam(required = false) final String userId,
            @Parameter(description = "令牌状态过滤")
            @RequestParam(required = false) final TokenStatus status,
            final Authentication authentication) {

        log.debug("收到获取令牌列表请求: user={}, page={}, size={}, userId={}, status={}",
                authentication != null ? authentication.getName() : "anonymous", page, size, userId, status);

        // 检查服务可用性
        if (jwtPersistenceService == null) {
            return Mono.error(ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "令牌持久化服务未启用"));
        }

        // 参数验证
        if (page < 0) {
            return Mono.error(ApiException.of(ErrorCode.INVALID_PAGE.code(), "页码不能小于0"));
        }
        if (size <= 0 || size > 100) {
            return Mono.error(ApiException.of(ErrorCode.INVALID_SIZE.code(), "页大小必须在1-100之间"));
        }

        // 根据过滤条件获取令牌列表
        Mono<PagedResult<JwtTokenInfo>> resultMono;
        
        if (userId != null && !userId.trim().isEmpty()) {
            // 按用户ID过滤
            resultMono = jwtPersistenceService.findTokensByUserId(userId.trim(), page, size)
                    .flatMap(tokens -> {
                        // 如果指定了状态过滤，进一步过滤
                        final java.util.List<JwtTokenInfo> filteredTokens = status != null 
                                ? tokens.stream()
                                    .filter(token -> status.equals(token.getStatus()))
                                    .toList()
                                : tokens;
                        
                        // 计算总数（简化实现，实际应该在服务层优化）
                        return jwtPersistenceService.countActiveTokens()
                                .map(totalCount -> new PagedResult<>(filteredTokens, page, size, totalCount));
                    });
        } else {
            // 获取所有令牌
            resultMono = jwtPersistenceService.findAllTokens(page, size)
                    .flatMap(tokens -> {
                        // 如果指定了状态过滤，进一步过滤
                        final java.util.List<JwtTokenInfo> filteredTokens = status != null 
                                ? tokens.stream()
                                    .filter(token -> status.equals(token.getStatus()))
                                    .toList()
                                : tokens;
                        
                        // 计算总数
                        Mono<Long> countMono = status != null 
                                ? jwtPersistenceService.countTokensByStatus(status)
                                : jwtPersistenceService.countActiveTokens();
                        
                        return countMono.map(totalCount -> new PagedResult<>(filteredTokens, page, size, totalCount));
                    });
        }

        return resultMono
                .map(result -> RouterResponse.success(result, "令牌列表获取成功"))
                .onErrorResume(ex -> {
                    log.warn("获取令牌列表失败: {}", ex.getMessage(), ex);
                    return Mono.error(ClientErrors.api(ex, ErrorCode.GET_TOKENS_FAILED, "获取令牌列表失败"));
                });
    }

    /**
     * 获取令牌详情
     */
    @GetMapping("/tokens/{tokenId}")
    @Operation(summary = "获取令牌详情", description = "根据令牌ID获取JWT令牌的详细信息")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "令牌详情获取成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "令牌不存在"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @PreAuthorize("hasRole('ADMIN')")
    public Mono<RouterResponse<JwtTokenInfo>> getTokenDetails(
            @Parameter(description = "令牌ID") @PathVariable final String tokenId,
            final Authentication authentication) {

        log.debug("收到获取令牌详情请求: user={}, tokenId={}",
                authentication != null ? authentication.getName() : "anonymous", tokenId);

        // 检查服务可用性
        if (jwtPersistenceService == null) {
            return Mono.error(ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "令牌持久化服务未启用"));
        }

        // 参数验证
        if (tokenId == null || tokenId.trim().isEmpty()) {
            return Mono.error(ApiException.of(ErrorCode.INVALID_TOKEN_ID.code(), "令牌ID不能为空"));
        }

        return jwtPersistenceService.findByTokenId(tokenId.trim())
                .map(tokenInfo -> RouterResponse.success(tokenInfo, "令牌详情获取成功"))
                .switchIfEmpty(Mono.error(ApiException.of(ErrorCode.TOKEN_NOT_FOUND.code(), "令牌不存在")))
                .onErrorResume(ex -> {
                    log.warn("获取令牌详情失败: tokenId={}, error={}", tokenId, ex.getMessage(), ex);
                    return Mono.error(ClientErrors.api(
                            ex, ErrorCode.GET_TOKEN_DETAILS_FAILED, "获取令牌详情失败"));
                });
    }

    /**
     * 手动清理过期令牌
     */
    @PostMapping("/cleanup")
    @Operation(summary = "手动清理过期令牌", description = "手动触发清理过期的JWT令牌和黑名单条目")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "清理操作完成"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "清理操作失败")
    })
    @PreAuthorize("hasRole('ADMIN')")
    public Mono<RouterResponse<JwtCleanupService.CleanupResult>> cleanupExpiredTokens(
            final Authentication authentication) {

        log.debug("收到手动清理过期令牌请求: user={}",
                authentication != null ? authentication.getName() : "anonymous");

        // 检查服务可用性
        if (jwtCleanupService == null) {
            return Mono.error(ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "令牌清理服务未启用"));
        }

        return jwtCleanupService.performFullCleanup()
                .map(result -> {
                    String message = String.format(
                "清理完成，删除了%d个过期令牌和%d个过期黑名单条目",
                result.getRemovedTokens(), result.getRemovedBlacklistEntries());
                    return RouterResponse.success(result, message);
                })
                .onErrorResume(ex -> {
                    // #1197：异常原文只进日志；此前构造的 failedResult 从未被返回，一并删除
                    log.warn("手动清理过期令牌失败: {}", ex.getMessage(), ex);

                    return Mono.error(ClientErrors.api(ex, ErrorCode.CLEANUP_FAILED, "清理操作失败"));
                });
    }

    /**
     * 获取清理统计信息
     */
    @GetMapping("/cleanup/stats")
    @Operation(summary = "获取清理统计信息", description = "获取JWT令牌清理操作的统计信息")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "清理统计信息获取成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @PreAuthorize("hasRole('ADMIN')")
    public Mono<RouterResponse<JwtCleanupService.CleanupStats>> getCleanupStats(final Authentication authentication) {

        log.debug("收到获取清理统计信息请求: user={}",
                authentication != null ? authentication.getName() : "anonymous");

        // 检查服务可用性
        if (jwtCleanupService == null) {
            return Mono.error(ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "令牌清理服务未启用"));
        }

        return jwtCleanupService.getCleanupStats()
                .map(stats -> RouterResponse.success(stats, "清理统计信息获取成功"))
                .onErrorResume(ex -> {
                    log.warn("获取清理统计信息失败: {}", ex.getMessage(), ex);
                    return Mono.error(ClientErrors.api(
                            ex, ErrorCode.GET_CLEANUP_STATS_FAILED, "获取清理统计信息失败"));
                });
    }

    // ========================================
    // 辅助方法
    // ========================================



    /**
     * 获取客户端IP地址
     */
    private String getClientIpAddress(final org.springframework.web.server.ServerWebExchange exchange) {
        return org.unreal.modelrouter.auth.security.util.ClientIpUtils.getClientIpAddress(exchange);
    }
}