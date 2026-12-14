package org.unreal.modelrouter.monitor.callhistory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryRecordDTO;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * #1259：{@code POST /api/call-history/record} 的属主校验必须覆盖 JWT 主体。
 *
 * <p>该端点在 RBAC 豁免清单上（只要求已认证），请求体里的 {@code apiKeyId} / {@code userId} 由调用方自填、
 * 服务层原样落库。issue #698 只补了「API Key 主体只能写自己」，非 {@code ApiKeyAuthentication} 的主体
 * 一律放行 —— 于是任意普通 JWT 账号都能把伪造的调用记录写到他人名下，污染看板与审计取证。</p>
 *
 * <p>本测试覆盖三分支：API Key 写自己放行 / 管理员代报放行 / 其余主体拒绝。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("#1259 调用历史摄取面的跨主体写入")
class ApiCallHistoryCrossPrincipalWriteTest {

    @Mock
    private ApiCallHistoryService callHistoryService;

    @Mock
    private ApiCallHistoryRecorder callHistoryRecorder;

    @Mock
    private SecurityAuditService securityAuditService;

    @Mock
    private DataScopeResolver dataScopeResolver;

    @InjectMocks
    private ApiCallHistoryController controller;

    private static CallHistoryRecordDTO recordClaiming(final String apiKeyId, final String userId) {
        return CallHistoryRecordDTO.builder()
                .apiKeyId(apiKeyId)
                .userId(userId)
                .requestPath("/v1/chat/completions")
                .requestMethod("POST")
                .build();
    }

    private static Authentication jwtUser(final String name, final String... roles) {
        return UsernamePasswordAuthenticationToken.authenticated(
                name, null,
                List.of(roles).stream().map(SimpleGrantedAuthority::new).toList());
    }

    private static ApiKeyAuthentication apiKeyOf(final String keyId, final String owner) {
        final ApiKeyAuthentication auth = new ApiKeyAuthentication(keyId, "sk-a", List.of("chat"));
        auth.setDetails(ApiKey.builder().keyId(keyId).createdBy(owner).build());
        return auth;
    }

    @Nested
    @DisplayName("普通 JWT 主体（修复前会被放行）")
    class PlainJwt {

        @Test
        @DisplayName("CPW-1259-001 普通用户用他人 apiKeyId 写记录 ⇒ 403，不落库")
        void plainUserCannotWriteOthersApiKey() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-victim", "user-victim"),
                    jwtUser("alice", "ROLE_USER"));

            assertEquals(ErrorCode.FORBIDDEN.status().value(), response.getStatusCode().value());
            assertNotNull(response.getBody());
            assertTrue(response.getBody().getMessage().contains("摄取面"),
                    "拒绝文案应指出这是摄取面，实际: " + response.getBody().getMessage());
            verify(callHistoryService, never()).record(any());
        }

        @Test
        @DisplayName("CPW-1259-002 只读账号（VIEWER）同样被拒")
        void viewerCannotWrite() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-victim", "user-victim"),
                    jwtUser("bob", "ROLE_VIEWER"));

            assertEquals(ErrorCode.FORBIDDEN.status().value(), response.getStatusCode().value());
            verify(callHistoryService, never()).record(any());
        }

        @Test
        @DisplayName("CPW-1259-003 未声明 apiKeyId 的普通用户也被拒（摄取面不接受该主体）")
        void plainUserCannotWriteEvenWithoutApiKeyId() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming(null, "user-self"),
                    jwtUser("carol", "ROLE_USER"));

            assertEquals(ErrorCode.FORBIDDEN.status().value(), response.getStatusCode().value());
            verify(callHistoryService, never()).record(any());
        }
    }

    @Nested
    @DisplayName("管理员")
    class Administrator {

        @Test
        @DisplayName("CPW-1259-004 管理员可代报他人记录")
        void adminCanWriteOnBehalf() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-victim", "user-victim"),
                    jwtUser("root", "ROLE_ADMIN"));

            assertEquals(200, response.getStatusCode().value());
            verify(callHistoryService).record(any());
        }
    }

    @Nested
    @DisplayName("API Key 主体（#698 既有行为，不能被 #1259 改坏）")
    class ApiKeyPrincipal {

        @Test
        @DisplayName("CPW-1259-005 写自己的 apiKeyId 放行")
        void apiKeyCanWriteOwn() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-a", "user-a"),
                    apiKeyOf("key-a", "user-a"));

            assertEquals(200, response.getStatusCode().value());
            verify(callHistoryService).record(any());
        }

        @Test
        @DisplayName("CPW-1259-006 写他人 apiKeyId 仍被拒")
        void apiKeyCannotWriteOthers() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-b", "user-b"),
                    new ApiKeyAuthentication("key-a", "sk-a", List.of("chat")));

            assertEquals(ErrorCode.FORBIDDEN.status().value(), response.getStatusCode().value());
            verify(callHistoryService, never()).record(any());
        }

        // ==================== #1860：userId 归属 ====================

        @Test
        @DisplayName("#1860 声明他人 userId：403 且不落库")
        void apiKeyClaimingForeignUserId_isRejected() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-a", "victim"),
                    apiKeyOf("key-a", "owner"));

            assertEquals(ErrorCode.FORBIDDEN.status().value(), response.getStatusCode().value());
            verify(callHistoryService, never()).record(any());
        }

        @Test
        @DisplayName("#1860 apiKeyId 为空但声明他人 userId：403")
        void apiKeyWithoutKeyIdClaimingForeignUserId_isRejected() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming(null, "victim"),
                    apiKeyOf("key-a", "owner"));

            assertEquals(ErrorCode.FORBIDDEN.status().value(), response.getStatusCode().value());
            verify(callHistoryService, never()).record(any());
        }

        @Test
        @DisplayName("#1860 声明与属主一致的 userId：放行")
        void apiKeyWithMatchingUserId_isAccepted() {
            final CallHistoryRecordDTO record = recordClaiming("key-a", "owner");
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    record, apiKeyOf("key-a", "owner"));

            assertEquals(200, response.getStatusCode().value());
            verify(callHistoryService).record(record);
        }

        @Test
        @DisplayName("#1860 未声明 userId/apiKeyId：由 Key 属主与当前 Key 补写")
        void apiKeyWithoutClaims_fillsOwnership() {
            final CallHistoryRecordDTO record = recordClaiming(null, null);
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    record, apiKeyOf("key-a", "owner"));

            assertEquals(200, response.getStatusCode().value());
            assertEquals("key-a", record.getApiKeyId());
            assertEquals("owner", record.getUserId());
            verify(callHistoryService).record(record);
        }

        @Test
        @DisplayName("#1860 认证详情缺失时声明 userId：403（无法核对属主即拒绝）")
        void apiKeyWithoutDetailsClaimingUserId_isRejected() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-a", "victim"),
                    new ApiKeyAuthentication("key-a", "sk-a", List.of("chat")));

            assertEquals(ErrorCode.FORBIDDEN.status().value(), response.getStatusCode().value());
            verify(callHistoryService, never()).record(any());
        }

        @Test
        @DisplayName("#1860 管理员代报他人 userId：保留放行")
        void administratorClaimingOtherUserId_isAccepted() {
            final ResponseEntity<RouterResponse<Void>> response = controller.record(
                    recordClaiming("key-victim", "user-victim"),
                    jwtUser("root", "ROLE_ADMIN"));

            assertEquals(200, response.getStatusCode().value());
            verify(callHistoryService).record(any());
        }
    }
}
