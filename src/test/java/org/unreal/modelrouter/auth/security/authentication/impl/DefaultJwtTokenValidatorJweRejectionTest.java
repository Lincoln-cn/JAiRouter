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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JWE 解压公告的不可达性回归测试（issue #2048 / GHSA-j78m-9g88-c867 / CVE-2026-142242）。
 *
 * <p>公告描述的是 JJWT 在解析带 {@code zip} 压缩头的 JWE 时无界解压导致内存耗尽。
 * 本仓只使用 HS256 JWS 的签发与验签路径：本类喂给它一枚真实构造的、带 {@code zip=DEF}
 * 的 JWE，断言 {@link DefaultJwtTokenValidator#validateToken(String)} 直接在结构判定阶段
 * 以 {@code JWT_INVALID} 拒绝，而不是尝试解密/解压。若日后本仓改为接受 JWE，本测试会变红，
 * 届时必须重新评估 {@code scripts/audit/osv-baseline.json} 中该公告的风险接受记录。</p>
 */
@DisplayName("JWT 校验器拒绝 JWE 的回归测试（issue #2048 / GHSA-j78m-9g88-c867）")
class DefaultJwtTokenValidatorJweRejectionTest {

    private static final String TEST_SECRET = "test-secret-key-for-jwt-validation-min-32-chars";
    private static final String EXPECTED_ISSUER = "jairouter-test";

    private DefaultJwtTokenValidator validator;

    @BeforeEach
    void setUp() {
        JwtConfig jwtConfig = new JwtConfig();
        jwtConfig.setEnabled(true);
        jwtConfig.setSecret(TEST_SECRET);
        jwtConfig.setIssuer(EXPECTED_ISSUER);
        jwtConfig.setExpirationMinutes(30L);
        jwtConfig.setRefreshExpirationDays(7L);
        jwtConfig.setBlacklistEnabled(false);

        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.setJwt(jwtConfig);

        // 黑名单关闭时不会触达 redisTemplate，可传 null（与同目录 issuer 测试同一夹具惯例）
        validator = new DefaultJwtTokenValidator(securityProperties, null);
    }

    @Test
    @DisplayName("JWE-001: 带 zip=DEF 的真实 JWE 被结构判定直接拒绝（JWT_INVALID），不会进入解密/解压路径")
    void rejectsCompressedJweWithoutAttemptingDecryption() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        // 用攻击描述同型的真实 JWE 作为输入：DEF 压缩 + RSA-OAEP-256 密钥加密 + A256GCM 内容加密
        String jwe = Jwts.builder()
            .subject("user123")
            .issuer(EXPECTED_ISSUER)
            .compressWith(Jwts.ZIP.DEF)
            .encryptWith(keyPair.getPublic(), Jwts.KEY.RSA_OAEP_256, Jwts.ENC.A256GCM)
            .compact();

        String[] parts = jwe.split("\\.");
        assertEquals(5, parts.length, "夹具必须是 JWE 紧凑序列化（5 段）");
        String header = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        assertTrue(header.contains("\"zip\"") && header.contains("DEF"),
            "夹具的 JWE 头必须带压缩算法 zip=DEF，实际 header=" + header);

        StepVerifier.create(validator.validateToken(jwe))
            .expectErrorSatisfies(err -> {
                AuthenticationException ex = assertInstanceOf(AuthenticationException.class, err);
                assertEquals("JWT_INVALID", ex.getErrorCode());
            })
            .verify();
    }

    @Test
    @DisplayName("JWE-002: 对照——本校验器自己签发的 HS256 JWS 仍正常通过")
    void acceptsOwnSignedJws() {
        String token = validator.generateToken("user123", List.of("USER"), null);

        StepVerifier.create(validator.validateToken(token))
            .assertNext(auth -> assertEquals("user123", auth.getName()))
            .verifyComplete();
    }
}
