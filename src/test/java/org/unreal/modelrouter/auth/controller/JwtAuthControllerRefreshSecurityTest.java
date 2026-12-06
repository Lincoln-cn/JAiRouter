package org.unreal.modelrouter.auth.controller;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.authentication.impl.DefaultJwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.ratelimit.LoginBruteForceGuard;
import org.unreal.modelrouter.auth.security.ratelimit.LoginIpTrustDiagnostics;
import org.unreal.modelrouter.auth.security.service.AccountManager;
import org.unreal.modelrouter.auth.security.service.JwtAccountStatusVerifier;
import org.unreal.modelrouter.auth.security.service.JwtTokenRefreshService;
import org.unreal.modelrouter.auth.security.service.RolePermissionService;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.TokenRefreshRequest;
import org.unreal.modelrouter.common.exception.SecurityException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code POST /api/auth/jwt/refresh} 的「请求体令牌自证」校验链（issue #1278）。
 *
 * <p>背景：该端点在 {@code ExcludedPathsConfig.AUTH_EXCLUDED_PATHS} 与
 * {@code SecurityConfiguration} 的 permitAll 两处都豁免后，认证过滤器不再拦它 ——
 * 「controller 自行完成的四关校验」就是唯一防线，所以本测试用**真实的**
 * {@link DefaultJwtTokenValidator} + **真实的** {@link JwtTokenRefreshService}，
 * 只 mock 掉 Redis 存储（不依赖真实 Redis）与账号库（不依赖 DB）：</p>
 *
 * <ol>
 *   <li>验签 + 算法白名单 + 签发者（jjwt {@code verifyWith}/{@code requireIssuer}）；</li>
 *   <li>刷新窗口（{@code jwt.refresh-expiration-days}）；</li>
 *   <li>账号状态（{@code JwtAccountStatusVerifier}，issue #704）；</li>
 *   <li>未撤销（{@code isTokenBlacklisted}，走真实黑名单存储 Redis，issue #694）。</li>
 * </ol>
 *
 * <p>任何一关失败都必须 401 且<b>不签发任何新令牌</b>。</p>
 *
 * <p>⚠️ 「令牌类型必须是 refresh token」在本仓库没有对应物：本站是单令牌形态
 * （登录签发与刷新签发同一种 JWT，无 {@code typ} claim），前端契约就是「已过期的
 * access token 换新 token」（{@code frontend/src/utils/request.ts} 把
 * {@code /auth/jwt/refresh} 排除在 Authorization 头之外）。因此这里的「类型」防线
 * 落在「必须是本站签发、验签通过的用户 JWT」：伪造签名、错签发者、非 JWT 一律 401。</p>
 *
 * <p>⚠️ issue #1073 语义：{@code refresh-expiration-days} = 「过期后仍可续期的窗口」，
 * 所以「过期」不等于「拒绝」——过期<b>未超窗口</b>应当 200 续期，超出窗口才 401。
 * 任务书用例 2「过期 access token → 401」据此拆为「伪造签名 → 401」「过期超窗口 → 401」
 * 「过期未超窗口 → 200」三条。</p>
 *
 * @see org.unreal.modelrouter.auth.security.config.ExcludedPathsConfig
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("POST /api/auth/jwt/refresh 令牌自证校验（issue #1278）")
class JwtAuthControllerRefreshSecurityTest {

    /** HS256 要求密钥不少于 256 bit。 */
    private static final String SECRET = "jwt-refresh-security-test-secret-0123456789abcdef";
    private static final String FORGED_SECRET = "forged-signing-key-not-the-real-one-0123456789";
    private static final String ISSUER = "jairouter";
    private static final String FOREIGN_ISSUER = "someone-else";
    private static final long REFRESH_WINDOW_DAYS = 1L;
    private static final List<String> ROLES = List.of("USER");
    private static final List<String> PERMISSIONS = List.of("api:read", "model:invoke");

    /** issue #1294：刷新时重算角色/权限的默认账号（角色与 ROLES 一致）。 */
    private static final UserDetails USER_DETAILS =
            User.withUsername("alice").password("unused").authorities("USER").build();

    @Mock
    private ReactiveStringRedisTemplate redisTemplate;

    @Mock
    private ReactiveValueOperations<String, String> valueOps;

    @Mock
    private JwtAccountStatusVerifier accountStatusVerifier;

    @Mock
    private AccountManager accountManager;

