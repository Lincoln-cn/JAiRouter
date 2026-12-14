package org.unreal.modelrouter.auth.security.authentication.impl;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.service.EnhancedJwtBlacklistService;
import org.unreal.modelrouter.auth.security.service.JwtBlacklistService;
import org.unreal.modelrouter.common.util.TokenHashUtils;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1845：校验链必须同时校验 hash 维度黑名单。
 *
 * <p>撤销路径（revokeTokenByHash / 刷新撤销）以 {@link TokenHashUtils#hashToken(String)} 的
 * SHA-256 hex 为键写入 {@link JwtBlacklistService}；而增强黑名单按 jti（或 Base64 哈希）存取。
 * 修复前只查 jti 维度，按 hash 撤销的令牌仍能通过校验。</p>
 */
@DisplayName("#1845 黑名单校验链同时校验 hash 维度")
class DefaultJwtTokenValidatorHashBlacklistTest {

    private static final String SECRET = "test-secret-key-for-jwt-blacklist-min-32-chars";
    private static final String ISSUER = "jairouter-test";

    private SecurityProperties securityProperties;
    private JwtConfig jwtConfig;
    private EnhancedJwtBlacklistService enhancedBlacklistService;
    private JwtBlacklistService jwtBlacklistService;
    private DefaultJwtTokenValidator validator;
    private SecretKey key;

    @BeforeEach
    void setUp() {
        securityProperties = Mockito.mock(SecurityProperties.class);
        jwtConfig = Mockito.mock(JwtConfig.class);
        enhancedBlacklistService = Mockito.mock(EnhancedJwtBlacklistService.class);
        jwtBlacklistService = Mockito.mock(JwtBlacklistService.class);

        when(securityProperties.getJwt()).thenReturn(jwtConfig);
        when(jwtConfig.getSecret()).thenReturn(SECRET);
        when(jwtConfig.getIssuer()).thenReturn(ISSUER);
        when(jwtConfig.getExpirationMinutes()).thenReturn(30L);
        when(jwtConfig.getRefreshExpirationDays()).thenReturn(7L);
        when(jwtConfig.isBlacklistEnabled()).thenReturn(true);

        validator = new DefaultJwtTokenValidator(securityProperties, null);
        ReflectionTestUtils.setField(validator, "enhancedBlacklistService", enhancedBlacklistService);
        ReflectionTestUtils.setField(validator, "jwtBlacklistService", jwtBlacklistService);
        key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("按 hash 撤销（增强 jti 维度查不到）时，校验必须拒绝")
    void hashDimensionRevocationIsEnforced() {
        final String token = token();
        final String jti = claimsOf(token).getId();
        when(enhancedBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));
        when(jwtBlacklistService.isBlacklisted(TokenHashUtils.hashToken(token))).thenReturn(Mono.just(true));

        StepVerifier.create(validator.isTokenBlacklisted(token))
                .expectNext(true)
                .verifyComplete();

        verify(jwtBlacklistService).isBlacklisted(TokenHashUtils.hashToken(token));
        assertNotEquals(jti, TokenHashUtils.hashToken(token), "hash 维度与 jti 维度是两套键");
    }

    @Test
    @DisplayName("两个维度都未命中时放行")
    void bothDimensionsMissPasses() {
        final String token = token();
        when(enhancedBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));
        when(jwtBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));

        StepVerifier.create(validator.isTokenBlacklisted(token))
                .expectNext(false)
                .verifyComplete();
    }

    @Test
    @DisplayName("jti 维度命中时直接拒绝，不再依赖 hash 维度")
    void jtiDimensionHitRejects() {
        final String token = token();
        when(jwtBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));
        when(enhancedBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(true));

        StepVerifier.create(validator.isTokenBlacklisted(token))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    @DisplayName("hash 维度查询异常时遵循 failClosed 配置")
    void hashQueryFailureHonorsFailClosed() {
        final String token = token();
        when(enhancedBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));
        when(jwtBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.error(new RuntimeException("store down")));

        when(jwtConfig.isBlacklistFailClosedWhenUnavailable()).thenReturn(true);
        StepVerifier.create(validator.isTokenBlacklisted(token))
                .expectNext(true)
                .verifyComplete();

        when(jwtConfig.isBlacklistFailClosedWhenUnavailable()).thenReturn(false);
        StepVerifier.create(validator.isTokenBlacklisted(token))
                .expectNext(false)
                .verifyComplete();
    }

    @Test
    @DisplayName("校验器没有 jwtBlacklistService 依赖时（手工构造单测）退回原链路")
    void missingLegacyServiceDoesNotBreak() {
        final String token = token();
        ReflectionTestUtils.setField(validator, "jwtBlacklistService", null);
        when(enhancedBlacklistService.isBlacklisted(anyString())).thenReturn(Mono.just(false));

        StepVerifier.create(validator.isTokenBlacklisted(token))
                .expectNext(false)
                .verifyComplete();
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

    private io.jsonwebtoken.Claims claimsOf(final String token) {
        return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
    }
}
