package org.unreal.modelrouter.persistence.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.monitor.dto.TokenUsageRecordDTO;
import org.unreal.modelrouter.monitor.dto.TokenUsageStatisticsDTO;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.monitor.service.TokenUsageService;

import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * TokenUsageController 单元测试
 * 
 * <p>测试 Token 使用量统计功能</p>
 *
 * @version v2.7.6
 * @since 2025-01-17
 */
@DisplayName("TokenUsageController RESTful 接口测试")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TokenUsageControllerTest {

    @Mock
    private TokenUsageService tokenUsageService;

    @Mock
    private DataScopeResolver dataScopeResolver;

    @InjectMocks
    private TokenUsageController controller;

    private TokenUsageRecordDTO testRecord;
    private TokenUsageEntity testEntity;
    private TokenUsageStatisticsDTO testStats;

    @BeforeEach
    void setUp() {
        when(dataScopeResolver.resolveWithKeys(any(), any(), any())).thenReturn(Mono.just(DataScope.unrestricted()));
        testRecord = new TokenUsageRecordDTO();
        testRecord.setModelName("gpt-4");
        testRecord.setServiceType("chat");
        testRecord.setPromptTokens(100L);
        testRecord.setCompletionTokens(200L);
        testRecord.setTotalTokens(300L);

        testEntity = new TokenUsageEntity();
        testEntity.setId(1L);
        testEntity.setModelName("gpt-4");
        testEntity.setServiceType("chat");

        testStats = new TokenUsageStatisticsDTO();
        testStats.setTotalRequests(10L);
        testStats.setTotalPromptTokens(1000L);
        testStats.setTotalCompletionTokens(2000L);
        testStats.setTotalTokens(3000L);
        testStats.setStartTime(LocalDateTime.now().minusDays(7));
        testStats.setEndTime(LocalDateTime.now());
    }

    // ==================== 记录使用量测试 ====================

    @Nested
    @DisplayName("POST /api/token-usage/record - 记录使用量测试")
    class RecordTokenUsageTests {

        @Test
        @DisplayName("TOKEN-001: 成功记录Token使用量")
        void testRecordTokenUsage_success() {
            // Given
            doNothing().when(tokenUsageService).recordTokenUsage(any());

            // When
            ResponseEntity<RouterResponse<Void>> result = controller.recordTokenUsage(testRecord, null);

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertTrue(result.getBody().isSuccess());
            verify(tokenUsageService).recordTokenUsage(testRecord);
        }
    }

    // ==================== 批量记录测试 ====================

    @Nested
    @DisplayName("POST /api/token-usage/record/batch - 批量记录测试")
    class RecordTokenUsageBatchTests {

        @Test
        @DisplayName("TOKEN-002: 成功批量记录")
        void testRecordTokenUsageBatch_success() {
            // Given
            doNothing().when(tokenUsageService).recordTokenUsageBatch(anyList());

            // When
            ResponseEntity<RouterResponse<Void>> result = controller.recordTokenUsageBatch(List.of(testRecord), null);

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertTrue(result.getBody().isSuccess());
        }
    }

    // ==================== 写入属主校验测试（issue #254） ====================

    @Nested
    @DisplayName("POST /api/token-usage/record[/batch] - 属主校验（issue #254）")
    class OwnershipTests {

        private Authentication apiKeyOf(final String keyId) {
            return new ApiKeyAuthentication(keyId, "sk-test", List.of("chat"));
        }

        private Authentication apiKeyOf(final String keyId, final String owner) {
            final ApiKeyAuthentication auth = new ApiKeyAuthentication(keyId, "sk-test", List.of("chat"));
            auth.setDetails(ApiKey.builder().keyId(keyId).createdBy(owner).build());
            return auth;
        }

        private Authentication jwtPrincipal() {
            return new UsernamePasswordAuthenticationToken(
                    "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        }

        private Authentication viewerPrincipal() {
            return new UsernamePasswordAuthenticationToken(
                    "viewer", null, List.of(new SimpleGrantedAuthority("ROLE_VIEWER")));
        }

        @Test
        @DisplayName("API Key 主体上报他人 apiKeyId：403 且不落库")
        void apiKeyClaimingOtherKeyId_isRejected() {
            testRecord.setApiKeyId("other-key");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key"));

            assertEquals(HttpStatus.FORBIDDEN, result.getStatusCode());
            assertFalse(result.getBody().isSuccess());
            verify(tokenUsageService, never()).recordTokenUsage(any());
        }

        @Test
        @DisplayName("API Key 主体上报自身 apiKeyId：放行")
        void apiKeyClaimingOwnKeyId_isAccepted() {
            testRecord.setApiKeyId("my-key");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key"));

            assertEquals(HttpStatus.OK, result.getStatusCode());
            verify(tokenUsageService).recordTokenUsage(testRecord);
        }

        @Test
        @DisplayName("API Key 主体未声明 apiKeyId：放行（无从矛盾）")
        void apiKeyWithoutClaimedKeyId_isAccepted() {
            testRecord.setApiKeyId(null);

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key"));

            assertEquals(HttpStatus.OK, result.getStatusCode());
            verify(tokenUsageService).recordTokenUsage(testRecord);
        }

        @Test
        @DisplayName("普通 JWT 主体（非管理员）声明他人 apiKeyId：403 且不落库（issue #1059）")
        void jwtPrincipalClaimingOtherKeyId_isRejected() {
            testRecord.setApiKeyId("other-key");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, viewerPrincipal());

            assertEquals(HttpStatus.FORBIDDEN, result.getStatusCode());
            assertFalse(result.getBody().isSuccess());
            verify(tokenUsageService, never()).recordTokenUsage(any());
        }

        @Test
        @DisplayName("管理员 JWT 主体代报：放行")
        void administratorPrincipalClaimingOtherKeyId_isAccepted() {
            testRecord.setApiKeyId("other-key");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, jwtPrincipal());

            assertEquals(HttpStatus.OK, result.getStatusCode(),
                    "管理员代报保留：该端点是摄取面，管理员仍需能补录");
            verify(tokenUsageService).recordTokenUsage(testRecord);
        }

        @Test
        @DisplayName("批量写入中任一条声明他人 apiKeyId：整批 403 且不落库")
        void batchWithAnyForeignKeyId_isRejectedEntirely() {
            final TokenUsageRecordDTO own = new TokenUsageRecordDTO();
            own.setApiKeyId("my-key");
            final TokenUsageRecordDTO foreign = new TokenUsageRecordDTO();
            foreign.setApiKeyId("other-key");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsageBatch(List.of(own, foreign), apiKeyOf("my-key"));

            assertEquals(HttpStatus.FORBIDDEN, result.getStatusCode());
            verify(tokenUsageService, never()).recordTokenUsageBatch(anyList());
        }

        @Test
        @DisplayName("批量写入全部为自身 apiKeyId：放行")
        void batchWithOwnKeyIds_isAccepted() {
            final TokenUsageRecordDTO own = new TokenUsageRecordDTO();
            own.setApiKeyId("my-key");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsageBatch(List.of(own), apiKeyOf("my-key"));

            assertEquals(HttpStatus.OK, result.getStatusCode());
            verify(tokenUsageService).recordTokenUsageBatch(anyList());
        }

        // ==================== #1860：API Key 主体的 userId 归属 ====================

        @Test
        @DisplayName("#1860 API Key 声明他人 userId：403 且不落库")
        void apiKeyClaimingForeignUserId_isRejected() {
            testRecord.setApiKeyId("my-key");
            testRecord.setUserId("victim");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key", "owner"));

            assertEquals(HttpStatus.FORBIDDEN, result.getStatusCode());
            assertFalse(result.getBody().isSuccess());
            verify(tokenUsageService, never()).recordTokenUsage(any());
        }

        @Test
        @DisplayName("#1860 apiKeyId 为空但声明他人 userId：403")
        void apiKeyIdNullButForeignUserId_isRejected() {
            testRecord.setApiKeyId(null);
            testRecord.setUserId("victim");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key", "owner"));

            assertEquals(HttpStatus.FORBIDDEN, result.getStatusCode());
            verify(tokenUsageService, never()).recordTokenUsage(any());
        }

        @Test
        @DisplayName("#1860 API Key 声明与属主一致的 userId：放行")
        void apiKeyWithMatchingUserId_isAccepted() {
            testRecord.setApiKeyId("my-key");
            testRecord.setUserId("owner");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key", "owner"));

            assertEquals(HttpStatus.OK, result.getStatusCode());
            verify(tokenUsageService).recordTokenUsage(testRecord);
        }

        @Test
        @DisplayName("#1860 API Key 未声明 userId/apiKeyId：由 Key 属主与当前 Key 补写")
        void apiKeyWithoutClaims_fillsOwnership() {
            testRecord.setApiKeyId(null);
            testRecord.setUserId(null);

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key", "owner"));

            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertEquals("my-key", testRecord.getApiKeyId());
            assertEquals("owner", testRecord.getUserId());
            verify(tokenUsageService).recordTokenUsage(testRecord);
        }

        @Test
        @DisplayName("#1860 认证详情缺失时声明 userId：403（无法核对属主即拒绝）")
        void apiKeyWithoutDetailsClaimingUserId_isRejected() {
            testRecord.setApiKeyId("my-key");
            testRecord.setUserId("victim");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, apiKeyOf("my-key"));

            assertEquals(HttpStatus.FORBIDDEN, result.getStatusCode());
            verify(tokenUsageService, never()).recordTokenUsage(any());
        }

        @Test
        @DisplayName("#1860 批量任一条 userId 与属主不符：整批 403 且不落库")
        void batchWithAnyForeignUserId_isRejectedEntirely() {
            final TokenUsageRecordDTO own = new TokenUsageRecordDTO();
            own.setApiKeyId("my-key");
            own.setUserId("owner");
            final TokenUsageRecordDTO foreign = new TokenUsageRecordDTO();
            foreign.setApiKeyId("my-key");
            foreign.setUserId("victim");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsageBatch(List.of(own, foreign), apiKeyOf("my-key", "owner"));

            assertEquals(HttpStatus.FORBIDDEN, result.getStatusCode());
            verify(tokenUsageService, never()).recordTokenUsageBatch(anyList());
        }

        @Test
        @DisplayName("#1860 管理员代报他人 userId：保留放行")
        void administratorClaimingOtherUserId_isAccepted() {
            testRecord.setApiKeyId("other-key");
            testRecord.setUserId("victim");

            final ResponseEntity<RouterResponse<Void>> result =
                    controller.recordTokenUsage(testRecord, jwtPrincipal());

            assertEquals(HttpStatus.OK, result.getStatusCode());
            verify(tokenUsageService).recordTokenUsage(testRecord);
        }
    }

    // ==================== 获取统计信息测试 ====================

    @Nested
    @DisplayName("GET /api/token-usage/statistics - 获取统计信息测试")
    class GetTokenUsageStatisticsTests {

        @Test
        @DisplayName("TOKEN-003: 成功获取统计信息")
        void testGetTokenUsageStatistics_success() {
            // Given
            when(tokenUsageService.getTokenUsageStatistics(any(), any(), any())).thenReturn(testStats);

            // When
            ResponseEntity<RouterResponse<TokenUsageStatisticsDTO>> result =
                    controller.getTokenUsageStatistics(null, null, mockAuth()).block();

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertTrue(result.getBody().isSuccess());
            assertEquals(10L, result.getBody().getData().getTotalRequests());
        }
    }

    // ==================== 获取最近使用记录测试 ====================

    @Nested
    @DisplayName("GET /api/token-usage/recent - 获取最近使用记录测试")
    class GetRecentUsageTests {

        @Test
        @DisplayName("TOKEN-004: 成功获取最近使用记录")
        void testGetRecentUsage_success() {
            // Given
            when(tokenUsageService.getRecentUsage(eq(20), any())).thenReturn(List.of(testEntity));

            // When
            ResponseEntity<RouterResponse<List<TokenUsageEntity>>> result =
                    controller.getRecentUsage(20, mockAuth()).block();

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertEquals(1, result.getBody().getData().size());
        }
    }

    /** 只用于打桩的认证对象：真实判定在 DataScopeResolver，这里被整块 stub。 */
    private static Authentication mockAuth() {
        return org.mockito.Mockito.mock(Authentication.class);
    }
}
