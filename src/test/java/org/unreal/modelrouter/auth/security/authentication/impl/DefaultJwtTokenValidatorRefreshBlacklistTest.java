package org.unreal.modelrouter.auth.security.authentication.impl;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.service.EnhancedJwtBlacklistService;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 刷新令牌必须先过黑名单（#694）。
 *
 * <p>修复前 {@code refreshToken} 只解析签名与过期时间就签发新令牌，并把旧令牌拉黑；
 * 于是「已吊销但未过期」的令牌仍能换出等价的新令牌，吊销形同虚设。
 * 本测试在旧实现上是红的（会拿到新令牌而不是 {@code JWT_BLACKLISTED}）。</p>
 *
 * @since 3.5.5
 */
@DisplayName("#694 刷新前查黑名单")
class DefaultJwtTokenValidatorRefreshBlacklistTest {

    private static final String SECRET = "test-secret-key-for-jwt-refresh-min-32-chars";
    private static final String ISSUER = "jairouter-test";

    private SecurityProperties securityProperties;
    private JwtConfig jwtConfig;
    private EnhancedJwtBlacklistService blacklistService;
    private DefaultJwtTokenValidator validator;
    private SecretKey key;

    @BeforeEach
    void setUp() {
        securityProperties = Mockito.mock(SecurityProperties.class);
        jwtConfig = Mockito.mock(JwtConfig.class);
        blacklistService = Mockito.mock(EnhancedJwtBlacklistService.class);

        when(securityProperties.getJwt()).thenReturn(jwtConfig);
        when(jwtConfig.getSecret()).thenReturn(SECRET);
        when(jwtConfig.getIssuer()).thenReturn(ISSUER);
        when(jwtConfig.getExpirationMinutes()).thenReturn(30L);
        when(jwtConfig.getRefreshExpirationDays()).thenReturn(7L);
        when(jwtConfig.isBlacklistEnabled()).thenReturn(true);

        validator = new DefaultJwtTokenValidator(securityProperties, null);
        ReflectionTestUtils.setField(validator, "enhancedBlacklistService", blacklistService);
        key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("已在黑名单的令牌不得换取新令牌")
    void blacklistedTokenCannotBeRefreshed() {
        when(blacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(true));

        StepVerifier.create(validator.refreshToken(token()))
                .expectErrorMatches(error -> error instanceof SecurityException security
                        && ErrorCode.JWT_BLACKLISTED.code().equals(security.getErrorCode()))
                .verify();
    }

    @Test
    @DisplayName("未进黑名单的令牌仍可正常刷新（回归保护）")
    void activeTokenCanStillBeRefreshed() {
        when(blacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));
        when(blacklistService.addToBlacklist(anyString(), anyLong())).thenReturn(Mono.just(true));

        final String oldToken = token();
        final String oldJti = claimsOf(oldToken).getId();
        StepVerifier.create(validator.refreshToken(oldToken))
                .assertNext(newToken -> {
                    assertNotEquals(oldToken, newToken, "应签发一枚新令牌（字符串不得与旧令牌相同）");
                    assertEquals("admin", claimsOf(newToken).getSubject(), "subject 应保持不变");
                    assertNotEquals(oldJti, claimsOf(newToken).getId(),
                            "jti 必须轮换：否则旧 jti 刚被拉黑，新令牌会立刻不可用");
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("黑名单整体关闭时不查存储，刷新照常")
    void refreshWorksWhenBlacklistDisabled() {
        when(jwtConfig.isBlacklistEnabled()).thenReturn(false);

        StepVerifier.create(validator.refreshToken(token()))
                .assertNext(newToken -> assertNotEquals("", newToken))
                .verifyComplete();
    }

    // ==================== issue #1318：过期令牌刷新后必须真的进黑名单 ====================

    @Test
    @DisplayName("#1318 过期令牌刷新成功后，以 jti 写入黑名单且 TTL > 0（覆盖剩余刷新窗口）")
    void expiredTokenIsBlacklistedByJtiAfterRefresh() {
        // 切到 Redis 降级路径：键形态固定为 jwt:blacklist:<jti>，可精确断言「jti 对应的黑名单键」
        ReflectionTestUtils.setField(validator, "enhancedBlacklistService", null);
        @SuppressWarnings("unchecked")
        ReactiveValueOperations<String, String> valueOps = Mockito.mock(ReactiveValueOperations.class);
        ReactiveStringRedisTemplate redisTemplate = Mockito.mock(ReactiveStringRedisTemplate.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(false));
        final AtomicReference<String> writtenKey = new AtomicReference<>();
        final AtomicReference<Duration> writtenTtl = new AtomicReference<>();
        when(valueOps.set(anyString(), anyString(), any(Duration.class))).thenAnswer(invocation -> {
            writtenKey.set(invocation.getArgument(0));
            writtenTtl.set(invocation.getArgument(2));
            return Mono.just(true);
        });
        ReflectionTestUtils.setField(validator, "redisTemplate", redisTemplate);

        final String expired = expiredToken();
        final String oldJti = claimsOf(expired).getId();

        StepVerifier.create(validator.refreshToken(expired))
                .assertNext(newToken -> assertNotEquals(expired, newToken, "应签发一枚新令牌"))
                .verifyComplete();

        assertEquals("jwt:blacklist:" + oldJti, writtenKey.get(),
                "过期旧令牌必须以其 jti 对应的黑名单键写入（修复前 ttl<=0 直接跳过 ⇒ 根本不写）");
        assertTrue(writtenTtl.get() != null && writtenTtl.get().getSeconds() > 0,
                "黑名单 TTL 必须 > 0");

        // TTL 语义：必须覆盖剩余刷新窗口（= 窗口 - 已过期时长），而不是 exp-now（修复前恒为 0）
        final long windowSeconds = Duration.ofDays(REFRESH_WINDOW_DAYS_7).toSeconds();
        final long ttlSeconds = writtenTtl.get().getSeconds();
        assertTrue(ttlSeconds <= windowSeconds, "TTL 不应超过刷新窗口长度");
        assertTrue(ttlSeconds >= windowSeconds - EXPIRED_MILLIS_AGO / 1000 - 120,
                "TTL 必须覆盖到刷新窗口结束: ttl=" + ttlSeconds + ", window=" + windowSeconds);
    }

    @Test
    @DisplayName("#1318 检测力：同一枚过期令牌第二次刷新必须失败（修复前可无限续期）")
    void sameExpiredTokenCannotBeRefreshedTwice() {
        // 有状态黑名单 fake：记录 addToBlacklist 的键，isBlacklisted 查同一集合
        final Set<String> blacklistedKeys = ConcurrentHashMap.newKeySet();
        when(blacklistService.addToBlacklist(anyString(), anyLong())).thenAnswer(invocation -> {
            blacklistedKeys.add(invocation.getArgument(0, String.class));
            return Mono.just(true);
        });
        when(blacklistService.isBlacklisted(anyString())).thenAnswer(invocation ->
                Mono.just(blacklistedKeys.contains(invocation.getArgument(0, String.class))));

        final String expired = expiredToken();
        final String oldJti = claimsOf(expired).getId();

        // 第一次刷新：成功，且旧令牌 jti 进黑名单
        StepVerifier.create(validator.refreshToken(expired))
                .assertNext(newToken -> assertNotEquals(expired, newToken, "应签发一枚新令牌"))
                .verifyComplete();
        assertTrue(blacklistedKeys.contains(oldJti),
                "刷新成功后旧令牌 jti 必须进黑名单: " + blacklistedKeys);

        // 同一枚过期旧令牌再次刷新：必须被黑名单拦截（修复前 blacklistToken 跳过过期令牌 ⇒ 仍能换新）
        StepVerifier.create(validator.refreshToken(expired))
                .expectErrorMatches(error -> error instanceof SecurityException security
                        && ErrorCode.JWT_BLACKLISTED.code().equals(security.getErrorCode()))
                .verify();
    }

    private static final long REFRESH_WINDOW_DAYS_7 = 7L;
    private static final long EXPIRED_MILLIS_AGO = 60 * 60 * 1000L;

    /** 已过期 1 小时、仍在 7 天刷新窗口内的令牌（issue #1318 的主角形态）。 */
    private String expiredToken() {
        final Date issuedAt = new Date(System.currentTimeMillis() - EXPIRED_MILLIS_AGO - 60 * 60 * 1000L);
        final Date expiration = new Date(System.currentTimeMillis() - EXPIRED_MILLIS_AGO);
        return Jwts.builder()
                .subject("admin")
                .issuer(ISSUER)
                .issuedAt(issuedAt)
                .expiration(expiration)
                .id(UUID.randomUUID().toString())
                .claim("roles", List.of("ADMIN"))
                .signWith(key)
                .compact();
    }

    private io.jsonwebtoken.Claims claimsOf(final String token) {
        // 容忍过期：本类既有未过期也有已过期场景，取 jti 时不得被 exp 挡住
        try {
            return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
        } catch (io.jsonwebtoken.ExpiredJwtException expired) {
            return expired.getClaims();
        }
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
