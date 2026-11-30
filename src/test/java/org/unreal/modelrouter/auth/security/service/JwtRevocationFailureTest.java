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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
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

    /** 撤销失败的对外错误契约：SecurityException + TOKEN_REVOKE_FAILED（controller 沿用该失败形状）。 */
    private boolean isRevokeFailure(final Throwable throwable) {
        return throwable instanceof SecurityException securityException
                && ErrorCode.TOKEN_REVOKE_FAILED.code().equals(securityException.getErrorCode());
    }

    private Claims claimsOf(final String token) {
        return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
    }

    private String token() {
        final Date now = new Date();
        final Date expiration = new Date(now.getTime() + 30 * 60 * 1000L);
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
}
