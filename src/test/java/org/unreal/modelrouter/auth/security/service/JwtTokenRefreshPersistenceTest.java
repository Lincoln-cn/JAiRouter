package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.TokenStatus;
import org.unreal.modelrouter.common.util.TokenHashUtils;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 第 11 轮审计 #1862：刷新令牌只持久化一次（带上下文），避免计数器虚增与元数据覆盖。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("JWT 刷新路径单次持久化（#1862）")
class JwtTokenRefreshPersistenceTest {

    @Mock
    private JwtTokenValidator jwtTokenValidator;

    @Mock
    private JwtPersistenceService jwtPersistenceService;

    private JwtTokenRefreshService service;

    @BeforeEach
    void setUp() {
        SecurityProperties securityProperties = new SecurityProperties();
        JwtConfig jwtConfig = new JwtConfig();
        jwtConfig.setEnabled(true);
        jwtConfig.setExpirationMinutes(60);
        jwtConfig.setRefreshExpirationDays(7);
        jwtConfig.setBlacklistEnabled(true);
        securityProperties.setJwt(jwtConfig);

        service = new JwtTokenRefreshService(jwtTokenValidator, securityProperties);
        ReflectionTestUtils.setField(service, "jwtPersistenceService", jwtPersistenceService);
    }

    @Test
    @DisplayName("刷新一次：只调用一次 saveToken（含 ip/UA/deviceInfo）且撤销旧令牌一次")
    void refreshPersistsExactlyOnceWithContext() {
        when(jwtTokenValidator.refreshToken("old-token")).thenReturn(Mono.just("new-token"));
        when(jwtTokenValidator.extractUserId(anyString())).thenReturn(Mono.just("alice"));
        when(jwtPersistenceService.updateTokenStatus(anyString(), eq(TokenStatus.REVOKED)))
                .thenReturn(Mono.empty());
        ArgumentCaptor<JwtTokenInfo> captor = ArgumentCaptor.forClass(JwtTokenInfo.class);
        when(jwtPersistenceService.saveToken(captor.capture())).thenReturn(Mono.empty());

        StepVerifier.create(service.refreshToken("old-token", "10.0.0.1", "Agent/1.0"))
                .expectNext("new-token")
                .verifyComplete();

        verify(jwtPersistenceService, times(1)).saveToken(any());
        verify(jwtPersistenceService, times(1))
                .updateTokenStatus(eq(TokenHashUtils.hashToken("old-token")), eq(TokenStatus.REVOKED));

        JwtTokenInfo saved = captor.getValue();
        assertThat(saved.getUserId()).isEqualTo("alice");
        assertThat(saved.getTokenHash()).isEqualTo(TokenHashUtils.hashToken("new-token"));
        assertThat(saved.getIpAddress()).isEqualTo("10.0.0.1");
        assertThat(saved.getUserAgent()).isEqualTo("Agent/1.0");
        assertThat(saved.getDeviceInfo()).isEqualTo("Agent/1.0");
    }
}
