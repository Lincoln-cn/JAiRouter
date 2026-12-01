package org.unreal.modelrouter.auth.security.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.authentication.impl.DefaultJwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.SecurityException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * issue #1279：JWT 令牌撤销在黑名单存储故障时仍报成功。
 *
 * <p>修复前 {@code JwtTokenRefreshService.revokeToken} 用
 * {@code onErrorResume(ex -> Mono.empty())} 把黑名单存储写入失败转成成功（接口 200「令牌撤销成功」），
 * 而 {@code DefaultJwtTokenValidator.blacklistToken} 对「写入返回 false」「同步异常」也都静默放行，
 * 于是刷新链路「先拉黑旧令牌、再签发新令牌」在写入失败时照样签发新令牌，吊销被完全抵消。</p>
 *
 * <p>四条断言：</p>
 * <ul>
 *   <li>(a) 黑名单存储抛异常/返回错误时，{@code revokeToken} 的 Mono 以错误结束（两种故障形态都覆盖）；</li>
 *   <li>(b) 黑名单写入失败时，刷新不得签发新令牌；</li>
 *   <li>(c) 正常路径仍能撤销成功并签发新令牌（回归保护）；</li>
 *   <li>(d) 不适用 —— 按 issue 建议 2 的删除路线，内存黑名单已整体删除
 *       （真实鉴权路径从未读它，保留即假兜底；本地兜底由 {@code EnhancedJwtBlacklistService.localBlacklistCache}
 *       承担且真实鉴权可读）。</li>
 * </ul>
 *
 * <p>另覆盖 Redis 降级分支（无增强服务时）「写入返回 false」必须报错。全部用 Mockito mock
 * {@code EnhancedJwtBlacklistService} / {@code ReactiveStringRedisTemplate}，不起 Redis。</p>
 */
@DisplayName("#1279 撤销/刷新失败必须让调用方看见")
class JwtRevocationFailureTest {

    private static final String SECRET = "test-secret-key-for-jwt-refresh-min-32-chars";
    private static final String ISSUER = "jairouter-test";

    private SecurityProperties securityProperties;
    private EnhancedJwtBlacklistService blacklistService;
    private DefaultJwtTokenValidator validator;
    private JwtTokenRefreshService tokenRefreshService;
    private SecretKey key;

    @BeforeEach
    void setUp() {
        JwtConfig jwtConfig = new JwtConfig();
        jwtConfig.setEnabled(true);
        jwtConfig.setSecret(SECRET);
        jwtConfig.setIssuer(ISSUER);
        jwtConfig.setExpirationMinutes(30L);
        jwtConfig.setRefreshExpirationDays(7L);
        jwtConfig.setBlacklistEnabled(true);
        securityProperties = new SecurityProperties();
        securityProperties.setJwt(jwtConfig);

        blacklistService = Mockito.mock(EnhancedJwtBlacklistService.class);
        validator = new DefaultJwtTokenValidator(securityProperties, null);
        ReflectionTestUtils.setField(validator, "enhancedBlacklistService", blacklistService);
        tokenRefreshService = new JwtTokenRefreshService(validator, securityProperties);
        key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("(a) 黑名单存储以 Mono.error 故障时，revokeToken 必须以错误结束")
    void revokeTokenFailsWhenBlacklistStorageErrors() {
        when(blacklistService.addToBlacklist(anyString(), anyLong()))
                .thenReturn(Mono.error(new RuntimeException("Redis connection failed")));

        StepVerifier.create(tokenRefreshService.revokeToken(token()))
                .expectErrorMatches(throwable -> isRevokeFailure(throwable))
                .verify();
    }

    @Test
    @DisplayName("(a2) 黑名单存储同步抛异常时，revokeToken 必须以错误结束")
    void revokeTokenFailsWhenBlacklistStorageThrows() {
        when(blacklistService.addToBlacklist(anyString(), anyLong()))
                .thenThrow(new RuntimeException("Redis connection failed"));

        StepVerifier.create(tokenRefreshService.revokeToken(token()))
                .expectErrorMatches(throwable -> isRevokeFailure(throwable))
                .verify();
    }

    @Test
    @DisplayName("(b) 黑名单写入失败时，刷新不得签发新令牌")
    void refreshTokenDoesNotIssueNewTokenWhenBlacklistWriteFails() {
        when(blacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));
        when(blacklistService.addToBlacklist(anyString(), anyLong()))
                .thenReturn(Mono.error(new RuntimeException("Redis connection failed")));

        // blacklistToken(token).then(generate(...))：上游错误则 then 不执行 ⇒ 不得 emit 新令牌
        StepVerifier.create(validator.refreshToken(token()))
                .expectErrorMatches(throwable -> isRevokeFailure(throwable))
                .verify();
    }

