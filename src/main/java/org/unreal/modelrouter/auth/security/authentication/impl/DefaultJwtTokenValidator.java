package org.unreal.modelrouter.auth.security.authentication.impl;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtParserBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import org.unreal.modelrouter.auth.security.model.JwtPrincipal;
import org.unreal.modelrouter.auth.security.service.AccountManager;
import org.unreal.modelrouter.auth.security.service.EnhancedJwtBlacklistService;
import org.unreal.modelrouter.auth.security.service.JwtAccountStatusVerifier;
import org.unreal.modelrouter.auth.security.service.JwtBlacklistService;
import org.unreal.modelrouter.auth.security.service.RolePermissionService;
import org.unreal.modelrouter.common.util.TokenHashUtils;
import org.unreal.modelrouter.common.exception.SecurityException;
import org.unreal.modelrouter.monitor.monitoring.security.SecurityMetrics;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JWT令牌验证器默认实现
 * 提供JWT令牌的验证、解析、刷新和黑名单管理功能
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "jairouter.security.jwt.enabled", havingValue = "true")
public class DefaultJwtTokenValidator implements JwtTokenValidator {

    private static final String BLACKLIST_KEY_PREFIX = "jwt:blacklist:";
    private static final String ROLES_CLAIM = "roles";
    private static final String PERMISSIONS_CLAIM = "permissions";
    private static final String USER_ID_CLAIM = "userId";

    /** 黑名单存储不可用后的短路窗口默认值（issue #76）。 */
    private static final long DEFAULT_DEGRADED_RETRY_INTERVAL_MILLIS = 30_000L;

    private final SecurityProperties securityProperties;
    private final ReactiveStringRedisTemplate redisTemplate;

    /** 降级告警是否已打过（issue #76：只打一次，避免每请求刷屏）。 */
    private final AtomicBoolean legacyDegradationLogged = new AtomicBoolean(false);

    /** 降级短路窗口截止时间戳；0 表示未处于降级状态。 */
    private volatile long legacyRedisRetryAfterMillis = 0L;

    // 使用增强的黑名单服务（可选依赖）
    @Autowired(required = false)
    private EnhancedJwtBlacklistService enhancedBlacklistService;

    // 按 tokenHash 维度写入的黑名单（revokeTokenByHash / 撤销刷新路径，issue #1845）
    @Autowired(required = false)
    private JwtBlacklistService jwtBlacklistService;

    /** 按哈希维度检查黑名单失败是否已告警（避免每个请求刷屏）。 */
    private final AtomicBoolean hashBlacklistFailureLogged = new AtomicBoolean(false);

    /**
     * 安全指标（issue #456）。可选依赖：单元测试直接 new 出本类时该字段为 null，埋点自动跳过。
     */
    @Autowired(required = false)
    private SecurityMetrics securityMetrics;

    /**
     * 账户状态复核器（issue #704）。验签通过不代表签发对象仍是可用账户：账户被删除/禁用后，
     * 旧令牌必须在剩余有效期内立刻失效。容器内为必需依赖（{@code @Autowired} 默认
     * {@code required=true}，缺失即启动失败）；单元测试直接 new 出本类时该字段为 null，
     * 复核会被跳过——与 {@link #enhancedBlacklistService} 同一惯例。
     */
    @Autowired
    private JwtAccountStatusVerifier accountStatusVerifier;

    /**
     * 账号加载器（issue #1294）：刷新时用于重新解析账号的最新角色与权限。
     *
     * <p>容器内必有该 Bean（{@link org.unreal.modelrouter.auth.controller.JwtAuthController}
     * 构造依赖 {@link AccountManager}，{@code jairouter.security.jwt.enabled=true} 时两者同生），
     * 因此用 {@code required=false} 只是为了单测手工 new 本类不必注入；为 null 时刷新退回
     * 「复制旧声明」语义，与 {@link #enhancedBlacklistService} 同一惯例。</p>
     */
    @Autowired(required = false)
    private AccountManager accountManager;

    /** 角色→权限码查询服务（issue #1294）：刷新时用重算出的角色换最新权限码。 */
    @Autowired(required = false)
    private RolePermissionService rolePermissionService;