    @Mock
    private RolePermissionService rolePermissionService;

    private DefaultJwtTokenValidator validator;
    private JwtTokenRefreshService tokenRefreshService;
    private JwtAuthController controller;

    @BeforeEach
    void setUp() {
        JwtConfig jwtConfig = new JwtConfig();
        jwtConfig.setEnabled(true);
        jwtConfig.setSecret(SECRET);
        jwtConfig.setIssuer(ISSUER);
        jwtConfig.setExpirationMinutes(60L);
        jwtConfig.setRefreshExpirationDays(REFRESH_WINDOW_DAYS);
        jwtConfig.setBlacklistEnabled(true);

        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.setJwt(jwtConfig);

        // 黑名单存储：默认「不在黑名单」，写入成功。各用例按需覆盖。
        lenient().when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(false));
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().when(valueOps.set(anyString(), anyString(), any(Duration.class)))
                .thenReturn(Mono.just(true));
        // 账号状态：默认可用，禁用账号用例单独覆盖
        lenient().when(accountStatusVerifier.isActive(anyString())).thenReturn(Mono.just(true));
        // issue #1294：刷新时重算角色/权限的权限来源（默认桩，个别用例覆盖）
        lenient().when(accountManager.loadUserByUsername("alice")).thenReturn(USER_DETAILS);
        lenient().when(rolePermissionService.getPermissionCodesForRoles(List.of("USER")))
                .thenReturn(PERMISSIONS);

        validator = new DefaultJwtTokenValidator(securityProperties, redisTemplate);
        ReflectionTestUtils.setField(validator, "accountStatusVerifier", accountStatusVerifier);
        ReflectionTestUtils.setField(validator, "accountManager", accountManager);
        ReflectionTestUtils.setField(validator, "rolePermissionService", rolePermissionService);

        tokenRefreshService = new JwtTokenRefreshService(validator, securityProperties);

