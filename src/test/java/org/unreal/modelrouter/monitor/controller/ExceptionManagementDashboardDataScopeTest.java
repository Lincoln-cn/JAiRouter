package org.unreal.modelrouter.monitor.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.unreal.modelrouter.auth.security.dto.ApiKeyListVO;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.monitor.dto.ExceptionEventDTO;
import org.unreal.modelrouter.monitor.dto.ExceptionStatisticsDTO;
import org.unreal.modelrouter.monitor.service.ExceptionManagementService;
import org.unreal.modelrouter.monitor.monitoring.error.ExceptionPersistenceService;
import org.unreal.modelrouter.persistence.jpa.entity.ExceptionEventEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ExceptionEventRepository;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * #1293：{@code /api/exceptions/dashboard} 必须接数据范围。
 *
 * <p>用真实 {@link ExceptionManagementService}（内存按 ownership 过滤）+ 真实
 * {@link DataScopeResolver}，只 mock 仓储（返回混合行）与 API Key 列表 ——
 * 受限用户只能看到自己范围内的异常统计，全局权限用户看到全量。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("#1293 异常仪表盘数据范围")
class ExceptionManagementDashboardDataScopeTest {

    @Mock
    private ExceptionEventRepository exceptionEventRepository;

    @Mock
    private ExceptionPersistenceService exceptionPersistenceService;

    @Mock
    private ApiKeyService apiKeyService;

    private ExceptionManagementController controller;

    private static ExceptionEventEntity row(String userId, String apiKeyId) {
        ExceptionEventEntity entity = new ExceptionEventEntity();
        entity.setEventId("e-" + userId + "-" + apiKeyId);
        entity.setExceptionType("NullPointerException");
        entity.setErrorCategory("SYSTEM");
        entity.setOperation("chat");
        entity.setHttpStatus("500");
        entity.setClientIp("10.0.0.1");
        entity.setOccurredAt(LocalDateTime.of(2026, 11, 19, 10, 30));
        entity.setIsAggregated(false);
        entity.setUserId(userId);
        entity.setApiKeyId(apiKeyId);
        return entity;
    }

    private static Authentication user(String name, String authority) {
        return new UsernamePasswordAuthenticationToken(name, "n/a", List.of(new SimpleGrantedAuthority(authority)));
    }

    @BeforeEach
    void setUp() {
        ExceptionManagementService service =
                new ExceptionManagementService(exceptionEventRepository, exceptionPersistenceService);
        controller = new ExceptionManagementController(service, new DataScopeResolver(apiKeyService));

        // 混合行：alice 2 条、bob 3 条
        when(exceptionEventRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(
                        row("alice", "key-a"), row("alice", "key-b"),
                        row("bob", "key-b"), row("bob", "key-x"), row("bob", "key-x"))));
        // 不受限视角的全量口径（聚合统计 + 全量最近事件）：5 条混合行
        when(exceptionPersistenceService.getExceptionStatistics(any(), any()))
                .thenReturn(Map.of(
                        "total", 5L,
                        "byType", Map.of("NullPointerException", 5L),
                        "byCategory", Map.of("SYSTEM", 5L)));
        when(exceptionEventRepository.findRecentEvents(5))
                .thenReturn(List.of(row("alice", "key-a"), row("alice", "key-b"),
                        row("bob", "key-b"), row("bob", "key-x"), row("bob", "key-x")));
        when(apiKeyService.getAllApiKeysVO()).thenReturn(Mono.just(new ApiKeyListVO()));
    }

    @Test
    @DisplayName("受限用户：仪表盘统计只算自己范围内的异常")
    void dashboardScopedForRestrictedUser() {
        Map<String, Object> data = controller
                .getDashboardData(null, null, user("alice", "monitoring:exceptions:self:read"))
                .block().getBody().getData();

        ExceptionStatisticsDTO statistics = (ExceptionStatisticsDTO) data.get("statistics");
        assertEquals(2L, statistics.getTotalCount(), "受限用户只应看到自己范围内的异常统计");

        @SuppressWarnings("unchecked")
        List<ExceptionEventDTO> recent = (List<ExceptionEventDTO>) data.get("recentEvents");
        assertFalse(recent.isEmpty(), "本人范围内应有最近事件");
        assertTrue(recent.stream().allMatch(event -> "alice".equals(event.getUserId())),
                "最近事件不得包含他人数据");
    }

    @Test
    @DisplayName("全局权限用户：仪表盘仍是全量")
    void dashboardFullForUnrestrictedUser() {
        Map<String, Object> data = controller
                .getDashboardData(null, null, user("admin", "monitoring:exceptions:read"))
                .block().getBody().getData();

        ExceptionStatisticsDTO statistics = (ExceptionStatisticsDTO) data.get("statistics");
        assertEquals(5L, statistics.getTotalCount(), "全局权限用户应看到全量异常统计");

        @SuppressWarnings("unchecked")
        List<ExceptionEventDTO> recent = (List<ExceptionEventDTO>) data.get("recentEvents");
        assertEquals(5, recent.size(), "全局权限用户的最近事件应是全量");
    }
}
