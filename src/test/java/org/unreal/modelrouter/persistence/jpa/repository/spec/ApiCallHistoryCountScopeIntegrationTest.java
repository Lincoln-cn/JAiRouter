package org.unreal.modelrouter.persistence.jpa.repository.spec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.monitor.callhistory.ApiCallHistoryService;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.persistence.jpa.entity.ApiCallHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ApiCallHistoryRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #1304：{@code /api/call-history/count} 的按范围计数语义（真实数据库）。
 *
 * <p>验证 {@link ApiCallHistoryService#count(DataScope)} 的语义：
 * 受限范围只统计「userId 命中 或 本人密钥命中」的行，不受限范围是全量。</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@DisplayName("调用历史按范围计数（#1304）")
class ApiCallHistoryCountScopeIntegrationTest {

    @Autowired
    private ApiCallHistoryRepository repository;

    private ApiCallHistoryService service;

    private static ApiCallHistoryEntity row(String userId, String apiKeyId, String requestId) {
        return ApiCallHistoryEntity.builder()
                .traceId("t-" + requestId)
                .requestId(requestId)
                .requestMethod("POST")
                .requestPath("/v1/chat/completions")
                .serviceType("openai")
                .modelName("m")
                .httpStatusCode(200)
                .isSuccess(true)
                .responseTimeMs(12L)
                .userId(userId)
                .apiKeyId(apiKeyId)
                .createdAt(LocalDateTime.of(2026, 11, 19, 10, 30))
                .requestDate("2026-11-19")
                .requestHour(10)
                .build();
    }

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        repository.saveAll(List.of(
                row("alice", "key-a", "r1"),
                row("alice", "key-b", "r2"),
                row("bob", "key-b", "r3")));
        service = new ApiCallHistoryService(repository, new CallHistoryProperties(), null);
    }

    @Test
    @DisplayName("受限范围：只统计自己的行（userId 或本人密钥命中）")
    void scopedCountSeesOnlyOwnRows() {
        assertEquals(2L, service.count(DataScope.of("alice").withApiKeyIds(Set.of("key-a"))));
    }

    @Test
    @DisplayName("不受限范围：全量")
    void unrestrictedCountSeesAllRows() {
        assertEquals(3L, service.count(DataScope.unrestricted()));
    }
}