    @Override
    public Mono<Authentication> validateToken(final String token) {
        // issue #456：每个受保护请求都会经过这里，是 JWT 指标的唯一天然埋点。
        final Timer.Sample sample = securityMetrics != null ? securityMetrics.startJwtValidationTimer() : null;
        // 检查令牌是否在黑名单中
        return isTokenBlacklisted(token)
            .flatMap(isBlacklisted -> {
                if (isBlacklisted) {
                    return Mono.error(new AuthenticationException("JWT令牌已被列入黑名单", ErrorCode.JWT_BLACKLISTED.code()));
                }

                try {
                    // 解析和验证JWT令牌。
                    // 过期判定由解析器负责：parseSignedClaims 在解析阶段就抛 ExpiredJwtException，
                    // 由下面的 catch 映射为 JWT_EXPIRED（issue #1073 —— 原先这里再判一次是永不执行的死分支）。
                    Claims claims = parseToken(token);

                    // 提取用户信息
                    String subject = claims.getSubject();
                    String issuer = claims.getIssuer();
                    List<String> roles = extractRoles(claims);
                    // v2.9.8 RBAC: 提取权限码声明（与 roles 声明同模式，可能缺失）
                    List<String> permissions = extractPermissions(claims);

                    LocalDateTime issuedAt = convertToLocalDateTime(claims.getIssuedAt());
                    LocalDateTime expiresAt = convertToLocalDateTime(claims.getExpiration());

                    // 创建JWT主体对象
                    JwtPrincipal principal = new JwtPrincipal(
                        subject,
                        issuer,
                        roles,
                        issuedAt,
                        expiresAt,
                        new HashMap<>(claims)
                    );

                    // 创建认证对象（角色→ROLE_ 前缀 authority，权限码→无前缀 authority）
                    JwtAuthentication authentication =
                            new JwtAuthentication(subject, token, roles, permissions);
                    authentication.setAuthenticated(true);
                    authentication.setDetails(principal);

                    // issue #704：验签 + 未过期只证明「令牌是本站签发的」，不证明「账户此刻仍可用」。
                    // 账户被删除/禁用后旧令牌必须立刻失效，而不是等 expiration-minutes 自然过期。
                    return verifyAccountActive(subject)
                            .flatMap(active -> {
                                if (!active) {
                                    log.warn("JWT令牌对应的账户不存在或已被禁用: subject={}", subject);
                                    return Mono.error(new AuthenticationException(
                                            "JWT令牌对应的账户不存在或已被禁用",
                                            ErrorCode.JWT_INVALID.code()));
                                }
                                log.debug("JWT令牌验证成功: subject={}, roles={}, permissions={}",
                                        subject, roles, permissions);
                                return Mono.just((Authentication) authentication);
                            });

                } catch (ExpiredJwtException e) {
                    // issue #1073：过期与「无效」必须是两个错误码 —— 删掉上面那段死分支后，
                    // 若落到通用 JwtException 分支，「已过期」会被报成 JWT_INVALID，
                    // 且 SecurityMetrics#recordJwtExpired 永远打不到点（见下方 doOnError）。
                    log.warn("JWT令牌已过期: {}", e.getMessage());
                    return Mono.error(new AuthenticationException("JWT令牌已过期", ErrorCode.JWT_EXPIRED.code()));
                } catch (JwtException e) {
                    log.warn("JWT令牌验证失败: {}", e.getMessage());
                    return Mono.error(new AuthenticationException(
                            "JWT令牌验证失败: " + e.getMessage(),
                            ErrorCode.JWT_INVALID.code()));
                } catch (Exception e) {
                    log.error("JWT令牌验证过程中发生错误", e);
                    return Mono.error(new AuthenticationException(
                            "JWT令牌验证过程中发生错误",
                            ErrorCode.JWT_VALIDATION_ERROR.code()));
                }
            })
            .doOnSuccess(authentication -> {
                if (securityMetrics != null) {
                    securityMetrics.recordJwtValidation(true);
                }
            })
            .doOnError(error -> {
                if (securityMetrics != null) {
                    securityMetrics.recordJwtValidation(false);
                    // 过期与无效要分开：过期数能反映 token 寿命配置是否合理
                    if (error instanceof SecurityException se
                            && ErrorCode.JWT_EXPIRED.code().equals(se.getErrorCode())) {
                        securityMetrics.recordJwtExpired();
                    }
                }
            })
            .doFinally(signal -> {
                if (securityMetrics != null && sample != null) {
                    securityMetrics.recordJwtValidationDuration(sample);
                }
            });
    }

    /**
     * 复核令牌所属账户当前是否可用（issue #704）。
     *
     * <p>拒绝时复用 {@code JWT_INVALID} 而未新增错误码：新增注册表条目会触发
     * {@code scripts/docs/check-error-codes.py} 的双向对账（必须同步 docs 的错误码主表，
     * 本批不改文档）。</p>
     *
     * <p>复核失败按 <b>fail-closed</b> 处理：宁可拒绝这次请求，也不放行一个可能已被撤销的令牌
     * （与黑名单存储不可用时的 fail-closed 口径一致）。容器外手工构造本类时复核器为 null，
     * 保持历史行为、不额外查库。</p>
     *
     * @param subject 令牌 subject
     * @return {@code true} 表示账户仍可用
     */
    private Mono<Boolean> verifyAccountActive(final String subject) {
        if (accountStatusVerifier == null) {
            return Mono.just(true);
        }
        return accountStatusVerifier.isActive(subject)
                .onErrorResume(error -> {
                    log.error("JWT令牌账户状态复核失败（按 fail-closed 拒绝）: subject={}", subject, error);
                    return Mono.error(new AuthenticationException(
                            "JWT令牌验证过程中发生错误", ErrorCode.JWT_VALIDATION_ERROR.code()));
                });
    }

    @Override
    public Mono<String> refreshToken(final String token) {
        // #694：刷新必须先过黑名单——否则已吊销但未过期的令牌仍能换出新令牌，
        // 「吊销/登出」对未过期令牌形同虚设（校验路径 :85 有这一步，刷新路径此前漏了）。
        return isTokenBlacklisted(token)
            .flatMap(isBlacklisted -> {
                if (Boolean.TRUE.equals(isBlacklisted)) {
                    log.warn("拒绝刷新：令牌已在黑名单中");
                    return Mono.error(new AuthenticationException(
                            "JWT令牌已被列入黑名单", ErrorCode.JWT_BLACKLISTED.code()));
                }
                return doRefreshToken(token);
            });
    }

