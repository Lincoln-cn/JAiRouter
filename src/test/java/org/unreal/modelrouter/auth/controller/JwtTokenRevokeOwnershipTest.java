package org.unreal.modelrouter.auth.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.service.JwtPersistenceService;
import org.unreal.modelrouter.auth.security.service.JwtTokenRefreshService;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.TokenRevokeRequest;
import org.unreal.modelrouter.common.exception.ApiException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code POST /api/auth/jwt/revoke} 的属主校验（issue #696）。
 *
 * <p>旧实现的 {@code @PreAuthorize} 只比对请求体自报的 {@code userId}，与真正被撤销的
 * {@code token} 无关 ⇒ 任意已登录用户把 {@code userId} 填成自己，就能拉黑他人令牌。
 * 本测试钉住新语义：<b>以令牌自身的属主为准</b>。</p>
 *
 * @author JAiRouter Team
 * @since 3.5.4
 */
@DisplayName("JwtTokenController 撤销属主校验（#696）")
@ExtendWith(MockitoExtension.class)
class JwtTokenRevokeOwnershipTest {

    private static final String OTHER_USERS_FULL_TOKEN = "eyJhbGciOiJIUzI1NiJ9.bob-payload.bob-signature";
    private static final String SELF_FULL_TOKEN = "eyJhbGciOiJIUzI1NiJ9.alice-payload.alice-signature";

    @Mock
    private JwtTokenRefreshService tokenRefreshService;

    @Mock
    private JwtTokenValidator jwtTokenValidator;

    @Mock
    private JwtPersistenceService jwtPersistenceService;

    @InjectMocks
    private JwtTokenController controller;

