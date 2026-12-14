package org.unreal.modelrouter.auth.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.ratelimit.LoginBruteForceGuard;
import org.unreal.modelrouter.auth.security.ratelimit.LoginIpTrustDiagnostics;
import org.unreal.modelrouter.auth.security.service.AccountManager;
import org.unreal.modelrouter.auth.security.service.JwtPersistenceService;
import org.unreal.modelrouter.auth.security.service.JwtTokenRefreshService;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.LoginRequest;
import org.unreal.modelrouter.common.dto.LoginResponse;
import org.unreal.modelrouter.common.dto.TokenRefreshRequest;
import org.unreal.modelrouter.common.exception.ApiException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * JwtAuthController 单元测试
 * 测试认证相关功能（登录、刷新令牌）
 */
@ExtendWith(MockitoExtension.class)
class JwtAuthControllerTest {

    @Mock
    private JwtTokenRefreshService tokenRefreshService;

    @Mock
    private AccountManager accountManager;

    @Mock
    private SecurityProperties securityProperties;

    @Mock
    private JwtPersistenceService jwtPersistenceService;

    @Mock
    private LoginBruteForceGuard loginBruteForceGuard;

    @Mock
    private LoginIpTrustDiagnostics loginIpTrustDiagnostics;

    @InjectMocks
    private JwtAuthController controller;

    private LoginRequest testLoginRequest;
    private TokenRefreshRequest testRefreshRequest;

    @BeforeEach
    void setUp() {
        testLoginRequest = new LoginRequest();
        testLoginRequest.setUsername("testuser");
        testLoginRequest.setPassword("password");

        testRefreshRequest = new TokenRefreshRequest();
        testRefreshRequest.setToken("test-token");

        JwtConfig jwtConfig = mock(JwtConfig.class);
        lenient().when(jwtConfig.getExpirationMinutes()).thenReturn(60L);
        lenient().when(securityProperties.getJwt()).thenReturn(jwtConfig);
        // issue #697：登录链先过一次失败频控，未锁定 = 空完成
        lenient().when(loginBruteForceGuard.checkNotLocked(anyString(), anyString(), anyBoolean()))
                .thenReturn(Mono.empty());
    }

    // ==================== 登录测试 ====================

    @Nested
    @DisplayName("POST /api/auth/jwt/login - 用户登录测试")
    class LoginTests {

        @Test
        @DisplayName("登录成功")
        void testLogin_success() {
            // Given
            lenient().when(accountManager.authenticateAndGenerateToken(anyString(), anyString(), any(), any(), any()))
                    .thenReturn(Mono.just("test-jwt-token"));

            // When
            Mono<RouterResponse<LoginResponse>> result = controller.login(testLoginRequest, null);

            // Then
            StepVerifier.create(result)
                    .expectNextMatches(response -> response.isSuccess()
                            && response.getData().getToken().equals("test-jwt-token"))
                    .verifyComplete();
        }

        @Test
        @DisplayName("登录失败")
        void testLogin_failed() {
            // Given
            lenient().when(accountManager.authenticateAndGenerateToken(anyString(), anyString(), any(), any(), any()))
                    .thenReturn(Mono.error(new RuntimeException("Invalid credentials")));

            // When
            Mono<RouterResponse<LoginResponse>> result = controller.login(testLoginRequest, null);

            // Then
            // issue #94: 登录失败以 ApiException 结束链路 -> 401（LOGIN_FAILED）
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("LOGIN_FAILED", apiEx.getErrorCode());
                        assertEquals(HttpStatus.UNAUTHORIZED, apiEx.getStatus());
                    })
                    .verify();
        }
        @Test
        @DisplayName("登录失败：异常原文不回显（#1198）")
        void testLogin_failureDoesNotEchoExceptionDetail() {
            // Given：底层异常带着连接串与口令，正是此前会被拼进响应体的那一类
            lenient().when(accountManager.authenticateAndGenerateToken(anyString(), anyString(), any(), any(), any()))
                    .thenReturn(Mono.error(new RuntimeException(
                            "java.sql.SQLException: jdbc:postgresql://db.internal/prod?password=s3cret")));

            // When
            Mono<RouterResponse<LoginResponse>> result = controller.login(testLoginRequest, null);

            // Then：对外只剩固定短语，细节不随响应体出去
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("LOGIN_FAILED", apiEx.getErrorCode());
                        assertEquals("登录失败", apiEx.getMessage());
                        assertFalse(apiEx.getMessage().contains("jdbc"), "不得回显连接串");
                        assertFalse(apiEx.getMessage().contains("s3cret"), "不得回显口令");
                    })
                    .verify();
        }
    }

    // ==================== 刷新令牌测试 ====================

    @Nested
    @DisplayName("POST /api/auth/jwt/refresh - 令牌刷新测试")
    class RefreshTokenTests {

        @Test
        @DisplayName("刷新成功")
        void testRefreshToken_success() {
            // Given
            lenient().when(tokenRefreshService.refreshToken(anyString(), any(), any()))
                    .thenReturn(Mono.just("new-jwt-token"));

            // When：issue #1278 起签名不再带 Authentication —— 端点匿名可达，凭请求体令牌自证
            Mono<RouterResponse<JwtTokenInfo>> result = controller.refreshToken(testRefreshRequest, null);

            // Then
            StepVerifier.create(result)
                    .expectNextMatches(response -> response.isSuccess()
                            && response.getData().getToken().equals("new-jwt-token"))
                    .verifyComplete();

            // #1862：持久化由刷新服务统一做一次，控制器不再二次保存
            verify(tokenRefreshService, never())
                    .saveTokenOnRefreshWithContext(any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("刷新失败：401 且不签发新令牌")
        void testRefreshToken_failed() {
            // Given
            lenient().when(tokenRefreshService.refreshToken(anyString(), any(), any()))
                    .thenReturn(Mono.error(new RuntimeException("Token expired")));

            // When
            Mono<RouterResponse<JwtTokenInfo>> result = controller.refreshToken(testRefreshRequest, null);

            // Then
            // issue #1278: 刷新失败语义 = 401（JWT_REFRESH_FAILED），不再落 TOKEN_REFRESH_FAILED
            // 的 500 —— 令牌无效/过期/已撤销都是鉴权失败，不是服务端故障
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("JWT_REFRESH_FAILED", apiEx.getErrorCode());
                        assertEquals(HttpStatus.UNAUTHORIZED, apiEx.getStatus());
                    })
                    .verify();
        }
    }

    // 注：issue #1060 的「令牌属主比对」用例（RefreshOwnershipTests）随 #1278 一并移除 ——
    // 刷新端点改为匿名可达、凭请求体令牌自证，controller 不再持有 Authentication，
    // 没有第二个主体可与令牌 subject 比对。防越权改由「验签 + 刷新窗口 + 账号状态 +
    // 未撤销黑名单」四关承担（见 JwtAuthControllerRefreshSecurityTest）。
}