    /**
     * 刷新令牌的实际实现（不含黑名单判定，判定在 {@link #refreshToken(String)}）。
     *
     * @param token 旧令牌
     * @return 新令牌
     */
    /** issue #1294：刷新时的「最新角色 + 最新权限码」重算结果。 */
    private record RolePermissionRefresh(List<String> roles, List<String> permissions) {
    }

    /**
     * issue #1294：刷新时重新解析账号的最新角色与权限，取代「旧令牌声明原样复制」。
     *
     * <p>授权判定只读令牌里的 roles/permissions，管理员移除角色后若刷新仍携带旧声明，
     * 被移除者可借反复刷新把权限无限延续（刷新窗口内可无限续期）。这里与登录签发同源：
     * 角色取 {@link AccountManager#loadUserByUsername} 的授权集，权限码取
     * {@link RolePermissionService#getPermissionCodesForRoles}；账号库访问是阻塞 JPA，
     * 放 {@link Schedulers#boundedElastic()} 上执行（issue #1296 同口径）。</p>
     *
     * <p>失败语义与刷新失败一致（401）：账号已删除/禁用（加载抛
     * {@link UsernameNotFoundException}）或重算后权限已清空，都拒绝刷新，
     * 而不是带着旧权限继续放行。</p>
     */
    private Mono<RolePermissionRefresh> recomputeRolesAndPermissions(final String subject, final Claims oldClaims) {
        if (accountManager == null || rolePermissionService == null) {
            // 手工构造（单测）时退回旧声明复制，保持既有刷新语义
            return Mono.just(new RolePermissionRefresh(extractRoles(oldClaims), extractPermissions(oldClaims)));
        }
        return Mono.fromCallable(() -> {
                    UserDetails details = accountManager.loadUserByUsername(subject);
                    List<String> freshRoles = details.getAuthorities().stream()
                            .map(GrantedAuthority::getAuthority)
                            .toList();
                    List<String> freshPermissions = rolePermissionService.getPermissionCodesForRoles(freshRoles);
                    return new RolePermissionRefresh(freshRoles, freshPermissions);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(UsernameNotFoundException.class, ex -> {
                    log.warn("拒绝刷新：账号不存在或已被禁用: subject={}", subject);
                    return new AuthenticationException(
                            "JWT令牌对应的账户不存在或已被禁用",
                            ErrorCode.JWT_INVALID.code());
                })
                .flatMap(recomputed -> {
                    if (recomputed.permissions().isEmpty()) {
                        log.warn("拒绝刷新：账号角色或权限已清空: subject={}, roles={}", subject, recomputed.roles());
                        return Mono.error(new AuthenticationException(
                                "JWT令牌对应的账户权限已清空",
                                ErrorCode.JWT_INVALID.code()));
                    }
                    return Mono.just(recomputed);
                });
    }

    private Mono<String> doRefreshToken(final String token) {
        try {
            // 解析当前令牌。
            // issue #1073：这里必须用「允许已过期」的解析入口，否则下面的窗口判断永远走不到 ——
            // jjwt 的 parseSignedClaims 在解析阶段就会校验 exp 并抛 ExpiredJwtException。
            Claims claims = parseClaimsForRefresh(token);

            // 检查是否可以刷新（通常检查是否在刷新窗口内）
            Date now = new Date();
            Date expiration = claims.getExpiration();
            long refreshWindowMs = refreshWindowMillis();

            if (now.getTime() - expiration.getTime() > refreshWindowMs) {
                return Mono.error(new AuthenticationException("JWT令牌超出刷新窗口", ErrorCode.JWT_REFRESH_EXPIRED.code()));
            }

            // 创建新令牌（#704：账户被删除/禁用后连刷新也不许通过，否则撤销窗口可被无限续期）
            final String subject = claims.getSubject();
            return verifyAccountActive(subject)
                .flatMap(active -> {
                    if (!active) {
                        log.warn("拒绝刷新：令牌对应的账户不存在或已被禁用: subject={}", subject);
                        return Mono.error(new AuthenticationException(
                                "JWT令牌对应的账户不存在或已被禁用",
                                ErrorCode.JWT_INVALID.code()));
                    }
                    // issue #1294：刷新时重新解析账号的最新角色与权限。
                    // 授权判定（PermissionAuthorizationManager）只读令牌里的 roles/permissions，
                    // 若把旧声明照搬进新令牌，管理员移除角色后被移除者可借刷新无限延续权限。
                    return recomputeRolesAndPermissions(subject, claims)
                            .flatMap(recomputed -> {
                                Map<String, Object> additionalClaims = new HashMap<>();

                                // 保留原有的自定义声明。
                                // #694：必须排除 jti —— generateToken 已经生成新的 jti，若把旧 jti 当普通声明再写一遍，
                                // 会把新令牌的 jti 覆盖回旧值：同一秒内刷新会产出与旧令牌完全相同的字符串，
                                // 而旧 jti 刚刚被拉黑 ⇒ 新令牌立刻不可用。
                                // #1294：roles/permissions 同样必须排除 —— 它们以重算值为准，
                                // 否则旧声明会经 additionalClaims 把 generateToken 写入的新值覆盖回去。
                                claims.forEach((key, value) -> {
                                    if (!key.equals("sub") && !key.equals("iss")
                                            && !key.equals("exp") && !key.equals("iat")
                                            && !key.equals("nbf") && !key.equals("jti")
                                            && !key.equals(ROLES_CLAIM) && !key.equals(PERMISSIONS_CLAIM)) {
                                        additionalClaims.put(key, value);
                                    }
                                });
                                additionalClaims.put(PERMISSIONS_CLAIM, recomputed.permissions());

                                // 将旧令牌加入黑名单，然后签发新令牌
                                return blacklistToken(token)
                                        .then(Mono.fromCallable(() ->
                                                generateToken(subject, recomputed.roles(), additionalClaims)));
                            });
                })
                .doOnSuccess(refreshed -> {
                    if (securityMetrics != null) {
                        securityMetrics.recordJwtRefresh();
                    }
                });

        } catch (AuthenticationException e) {
            // 本类已判定出具体原因的拒绝（签发者不匹配、超出刷新窗口等）原样透传：
            // 放进下面的通用分支会被改写成「刷新失败」，错误码与日志都失去分辨力（issue #1073）。
            return Mono.error(e);
        } catch (JwtException e) {
            log.warn("JWT令牌刷新失败: {}", e.getMessage());
            // #1877：底层解析异常信息不透传给客户端，避免暴露 jjwt 实现细节。
            return Mono.error(new AuthenticationException(
                    "JWT令牌刷新失败",
                    ErrorCode.JWT_REFRESH_FAILED.code()));
        } catch (Exception e) {
            log.error("JWT令牌刷新过程中发生错误", e);
            return Mono.error(new AuthenticationException("JWT令牌刷新过程中发生错误", ErrorCode.JWT_REFRESH_ERROR.code()));
        }
    }

    @Override
    public Mono<Boolean> isTokenBlacklisted(final String token) {
        if (!securityProperties.getJwt().isBlacklistEnabled()) {
            return Mono.just(false);
        }

        try {
            // issue #1845：校验链必须同时校验 hash 维度——revokeTokenByHash 写入的是
            // TokenHashUtils 的 SHA-256 hex 黑名单键，而增强黑名单按 jti / extractTokenId 存取，
            // 只看 jti 维度会让按 hash 撤销的令牌继续通过校验。两个维度取并集。
            return checkTokenHashBlacklisted(token)
                .flatMap(hashBlacklisted -> {
                    if (Boolean.TRUE.equals(hashBlacklisted)) {
                        return Mono.just(true);
                    }
                    return checkTokenIdOrRedisBlacklisted(token);
                });
        } catch (IllegalArgumentException e) {
            // #1513：这里的兜底同样要走 failClosed —— 否则黑名单存储异常时
            // 无论配置如何都把令牌当作「不在黑名单」放行，failClosed 形同虚设。
            boolean failClosed = isBlacklistFailClosedWhenUnavailable();
            log.error("检查JWT令牌黑名单状态时发生严重错误: {}（failClosed={}）", e.getMessage(), failClosed, e);
            return Mono.just(failClosed);
        }
    }

    /**
     * 按 tokenHash 维度查询黑名单（issue #1845）。
     *
     * <p>撤销写入方（{@code JwtTokenManagementService#revokeTokenByHash}、{@code JwtTokenRefreshService}
     * 的撤销路径）用的是 {@link TokenHashUtils#hashToken(String)} 的 SHA-256 十六进制哈希，与
     * {@link #extractTokenId(String)} 返回的 jti / Base64 哈希不是同一套键。查询可能落到同步阻塞的
     * {@code StoreManager}，因此订阅到 boundedElastic，避免占用 Netty 事件循环。</p>
     */
    private Mono<Boolean> checkTokenHashBlacklisted(final String token) {
        if (jwtBlacklistService == null) {
            return Mono.just(false);
        }
        final String tokenHash = TokenHashUtils.hashToken(token);
        return Mono.defer(() -> jwtBlacklistService.isBlacklisted(tokenHash))
            .subscribeOn(Schedulers.boundedElastic())
            .doOnNext(isBlacklisted -> {
                hashBlacklistFailureLogged.set(false);
                if (isBlacklisted) {
                    log.warn("令牌在按哈希维度的黑名单中被发现: tokenHash={}", tokenHash);
                }
            })
            .onErrorResume(ex -> {
                boolean failClosed = isBlacklistFailClosedWhenUnavailable();
                if (hashBlacklistFailureLogged.compareAndSet(false, true)) {
                    log.error("按哈希维度检查JWT黑名单失败（后续同类失败降为 DEBUG）: tokenHash={}, failClosed={}, error={}",
                            tokenHash, failClosed, ex.getMessage());
                } else {
                    log.debug("按哈希维度检查JWT黑名单仍失败: tokenHash={}, failClosed={}, error={}",
                            tokenHash, failClosed, ex.getMessage());
                }
                return Mono.just(failClosed);
            });
    }

    /**
     * 原校验链（jti 维度的增强黑名单，或从 Redis 降级到旧的 jti/Base64 哈希键）。
     */
    private Mono<Boolean> checkTokenIdOrRedisBlacklisted(final String token) {
        try {
            // 优先使用增强的黑名单服务
            if (enhancedBlacklistService != null) {
                String tokenId = extractTokenId(token);
                return enhancedBlacklistService.isBlacklisted(tokenId)
                    .doOnNext(isBlacklisted -> {
                        if (isBlacklisted) {
                            log.warn("令牌在增强黑名单中被发现: tokenId={}", tokenId);
                        }
                    });
            }

            // 降级到原有的Redis检查
            // issue #1278：必须用「允许已过期」的 parseClaimsForRefresh —— 黑名单判定不能因为
            // 令牌已过期就短路放行：「已撤销 + 已过期 + 仍在刷新窗口内」的令牌会绕过黑名单直接
            // 续期（parseToken 过期即抛 ExpiredJwtException，落到下面 catch 的「出错时默认不在
            // 黑名单中」）。验签与签发者校验仍然严格（parseClaimsForRefresh 只容忍 exp 过期）。
            Claims claims = parseClaimsForRefresh(token);
            String jti = claims.getId();

            if (jti == null) {
                // 如果没有JTI，使用令牌的哈希值
                jti = calculateTokenHash(token);
            }

            final String finalJti = jti; // 创建final变量供lambda使用
            String blacklistKey = BLACKLIST_KEY_PREFIX + finalJti;

            // 存储已判定不可用时短路，避免每个请求都付一次连接超时（issue #76）
            if (System.currentTimeMillis() < legacyRedisRetryAfterMillis) {
                boolean failClosed = isBlacklistFailClosedWhenUnavailable();
                log.debug("黑名单存储处于降级短路窗口，跳过 Redis 查询: jti={}, failClosed={}",
                        finalJti, failClosed);
                // failClosed=false：历史行为，短路窗口内放行；true：按黑名单拒绝（issue #118）
                return Mono.just(failClosed);
            }

            return redisTemplate.hasKey(blacklistKey)
                .doOnNext(isBlacklisted -> {
                    if (isBlacklisted) {
                        log.warn("令牌在Redis黑名单中被发现: jti={}", finalJti);
                    }
                })
                // 查询成功即证明存储可用：清除降级状态，恢复后重新生效
                .doOnNext(ignored -> clearLegacyDegradation())
                .onErrorResume(ex -> {
                    legacyRedisRetryAfterMillis =
                            System.currentTimeMillis() + DEFAULT_DEGRADED_RETRY_INTERVAL_MILLIS;
                    boolean failClosed = isBlacklistFailClosedWhenUnavailable();
                    // 降级语义必须让运维可见，但只在首次明确告警，其后降为 DEBUG
                    // （原实现每个请求打两条 ERROR，会掩盖真正的鉴权失败——issue #76）
                    if (legacyDegradationLogged.compareAndSet(false, true)) {
                        log.error("JWT 黑名单校验已降级：黑名单存储不可达，failClosed={}，"
                                + "撤销/登出的令牌在存储恢复前{}，存在安全风险。error={}, jti={}",
                                failClosed,
                                failClosed ? "会被拦截（当前按黑名单拒绝）" : "不会被拦截",
                                ex.getMessage(), finalJti);
                    } else {
                        log.debug("黑名单存储仍不可用，继续降级放行: jti={}, failClosed={}, error={}",
                                finalJti, failClosed, ex.getMessage());
                    }
                    // 默认允许（failClosed=false，降级已在首次告警中说明）；
                    // failClosed=true 时按黑名单拒绝（issue #118）
                    return Mono.just(failClosed);
                });

        } catch (Exception e) {
            // #1513：这里的兜底同样要走 failClosed —— 否则黑名单存储异常时
            // 无论配置如何都把令牌当作「不在黑名单」放行，failClosed 形同虚设。
            boolean failClosed = isBlacklistFailClosedWhenUnavailable();
            log.error("检查JWT令牌黑名单状态时发生严重错误: {}（failClosed={}）", e.getMessage(), failClosed, e);
            return Mono.just(failClosed);
        }
    }

    /**
     * 黑名单存储恢复可用时清除降级状态（幂等）.
     */
    private void clearLegacyDegradation() {
        legacyRedisRetryAfterMillis = 0L;
        if (legacyDegradationLogged.compareAndSet(true, false)) {
            log.info("JWT 黑名单存储已恢复，Redis 黑名单校验重新生效");
        }
    }

    @Override
    public Mono<Void> blacklistToken(final String token) {
        if (!securityProperties.getJwt().isBlacklistEnabled()) {
            return Mono.empty();
        }

        return Mono.fromCallable(() -> {
            try {
                // issue #1318：必须用「容忍过期」的 parseClaimsForRefresh —— 拉黑恰恰发生在
                // 「已过期但仍在刷新窗口内」的续期链路上，用 parseToken 会在这里抛
                // ExpiredJwtException，旧令牌于是永远进不了黑名单、可被反复续期换新。
                // 验签与签发者校验仍然严格（parseClaimsForRefresh 只容忍 exp 过期）。
                Claims claims = parseClaimsForRefresh(token);

                // issue #1318：黑名单条目必须活到「刷新窗口」结束 —— 过期令牌在窗口内仍可换出
                // 新令牌（issue #1073），若 TTL 只算 exp-now，过期令牌的 TTL 立即归零 ⇒ 拉黑等于没拉黑。
                Date expiration = claims.getExpiration();
                long ttlSeconds = (expiration.getTime() + refreshWindowMillis()
                        - System.currentTimeMillis()) / 1000;

                if (ttlSeconds <= 0) {
                    // 令牌连刷新窗口都已走完：既不能校验通过、也不能续期，确实无需拉黑
                    log.debug("令牌已过期且超出刷新窗口，无需加入黑名单");
                    return Mono.<Void>empty();
                }

                // 优先使用增强的黑名单服务
                if (enhancedBlacklistService != null) {
                    String tokenId = extractTokenId(token);
                    return enhancedBlacklistService.addToBlacklist(tokenId, ttlSeconds)
                        .flatMap(success -> {
                            if (success) {
                                log.info("令牌已通过增强服务加入黑名单: tokenId={}, ttl={}s", tokenId, ttlSeconds);
                                return Mono.<Void>empty();
                            }
                            // #1279：黑名单写入失败必须让调用方看见，不得返回成功
                            log.error("通过增强服务加入黑名单失败: tokenId={}", tokenId);
                            return Mono.error(blacklistWriteFailure());
                        })
                        .onErrorMap(ex -> ex instanceof SecurityException ? ex
                                : blacklistWriteFailure());
                }

                // 降级到原有的Redis方式
                String jti = claims.getId();
                if (jti == null) {
                    jti = calculateTokenHash(token);
                }

                final String finalJti = jti; // 创建final变量供lambda使用
                String blacklistKey = BLACKLIST_KEY_PREFIX + finalJti;

                return redisTemplate.opsForValue()
                    .set(blacklistKey, "blacklisted", Duration.ofSeconds(ttlSeconds))
                    .flatMap(success -> {
                        if (success) {
                            log.info("令牌已通过Redis加入黑名单: jti={}, ttl={}s", finalJti, ttlSeconds);
                            return Mono.<Void>empty();
                        }
                        // #1279：黑名单写入失败必须让调用方看见，不得返回成功
                        log.error("通过Redis加入黑名单失败: jti={}", finalJti);
                        return Mono.error(blacklistWriteFailure());
                    })
                    .onErrorMap(ex -> ex instanceof SecurityException ? ex
                            : blacklistWriteFailure());

            } catch (ExpiredJwtException e) {
                // issue #1318：走到这里只可能是 parseClaimsForRefresh 都取不到载荷（claims == null），
                // 无法计算 TTL，跳过是唯一选择；「过期但仍在刷新窗口内」的正常情况已在上面拉黑。
                log.debug("令牌载荷不可用，无法加入黑名单: {}", e.getMessage());
                return Mono.<Void>empty();
            } catch (Exception e) {
                // #1279：解析失败即撤销失败，不再静默吞掉
                log.error("将JWT令牌加入黑名单时发生错误: {}", e.getMessage(), e);
                return Mono.<Void>error(blacklistWriteFailure());
            }
        }).flatMap(mono -> mono);
    }

    /** #1279：黑名单写入失败的统一错误（TOKEN_REVOKE_FAILED，controller 沿用该失败形状）。 */
    private SecurityException blacklistWriteFailure() {
        return new SecurityException("将令牌加入黑名单失败",
                ErrorCode.TOKEN_REVOKE_FAILED.code(), ErrorCode.TOKEN_REVOKE_FAILED.status());
    }

    @Override
    public Mono<String> extractUserId(final String token) {
        return Mono.fromCallable(() -> {
            try {
                Claims claims = parseToken(token);
                String userId = claims.get(USER_ID_CLAIM, String.class);

                if (userId == null) {
                    userId = claims.getSubject(); // 如果没有userId声明，使用subject
                }

                return userId;

            } catch (JwtException e) {
                throw new AuthenticationException(
                        "无法从JWT令牌中提取用户ID: " + e.getMessage(),
                        ErrorCode.JWT_USER_ID_EXTRACTION_FAILED.code());
            }
        });
    }

    /**
     * 提取用户ID（容忍令牌已过期）——撤销链路专用（issue #1318）。
     *
     * <p>用户要撤掉的往往正是「已过期但仍在刷新窗口内」的令牌，而 {@link #extractUserId(String)}
     * 走严格解析、过期即抛 {@link ExpiredJwtException}，会让这类撤销在取属主/审计的一步就失败。
     * 本方法改用 {@link #parseClaimsForRefresh(String)}：<strong>只容忍 {@code exp} 过期</strong>，
     * 验签与签发者校验依旧严格 —— 伪造令牌拿不到属主，安全底线不放宽。</p>
     */
    @Override
    public Mono<String> extractUserIdAllowExpired(final String token) {
        return Mono.fromCallable(() -> {
            try {
                Claims claims = parseClaimsForRefresh(token);
                String userId = claims.get(USER_ID_CLAIM, String.class);

                if (userId == null) {
                    userId = claims.getSubject(); // 如果没有userId声明，使用subject
                }

                return userId;

            } catch (JwtException e) {
                throw new AuthenticationException(
                        "无法从JWT令牌中提取用户ID: " + e.getMessage(),
                        ErrorCode.JWT_USER_ID_EXTRACTION_FAILED.code());
            }
        });
    }

    /**
     * 提取 jti（容忍令牌已过期）——撤销链路专用（issue #1301）。
     *
     * <p>管理员撤销「无法得到属主」的令牌时，用「含有效 jti」作为令牌可解析的判据；
     * 验签、签发者校验与 {@link #extractUserIdAllowExpired(String)} 一致，只容忍 {@code exp} 过期。</p>
     */
    @Override
    public Mono<String> extractJtiAllowExpired(final String token) {
        return Mono.fromCallable(() -> {
            try {
                Claims claims = parseClaimsForRefresh(token);
                return claims.getId();

            } catch (JwtException e) {
                throw new AuthenticationException(
                        "无法从JWT令牌中提取jti: " + e.getMessage(),
                        ErrorCode.JWT_USER_ID_EXTRACTION_FAILED.code());
            }
        });
    }

    /**
     * 生成新的JWT令牌（使用JJWT 0.12.x API）
     */
    public String generateToken(
            final String subject, final List<String> roles,
            final Map<String, Object> additionalClaims) {
        Date now = new Date();
        Date expiration = new Date(now.getTime() 
        + Duration.ofMinutes(securityProperties.getJwt().getExpirationMinutes()).toMillis());

        JwtBuilder builder = Jwts.builder()
            .subject(subject)
            .issuer(securityProperties.getJwt().getIssuer())
            // issue #1521：签发端写入受众，校验端据此拒绝「给别的系统签的令牌」
            .audience().add(securityProperties.getJwt().getAudience()).and()
            .issuedAt(now)
            .expiration(expiration)
            .id(UUID.randomUUID().toString()) // 设置JTI用于黑名单管理
            .claim(ROLES_CLAIM, roles)
            .signWith(getSigningKey());

        // 添加额外的声明
        if (additionalClaims != null) {
            additionalClaims.forEach(builder::claim);
        }

        return builder.compact();
    }

    /**
     * 解析JWT令牌
     */
    private Claims parseToken(final String token) {
        final JwtConfig jwtConfig = securityProperties.getJwt();
        final JwtParserBuilder parser = Jwts.parser()
            .verifyWith(getSigningKey())
            // 签发端始终写入 iss（见 generateToken / AccountManager）；解析端强制校验（issue #117）
            .requireIssuer(jwtConfig.getIssuer());
        // issue #1521：严格模式下无 aud 也拒；默认模式下只拒绝「aud 存在但不匹配」
        if (jwtConfig.isRequireAudience()) {
            parser.requireAudience(jwtConfig.getAudience());
        }
        final Claims claims = parser.build().parseSignedClaims(token).getPayload();
        if (!jwtConfig.isRequireAudience()) {
            verifyAudienceWhenPresent(claims, jwtConfig.getAudience());
        }
        return claims;
    }

    /**
     * 令牌带了 aud 就必须包含期望值（issue #1521）。
     *
     * <p>不带 aud 的令牌按「升级前的存量令牌」放行，由 {@code require-audience} 开关决定是否收紧。</p>
     */
    private void verifyAudienceWhenPresent(final Claims claims, final String expectedAudience) {
        final Set<String> audiences = claims.getAudience();
        if (audiences == null || audiences.isEmpty()
                || expectedAudience == null || expectedAudience.isBlank()) {
            return;
        }
        if (!audiences.contains(expectedAudience)) {
            log.warn("拒绝令牌：受众不匹配: expected={}, actual={}", expectedAudience, audiences);
            throw new JwtException("JWT令牌受众不匹配");
        }
    }

    /**
     * 为刷新场景解析令牌：把「令牌已过期」当作可接受状态。
     *
     * <p>issue #1073：{@link #parseToken(String)} 底层是 jjwt 的 {@code parseSignedClaims}，
     * 它在解析阶段就校验 {@code exp} 并抛 {@link ExpiredJwtException}，于是刷新路径上
     * 「过期未超窗口仍可续期」的判断永远不可达、{@code refresh-expiration-days} 形同摆设。
     * 这里捕获该异常并继续使用它携带的载荷：签名此时已由 jjwt 严格校验通过，
     * 剩下的有效期判断交给调用方（{@code doRefreshToken} 的窗口判断）。</p>
     *
     * <p><strong>issuer 必须在这里复核</strong>：{@code ExpiredJwtException} 可能在任何一项
     * claim 校验的中途抛出，不能假设 {@code requireIssuer(...)} 已经执行过；
     * 若不复核，一枚「用正确密钥签发、issuer 却不对」的过期令牌就能借刷新路径绕过 issuer 校验。</p>
     *
     * <p>除「已过期」之外的一切失败（签名不符、结构损坏）仍按原样抛出。</p>
     */
    private Claims parseClaimsForRefresh(final String token) {
        try {
            return parseToken(token);
        } catch (ExpiredJwtException expired) {
            final Claims claims = expired.getClaims();
            if (claims == null) {
                throw expired;
            }
            final String expectedIssuer = securityProperties.getJwt().getIssuer();
            final String actualIssuer = claims.getIssuer();
            if (expectedIssuer != null && !expectedIssuer.equals(actualIssuer)) {
                log.warn("拒绝刷新：令牌已过期且签发者不匹配: expected={}, actual={}", expectedIssuer, actualIssuer);
                throw new AuthenticationException("JWT令牌签发者不匹配", ErrorCode.JWT_INVALID.code());
            }
            // issue #1521：过期令牌同样要复核受众，否则可借刷新路径绕过 aud 校验
            try {
                final String expectedAudience = securityProperties.getJwt().getAudience();
                final Set<String> audiences = claims.getAudience();
                final boolean missing = audiences == null || audiences.isEmpty();
                if ((missing && securityProperties.getJwt().isRequireAudience())
                        || (!missing && expectedAudience != null
                            && !expectedAudience.isBlank() && !audiences.contains(expectedAudience))) {
                    log.warn("拒绝刷新：令牌受众不匹配: expected={}, actual={}", expectedAudience, audiences);
                    throw new AuthenticationException("JWT令牌受众不匹配", ErrorCode.JWT_INVALID.code());
                }
            } catch (AuthenticationException ex) {
                throw ex;
            }
            return claims;
        }
    }

    /**
     * 刷新窗口（毫秒）：{@code refresh-expiration-days} 的毫秒值。
     *
     * <p>issue #1318：该窗口决定「过期令牌还能续期多久」，黑名单条目的 TTL 必须覆盖到窗口
     * 结束（{@code blacklistToken}），否则过期令牌在整个窗口内都能绕过黑名单反复续期。</p>
     */
    private long refreshWindowMillis() {
        return Duration.ofDays(securityProperties.getJwt().getRefreshExpirationDays()).toMillis();
    }

    /**
     * 黑名单存储不可用时是否拒绝令牌（fail-closed）。默认 false 保持历史放行语义（issue #118）。
     */
    private boolean isBlacklistFailClosedWhenUnavailable() {
        return securityProperties.getJwt().isBlacklistFailClosedWhenUnavailable();
    }

    /**
     * 获取签名密钥
     */
    private SecretKey getSigningKey() {
        String secret = securityProperties.getJwt().getSecret();
        if (secret == null || secret.trim().isEmpty()) {
            throw new IllegalStateException("JWT签名密钥未配置");
        }

        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        return Keys.hmacShaKeyFor(keyBytes);
    }

    /**
     * 从Claims中提取角色列表
     */
    @SuppressWarnings("unchecked")
    private List<String> extractRoles(final Claims claims) {
        Object rolesObj = claims.get(ROLES_CLAIM);

        if (rolesObj instanceof List) {
            return (List<String>) rolesObj;
        } else if (rolesObj instanceof String) {
            return Arrays.asList(((String) rolesObj).split(","));
        } else {
            return new ArrayList<>();
        }
    }

    /**
     * 从Claims中提取权限码列表（v2.9.8 RBAC）
     *
     * <p>与 extractRoles 同模式：兼容 List 与逗号分隔字符串两种形态；
     * 旧版本签发的令牌无 permissions 声明时返回空列表。
     */
    @SuppressWarnings("unchecked")
    private List<String> extractPermissions(final Claims claims) {
        Object permissionsObj = claims.get(PERMISSIONS_CLAIM);

        if (permissionsObj instanceof List) {
            return (List<String>) permissionsObj;
        } else if (permissionsObj instanceof String) {
            return Arrays.asList(((String) permissionsObj).split(","));
        } else {
            return new ArrayList<>();
        }
    }

    /**
     * 将Date转换为LocalDateTime
     */
    private LocalDateTime convertToLocalDateTime(final Date date) {
        if (date == null) {
            return null;
        }
        return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    /**
     * 提取令牌ID（用于黑名单）
     */
    private String extractTokenId(final String token) {
        try {
            // issue #1318：必须用「容忍过期」的 parseClaimsForRefresh —— 黑名单键取 jti，
            // 而拉黑与查询都发生在「令牌已过期但仍在刷新窗口内」的场景。若这里退回哈希键，
            // 同一枚令牌未过期时以 jti 入黑名单、过期后却按哈希键查询 ⇒ 查不到自己那条记录，
            // 已撤销的过期令牌仍能续期。验签与签发者校验仍然严格。
            Claims claims = parseClaimsForRefresh(token);
            String jti = claims.getId();

            if (jti != null && !jti.trim().isEmpty()) {
                return jti.trim();
            }

            // 如果没有JTI，使用令牌的哈希值
            return calculateTokenHash(token);

        } catch (Exception e) {
            log.warn("提取令牌ID失败，使用哈希值: {}", e.getMessage());
            return calculateTokenHash(token);
        }
    }

    /**
     * 计算令牌哈希值
     */
    private String calculateTokenHash(final String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception ex) {
            log.warn("计算令牌SHA-256哈希失败，使用简单哈希: {}", ex.getMessage());
            return String.valueOf(token.hashCode());
        }
    }
}