    private static Authentication user(final String name) {
        return new UsernamePasswordAuthenticationToken(name, "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private static Authentication admin() {
        return new UsernamePasswordAuthenticationToken("root", "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }

    private static TokenRevokeRequest request(final String token, final String selfReportedUserId) {
        TokenRevokeRequest request = new TokenRevokeRequest();
        request.setToken(token);
        // 关键：自报的 userId 与目标令牌无关 —— 旧实现就是被这一行骗过的
        request.setUserId(selfReportedUserId);
        return request;
    }

    private static void assertForbidden(final Throwable error) {
        ApiException api = assertInstanceOf(ApiException.class, error,
                "越权撤销必须以 ApiException(FORBIDDEN) 终止，实际为: " + error);
        assertEquals("FORBIDDEN", api.getErrorCode());
        assertEquals(HttpStatus.FORBIDDEN, api.getStatus());
    }

    /** issue #1301：无法解析的令牌必须以 400 INVALID_TOKEN_ID 终止，而不是「撤销成功」假成功。 */
    private static void assertBadRequest(final Throwable error) {
        ApiException api = assertInstanceOf(ApiException.class, error,
                "无法解析的令牌必须以 ApiException(INVALID_TOKEN_ID) 终止，实际为: " + error);
        assertEquals("INVALID_TOKEN_ID", api.getErrorCode());
        assertEquals(HttpStatus.BAD_REQUEST, api.getStatus());
    }

    @Test
    @DisplayName("他人完整令牌 + 自报 userId=自己 ⇒ 403，且不触发任何撤销动作")
    void otherUsersTokenIsRejected() {
        lenient().when(jwtTokenValidator.extractUserIdAllowExpired(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.just("bob"));
        // 旧实现根本不看属主：撤销会真的走完，测试仍必须在「期望 403」处失败
        lenient().when(tokenRefreshService.revokeToken(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(
                        request(OTHER_USERS_FULL_TOKEN, "alice"), user("alice")))
                .expectErrorSatisfies(JwtTokenRevokeOwnershipTest::assertForbidden)
                .verify();

        verify(tokenRefreshService, never()).revokeToken(anyString());
    }

    @Test
    @DisplayName("他人 tokenHash ⇒ 403（属主从持久化记录回查）")
    void otherUsersTokenHashIsRejected() {
        // @InjectMocks 只按构造器注入 final 字段，@Autowired(required = false) 的字段要显式塞进去
        ReflectionTestUtils.setField(controller, "jwtPersistenceService", jwtPersistenceService);
        JwtTokenInfo info = new JwtTokenInfo();
        info.setUserId("bob");
        lenient().when(jwtPersistenceService.findByTokenHash("hash-of-bobs-token")).thenReturn(Mono.just(info));

        StepVerifier.create(controller.revokeToken(
                        request("hash-of-bobs-token", "alice"), user("alice")))
                .expectErrorSatisfies(JwtTokenRevokeOwnershipTest::assertForbidden)
                .verify();

        verify(jwtPersistenceService).findByTokenHash("hash-of-bobs-token");
        verify(tokenRefreshService, never()).revokeToken(anyString());
    }

    @Test
    @DisplayName("本人完整令牌 ⇒ 放行并撤销成功")
    void ownTokenIsAllowed() {
        when(jwtTokenValidator.extractUserIdAllowExpired(SELF_FULL_TOKEN)).thenReturn(Mono.just("alice"));
        when(tokenRefreshService.revokeToken(SELF_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(request(SELF_FULL_TOKEN, "alice"), user("alice")))
                .expectNextMatches(response -> response.isSuccess())
                .verifyComplete();

        verify(tokenRefreshService).revokeToken(SELF_FULL_TOKEN);
    }

    @Test
    @DisplayName("本人已过期完整令牌 ⇒ 属主判定容忍过期，放行并撤销成功（#1318）")
    void ownExpiredTokenIsAllowed() {
        // 旧实现在属主判定处用严格 extractUserId（过期即抛），解析失败落回 403 ⇒
        // 非 ADMIN 用户撤不掉自己的过期令牌（issue #1318「用户撤不掉」的另一半堵点）
        when(jwtTokenValidator.extractUserIdAllowExpired(SELF_FULL_TOKEN)).thenReturn(Mono.just("alice"));
        when(tokenRefreshService.revokeToken(SELF_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(request(SELF_FULL_TOKEN, "alice"), user("alice")))
                .expectNextMatches(response -> response.isSuccess())
                .verifyComplete();

        verify(tokenRefreshService).revokeToken(SELF_FULL_TOKEN);
    }

    @Test
    @DisplayName("ADMIN 可撤销他人令牌")
    void adminMayRevokeOtherUsersToken() {
        // issue #1301 起，管理员撤销也要求目标「可解析」（有属主或 jti）——这里是可解析的他人令牌
        lenient().when(jwtTokenValidator.extractUserIdAllowExpired(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.just("bob"));
        when(tokenRefreshService.revokeToken(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(request(OTHER_USERS_FULL_TOKEN, "root"), admin()))
                .expectNextMatches(response -> response.isSuccess())
                .verifyComplete();

        verify(tokenRefreshService).revokeToken(OTHER_USERS_FULL_TOKEN);
    }

    @Test
    @DisplayName("属主解析不出（令牌畸形/已失效）⇒ 非 ADMIN 一律拒绝")
    void unresolvableOwnerIsRejected() {
        lenient().when(jwtTokenValidator.extractUserIdAllowExpired(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());
        lenient().when(tokenRefreshService.revokeToken(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(
                        request(OTHER_USERS_FULL_TOKEN, "alice"), user("alice")))
                .expectErrorSatisfies(JwtTokenRevokeOwnershipTest::assertForbidden)
                .verify();

        verify(tokenRefreshService, never()).revokeToken(anyString());
    }

    @Test
    @DisplayName("属主解析抛异常（校验器报错）⇒ 拒绝，不 500、不调用撤销")
    void ownerResolutionFailureIsRejected() {
        lenient().when(jwtTokenValidator.extractUserIdAllowExpired(OTHER_USERS_FULL_TOKEN))
                .thenReturn(Mono.error(new IllegalStateException("malformed token")));
        lenient().when(tokenRefreshService.revokeToken(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(
                        request(OTHER_USERS_FULL_TOKEN, "alice"), user("alice")))
                .expectErrorSatisfies(JwtTokenRevokeOwnershipTest::assertForbidden)
                .verify();

        verifyNoInteractions(tokenRefreshService);
    }

    // ==================== issue #1301：管理员撤销无法解析的令牌不得假成功 ====================

    @Test
    @DisplayName("#1301 管理员撤销无法解析（无属主且无 jti）的令牌 ⇒ 400 INVALID_TOKEN_ID，不触发撤销")
    void adminUnparseableTokenRejectedWith400() {
        lenient().when(jwtTokenValidator.extractUserIdAllowExpired(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());
        lenient().when(jwtTokenValidator.extractJtiAllowExpired(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(request(OTHER_USERS_FULL_TOKEN, "root"), admin()))
                .expectErrorSatisfies(JwtTokenRevokeOwnershipTest::assertBadRequest)
                .verify();

        verify(tokenRefreshService, never()).revokeToken(anyString());
    }

    @Test
    @DisplayName("#1301 无属主但含有效 jti 的令牌 ⇒ 可定位，管理员仍可撤销（不破坏既有能力）")
    void adminTokenWithOnlyJtiIsStillRevocable() {
        lenient().when(jwtTokenValidator.extractUserIdAllowExpired(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());
        lenient().when(jwtTokenValidator.extractJtiAllowExpired(OTHER_USERS_FULL_TOKEN))
                .thenReturn(Mono.just("jti-of-target"));
        when(tokenRefreshService.revokeToken(OTHER_USERS_FULL_TOKEN)).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(request(OTHER_USERS_FULL_TOKEN, "root"), admin()))
                .expectNextMatches(response -> response.isSuccess())
                .verifyComplete();

        verify(tokenRefreshService).revokeToken(OTHER_USERS_FULL_TOKEN);
    }

    @Test
    @DisplayName("#1301 管理员撤销空白令牌 ⇒ 400 INVALID_TOKEN_ID")
    void adminBlankTokenRejectedWith400() {
        StepVerifier.create(controller.revokeToken(request(null, "root"), admin()))
                .expectErrorSatisfies(JwtTokenRevokeOwnershipTest::assertBadRequest)
                .verify();

        verifyNoInteractions(tokenRefreshService);
    }

    @Test
    @DisplayName("#1301 管理员撤销持久化里查不到的 tokenHash ⇒ 400 INVALID_TOKEN_ID")
    void adminUnknownTokenHashRejectedWith400() {
        ReflectionTestUtils.setField(controller, "jwtPersistenceService", jwtPersistenceService);
        lenient().when(jwtPersistenceService.findByTokenHash("unknown-hash")).thenReturn(Mono.empty());

        StepVerifier.create(controller.revokeToken(request("unknown-hash", "root"), admin()))
                .expectErrorSatisfies(JwtTokenRevokeOwnershipTest::assertBadRequest)
                .verify();

        verify(tokenRefreshService, never()).revokeToken(anyString());
    }

    @Test
    @DisplayName("#1301 按哈希撤销而持久化管理服务未启用 ⇒ 不得返回「撤销成功」（原假成功路径）")
    void hashWithoutManagementServiceDoesNotFakeSuccess() {
        // 属主校验能通过（持久化记录属主=本人），但真正执行撤销的管理服务不在 ⇒ 旧代码返回 200 假成功
        ReflectionTestUtils.setField(controller, "jwtPersistenceService", jwtPersistenceService);
        JwtTokenInfo info = new JwtTokenInfo();
        info.setUserId("alice");
        lenient().when(jwtPersistenceService.findByTokenHash("hash-of-alice-token")).thenReturn(Mono.just(info));

        StepVerifier.create(controller.revokeToken(request("hash-of-alice-token", "alice"), user("alice")))
                .expectErrorMatches(error -> error.getMessage() != null
                        && error.getMessage().contains("令牌撤销失败"))
                .verify();

        verifyNoInteractions(tokenRefreshService);
    }
}
