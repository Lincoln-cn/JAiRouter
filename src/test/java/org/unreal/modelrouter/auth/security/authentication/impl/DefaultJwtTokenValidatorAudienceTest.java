/*
 * Copyright 2024 JAiRouter Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.unreal.modelrouter.auth.security.authentication.impl;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import reactor.test.StepVerifier;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * 受众（aud）校验测试（issue #1521）.
 *
 * <p>规则：签发端写入 aud；校验端对「带 aud 的令牌」要求匹配，缺 aud 的令牌在
 * {@code require-audience=false}（默认）下放行以兼容存量令牌，置 true 后一律拒绝。</p>
 */
@DisplayName("JWT 受众校验测试（issue #1521）")
class DefaultJwtTokenValidatorAudienceTest {

    private static final String TEST_SECRET = "test-secret-key-for-jwt-validation-min-32-chars";
    private static final String EXPECTED_ISSUER = "jairouter-test";
    private static final String EXPECTED_AUDIENCE = "model-router";

    private JwtConfig jwtConfig;
    private DefaultJwtTokenValidator validator;
    private SecretKey testKey;

    @BeforeEach
    void setUp() {
        jwtConfig = new JwtConfig();
        jwtConfig.setEnabled(true);
        jwtConfig.setSecret(TEST_SECRET);
        jwtConfig.setIssuer(EXPECTED_ISSUER);
        jwtConfig.setAudience(EXPECTED_AUDIENCE);
        jwtConfig.setExpirationMinutes(30L);
        jwtConfig.setRefreshExpirationDays(7L);
        jwtConfig.setBlacklistEnabled(false);

        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.setJwt(jwtConfig);

        validator = new DefaultJwtTokenValidator(securityProperties, null);
        testKey = Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("AUD-001: 本校验器签发的令牌带 aud 且可被自身解析")
    void generatedTokenCarriesAudienceAndValidates() {
        String token = validator.generateToken("user123", List.of("USER"), null);

        StepVerifier.create(validator.validateToken(token))
            .assertNext(auth -> assertEquals("user123", auth.getName()))
            .verifyComplete();
    }

    @Test
    @DisplayName("AUD-002: 写给别的系统的令牌（aud 不匹配）被拒绝")
    void rejectsTokenWithWrongAudience() {
        String token = tokenWithAudience("other-system");

        StepVerifier.create(validator.validateToken(token))
            .expectErrorSatisfies(err -> {
                AuthenticationException ex = assertInstanceOf(AuthenticationException.class, err);
                assertEquals("JWT_INVALID", ex.getErrorCode());
            })
            .verify();
    }

    @Test
    @DisplayName("AUD-003: 升级前的令牌没有 aud，默认放行")
    void acceptsTokenWithoutAudienceByDefault() {
        String token = tokenWithoutAudience();

        StepVerifier.create(validator.validateToken(token))
            .assertNext(auth -> assertEquals("user123", auth.getName()))
            .verifyComplete();
    }

    @Test
    @DisplayName("AUD-004: require-audience=true 时缺 aud 也被拒绝")
    void rejectsTokenWithoutAudienceWhenRequired() {
        jwtConfig.setRequireAudience(true);
        String token = tokenWithoutAudience();

        StepVerifier.create(validator.validateToken(token))
            .expectErrorSatisfies(err -> {
                AuthenticationException ex = assertInstanceOf(AuthenticationException.class, err);
                assertEquals("JWT_INVALID", ex.getErrorCode());
            })
            .verify();
    }

    private String tokenWithAudience(final String audience) {
        return builder().audience().add(audience).and().compact();
    }

    private String tokenWithoutAudience() {
        return builder().compact();
    }

    private io.jsonwebtoken.JwtBuilder builder() {
        Date now = new Date();
        return Jwts.builder()
            .subject("user123")
            .issuer(EXPECTED_ISSUER)
            .issuedAt(now)
            .expiration(new Date(now.getTime() + Duration.ofMinutes(30).toMillis()))
            .id(UUID.randomUUID().toString())
            .claim("roles", List.of("USER"))
            .signWith(testKey);
    }
}