    @Test
    @DisplayName("(c) 正常路径：撤销成功，且未被拉黑的令牌仍可刷新（含 jti 轮换）")
    void normalPathStillRevokesAndIssuesNewToken() {
        when(blacklistService.addToBlacklist(anyString(), anyLong())).thenReturn(Mono.just(true));
        when(blacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));

        // 撤销正常完成
        StepVerifier.create(tokenRefreshService.revokeToken(token()))
                .verifyComplete();

        // 刷新正常签发新令牌（回归保护）
        final String oldToken = token();
        final String oldJti = claimsOf(oldToken).getId();
        StepVerifier.create(validator.refreshToken(oldToken))
                .assertNext(newToken -> {
                    assertNotEquals(oldToken, newToken, "应签发一枚新令牌");
                    assertNotEquals(oldJti, claimsOf(newToken).getId(), "jti 必须轮换");
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Redis 降级分支：写入返回 false 时不得报成功（issue #1279）")
    void revokeTokenFailsWhenRedisSetReturnsFalse() {
        // 走 Redis 降级路径（无增强服务）
        ReflectionTestUtils.setField(validator, "enhancedBlacklistService", null);
        @SuppressWarnings("unchecked")
        ReactiveValueOperations<String, String> valueOps = Mockito.mock(ReactiveValueOperations.class);
        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.set(anyString(), anyString(), Mockito.any(Duration.class))).thenReturn(Mono.just(false));
        ReflectionTestUtils.setField(validator, "redisTemplate", redisTemplate);

        StepVerifier.create(tokenRefreshService.revokeToken(token()))
                .expectErrorMatches(throwable -> isRevokeFailure(throwable))
                .verify();
    }

    // ==================== issue #1318：已过期令牌必须能撤销 ====================

    @Test
    @DisplayName("#1318 撤销已过期令牌必须成功，且随后刷新被黑名单拦截")
    void revokingExpiredTokenSucceedsAndBlocksFurtherRefresh() {
        // 有状态黑名单 fake：记录 addToBlacklist 的键，isBlacklisted 查同一集合
        final Set<String> blacklistedKeys = ConcurrentHashMap.newKeySet();
        when(blacklistService.addToBlacklist(anyString(), anyLong())).thenAnswer(invocation -> {
            blacklistedKeys.add(invocation.getArgument(0, String.class));
            return Mono.just(true);
        });
        when(blacklistService.isBlacklisted(anyString())).thenAnswer(invocation ->
                Mono.just(blacklistedKeys.contains(invocation.getArgument(0, String.class))));

        final String expired = expiredToken();

        // 修复前：revokeToken 第一关 extractUserId 走严格解析，过期即抛 ⇒ 用户撤不掉
        StepVerifier.create(tokenRefreshService.revokeToken(expired))
                .verifyComplete();
        assertTrue(blacklistedKeys.contains(claimsAllowExpired(expired).getId()),
                "撤销成功后过期令牌的 jti 必须进黑名单: " + blacklistedKeys);

        // 撤销后同一枚过期令牌不得再换出新令牌
        StepVerifier.create(validator.refreshToken(expired))
                .expectErrorMatches(throwable -> throwable instanceof SecurityException securityException
                        && ErrorCode.JWT_BLACKLISTED.code().equals(securityException.getErrorCode()))
                .verify();
    }

    @Test
    @DisplayName("#1318 键口径回归：未过期时撤销、过期后（仍在窗口内）刷新仍须被拦")
    void tokenRevokedBeforeExpiryStillBlockedAfterExpiry() throws InterruptedException {
        final Set<String> blacklistedKeys = ConcurrentHashMap.newKeySet();
        when(blacklistService.addToBlacklist(anyString(), anyLong())).thenAnswer(invocation -> {
            blacklistedKeys.add(invocation.getArgument(0, String.class));
            return Mono.just(true);
        });
        when(blacklistService.isBlacklisted(anyString())).thenAnswer(invocation ->
                Mono.just(blacklistedKeys.contains(invocation.getArgument(0, String.class))));

        // 撤销时未过期（黑名单键取 jti），随后自然过期 —— 过期后的黑名单查询必须命中同一条 jti 记录，
        // 否则（extractTokenId 对过期令牌退回哈希键）已撤销的过期令牌仍能续期
        final String soonExpired = tokenExpiresIn(1000L);
        final String jti = claimsAllowExpired(soonExpired).getId();

        StepVerifier.create(tokenRefreshService.revokeToken(soonExpired))
                .verifyComplete();
        assertTrue(blacklistedKeys.contains(jti), "撤销时应以 jti 为键写入黑名单: " + blacklistedKeys);

        Thread.sleep(1500L); // 等令牌过期（仍在 7 天刷新窗口内）

        StepVerifier.create(validator.refreshToken(soonExpired))
                .expectErrorMatches(throwable -> throwable instanceof SecurityException securityException
                        && ErrorCode.JWT_BLACKLISTED.code().equals(securityException.getErrorCode()))
                .verify();
    }

    /** 撤销失败的对外错误契约：SecurityException + TOKEN_REVOKE_FAILED（controller 沿用该失败形状）。 */
    @Test
    @DisplayName("(e) 无 userId/subject 声明的令牌：撤销必须照常拉黑，不得空转假成功（#1301）")
    void revokeTokenStillBlacklistsWhenOwnerClaimMissing() {
        when(blacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));
        when(blacklistService.addToBlacklist(anyString(), anyLong())).thenReturn(Mono.empty());

        // 合法签名、含 jti，但没有 userId/subject 声明 —— extractUserIdAllowExpired 取不到属主
        final String ownerless = Jwts.builder()
                .id(UUID.randomUUID().toString())
                .issuer(ISSUER)
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 30 * 60 * 1000L))
                .claim("roles", List.of("ADMIN"))
                .signWith(key)
                .compact();

        StepVerifier.create(tokenRefreshService.revokeToken(ownerless))
                .verifyComplete();

        // 修复前 extractUserIdAllowExpired 为空 ⇒ flatMap 整链跳过 ⇒ 黑名单没写却完成成功（假成功）
        Mockito.verify(blacklistService).addToBlacklist(anyString(), anyLong());
    }

    private boolean isRevokeFailure(final Throwable throwable) {
        return throwable instanceof SecurityException securityException
                && ErrorCode.TOKEN_REVOKE_FAILED.code().equals(securityException.getErrorCode());
    }

    private Claims claimsOf(final String token) {
        return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
    }

    private String token() {
        return tokenExpiresIn(30 * 60 * 1000L);
    }

    /** 生成 {@code millisValid} 毫秒后过期的令牌（负值即已过期 {@code -millis}）。 */
    private String tokenExpiresIn(final long millisValid) {
        final Date now = new Date();
        final Date expiration = new Date(now.getTime() + millisValid);
        // 已过期形态时 issuedAt 早于 exp，保持声明顺序自然
        final Date issuedAt = millisValid >= 0 ? now : new Date(expiration.getTime() - 60 * 60 * 1000L);
        return Jwts.builder()
                .subject("admin")
                .issuer(ISSUER)
                .issuedAt(now)
                .expiration(expiration)
                .id(UUID.randomUUID().toString())
                .claim("roles", List.of("ADMIN"))
                .signWith(key)
                .compact();
    }

    /** 已过期 1 小时、仍在 7 天刷新窗口内的令牌（issue #1318 的主角形态）。 */
    private String expiredToken() {
        return tokenExpiresIn(-60 * 60 * 1000L);
    }

    /** 容忍过期的解析（jjwt 的 parseSignedClaims 在解析阶段就校验 exp）。 */
    private Claims claimsAllowExpired(final String token) {
        try {
            return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
        } catch (io.jsonwebtoken.ExpiredJwtException expired) {
            return expired.getClaims();
        }
    }
}