        controller = new JwtAuthController(
                tokenRefreshService,
                accountManager,
                securityProperties,
                mock(LoginBruteForceGuard.class),
                new LoginIpTrustDiagnostics());
    }

    /** 签发一个本站格式的用户 JWT（roles + permissions claim 与生产签发一致）。 */
    private String signToken(final String secret, final String issuer, final Instant expiration) {
        return signToken(secret, issuer, expiration, ROLES, PERMISSIONS);
    }

    /** 签发携带指定 roles/permissions 声明的 JWT（issue #1294 用旧声明构造刷新输入）。 */
    private String signToken(final String secret, final String issuer, final Instant expiration,
                             final List<String> roles, final List<String> permissions) {
        return Jwts.builder()
                .subject("alice")
                .issuer(issuer)
                .issuedAt(new Date(System.currentTimeMillis() - 120_000L))
                .expiration(Date.from(expiration))
                .id(UUID.randomUUID().toString())
                .claim("userId", "alice")
                .claim("roles", roles)
                .claim("permissions", permissions)
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    private TokenRefreshRequest request(final String token) {
        TokenRefreshRequest request = new TokenRefreshRequest();
        request.setToken(token);
        return request;
    }

    private Mono<RouterResponse<JwtTokenInfo>> refresh(final TokenRefreshRequest request) {
        return controller.refreshToken(request, null);
    }

    /** 断言：以 401 + 指定语义码终止，且没有写入任何「签发/拉黑」副作用。 */
    private void expect401WithoutIssuing(final Mono<RouterResponse<JwtTokenInfo>> result,
                                         final String expectedErrorCode) {
        StepVerifier.create(result)
                .expectErrorSatisfies(ex -> {
                    org.junit.jupiter.api.Assertions.assertInstanceOf(SecurityException.class, ex,
                            "刷新失败必须以 SecurityException 语义码终止，而不是被改写成通用错误");
                    SecurityException securityEx = (SecurityException) ex;
                    assertEquals(expectedErrorCode, securityEx.getErrorCode());
                    assertEquals(org.springframework.http.HttpStatus.UNAUTHORIZED,
                            securityEx.getHttpStatus());
                })
                .verify();
        // 不签发 = 没有任何成功响应；同时没有把任何令牌写进黑名单存储
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    // ==================== 一、请求体无令牌 ====================

    @Nested
    @DisplayName("请求体无令牌 → 401，不签发")
    class MissingToken {

        @Test
        @DisplayName("token 为 null：401 TOKEN_REQUIRED，不签发")
        void nullToken_returns401() {
            expect401WithoutIssuing(refresh(request(null)), "TOKEN_REQUIRED");
        }

        @Test
        @DisplayName("token 为空白串：401 TOKEN_REQUIRED，不签发")
        void blankToken_returns401() {
            expect401WithoutIssuing(refresh(request("   ")), "TOKEN_REQUIRED");
        }
    }

    // ==================== 二、伪造签名 / 非本站签发 / 超出刷新窗口 ====================

    @Nested
    @DisplayName("验签、签发者与刷新窗口 → 401，不签发")
    class SignatureIssuerAndWindow {

        @Test
        @DisplayName("伪造签名的令牌：401，不签发")
        void forgedSignature_returns401() {
            String forged = signToken(FORGED_SECRET, ISSUER,
                    Instant.now().plusSeconds(3600L));
            expect401WithoutIssuing(refresh(request(forged)), "JWT_REFRESH_FAILED");
        }

        @Test
        @DisplayName("非本站签发（issuer 不符）的令牌：401，不签发")
        void foreignIssuer_returns401() {
            String foreign = signToken(SECRET, FOREIGN_ISSUER,
                    Instant.now().plusSeconds(3600L));
            // iss 不符由 doRefreshToken 的 catch(JwtException) 归一为 JWT_REFRESH_FAILED（仍 401、不签发）
            expect401WithoutIssuing(refresh(request(foreign)), "JWT_REFRESH_FAILED");
        }

        @Test
        @DisplayName("过期且超出刷新窗口（> refresh-expiration-days）：401 JWT_REFRESH_EXPIRED，不签发")
        void expiredBeyondWindow_returns401() {
            String stale = signToken(SECRET, ISSUER,
                    Instant.now().minus(Duration.ofDays(REFRESH_WINDOW_DAYS).plusHours(2L)));
            expect401WithoutIssuing(refresh(request(stale)), "JWT_REFRESH_EXPIRED");
        }

        @Test
        @DisplayName("损坏的令牌（非 JWT）：401，不签发")
        void garbageToken_returns401() {
            expect401WithoutIssuing(refresh(request("not-a-jwt")), "JWT_REFRESH_FAILED");
        }
    }

    // ==================== 三、已撤销（走真实黑名单存储） ====================

    @Nested
    @DisplayName("已撤销的令牌 → 401，不签发（走真实黑名单，不依赖内存 Map）")
    class RevokedToken {

        @Test
        @DisplayName("已撤销 + 已过期 + 仍在刷新窗口内：401 JWT_BLACKLISTED，不签发")
        void revokedExpiredTokenWithinWindow_returns401() {
            // 这一组合正是修复前的缺口：黑名单判定若用严格解析，过期令牌会短路放行，
            // 「已撤销但还在刷新窗口内」的令牌就能绕过黑名单换到新 token。
            String revoked = signToken(SECRET, ISSUER, Instant.now().minusSeconds(3600L));
            when(redisTemplate.hasKey(startsWith("jwt:blacklist:"))).thenReturn(Mono.just(true));

            expect401WithoutIssuing(refresh(request(revoked)), "JWT_BLACKLISTED");
        }

        @Test
        @DisplayName("已撤销 + 未过期：401 JWT_BLACKLISTED，不签发")
        void revokedValidToken_returns401() {
            String revoked = signToken(SECRET, ISSUER, Instant.now().plusSeconds(3600L));
            when(redisTemplate.hasKey(startsWith("jwt:blacklist:"))).thenReturn(Mono.just(true));

            expect401WithoutIssuing(refresh(request(revoked)), "JWT_BLACKLISTED");
        }
    }

    // ==================== 四、账号状态 ====================

    @Nested
    @DisplayName("账号被禁用 → 401，不签发（issue #704）")
    class DisabledAccount {

        @Test
        @DisplayName("账号已禁用：401，不签发")
        void disabledAccount_returns401() {
            String valid = signToken(SECRET, ISSUER, Instant.now().plusSeconds(3600L));
            when(accountStatusVerifier.isActive("alice")).thenReturn(Mono.just(false));

            expect401WithoutIssuing(refresh(request(valid)), "JWT_INVALID");
        }
    }

    // ==================== 五、合法续期 ====================

    @Nested
    @DisplayName("有效令牌 → 200，返回新令牌且权限保留")
    class ValidRefresh {

        @Test
        @DisplayName("未过期的有效令牌：200，新令牌可解析出正确权限，旧令牌进黑名单")
        void validToken_succeedsWithPermissions() {
            String valid = signToken(SECRET, ISSUER, Instant.now().plusSeconds(3600L));

            StepVerifier.create(refresh(request(valid)))
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                        String newToken = response.getData().getToken();
                        assertNotEquals(valid, newToken, "必须签发新令牌，而不是原样返回");

                        // 新令牌可解析出正确的权限（roles → ROLE_ 前缀，权限码原样）
                        Authentication auth = validator.validateToken(newToken).block();
                        List<String> authorities = auth.getAuthorities().stream()
                                .map(GrantedAuthority::getAuthority).toList();
                        assertTrue(authorities.contains("ROLE_USER"),
                                "新令牌应保留角色声明，实际: " + authorities);
                        assertTrue(authorities.contains("api:read")
                                        && authorities.contains("model:invoke"),
                                "新令牌应保留权限码声明，实际: " + authorities);
                    })
                    .verifyComplete();

            // 旧令牌必须进入真实黑名单（Redis），而不是只写内存兜底 Map
            verify(valueOps).set(startsWith("jwt:blacklist:"), eq("blacklisted"), any(Duration.class));
        }

        @Test
        @DisplayName("issue #1073：过期但仍在刷新窗口内（< refresh-expiration-days）：200 续期")
        void expiredButWithinWindow_succeeds() {
            String expiredWithinWindow = signToken(SECRET, ISSUER,
                    Instant.now().minusSeconds(3600L));

            StepVerifier.create(refresh(request(expiredWithinWindow)))
                    .assertNext(response -> assertTrue(response.isSuccess()
                                    && response.getData().getToken() != null,
                            "过期未超刷新窗口的令牌必须能续期，否则 refresh-expiration-days 形同虚设"))
                    .verifyComplete();
        }
    }

    // ==================== 六、刷新时重算角色/权限（issue #1294） ====================

    @Nested
    @DisplayName("刷新时重算角色与权限（issue #1294）")
    class RefreshRecomputesAuthorities {

        @Test
        @DisplayName("旧令牌里已被移除的角色/权限不得带进新令牌（管理员移除角色后刷新不得续权）")
        void staleClaimsAreNotCarriedOver() {
            // 旧令牌携带管理员时代的历史声明；账号当前重算结果只有 USER + PERMISSIONS
            String stale = signToken(SECRET, ISSUER, Instant.now().plusSeconds(3600L),
                    List.of("USER", "LEGACY_ADMIN"),
                    List.of("api:read", "model:invoke", "legacy:admin"));

            StepVerifier.create(refresh(request(stale)))
                    .assertNext(response -> {
                        String newToken = response.getData().getToken();
                        List<String> authorities = validator.validateToken(newToken).block()
                                .getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
                        assertTrue(authorities.contains("ROLE_USER"),
                                "新令牌应含重算角色，实际: " + authorities);
                        assertTrue(authorities.contains("api:read")
                                        && authorities.contains("model:invoke"),
                                "新令牌应含重算权限，实际: " + authorities);
                        assertFalse(authorities.contains("ROLE_LEGACY_ADMIN"),
                                "旧令牌里已被移除的角色不得延续，实际: " + authorities);
                        assertFalse(authorities.contains("legacy:admin"),
                                "旧令牌里已被移除的权限不得延续，实际: " + authorities);
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("重算后权限已清空：401，不签发新令牌")
        void clearedPermissionsRejectsRefresh() {
            when(rolePermissionService.getPermissionCodesForRoles(List.of("USER"))).thenReturn(List.of());

            String valid = signToken(SECRET, ISSUER, Instant.now().plusSeconds(3600L));
            expect401WithoutIssuing(refresh(request(valid)), "JWT_INVALID");
        }

        @Test
        @DisplayName("刷新窗口内账号被删除/禁用（账号库已查无此人）：401，不签发新令牌")
        void removedAccountRejectsRefresh() {
            // 账号状态校验仍放行（它只看状态位），但账号已从账号库消失：重算必须拒绝
            when(accountManager.loadUserByUsername("alice"))
                    .thenThrow(new UsernameNotFoundException("用户不存在或已被禁用: alice"));

            String valid = signToken(SECRET, ISSUER, Instant.now().plusSeconds(3600L));
            expect401WithoutIssuing(refresh(request(valid)), "JWT_INVALID");
        }
    }
}
