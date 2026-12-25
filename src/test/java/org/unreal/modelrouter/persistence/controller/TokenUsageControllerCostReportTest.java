package org.unreal.modelrouter.persistence.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.auth.security.permission.PermissionCodes;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.monitor.dto.CostReportDTO;
import org.unreal.modelrouter.monitor.service.TokenUsageService;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v3.11 B3（#2058）：GET /api/token-usage/cost-report 的数据范围解析与返回契约。
 */
@ExtendWith(MockitoExtension.class)
class TokenUsageControllerCostReportTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 25, 0, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 26, 0, 0);

    @Mock
    private TokenUsageService tokenUsageService;

    @Mock
    private DataScopeResolver dataScopeResolver;

    @InjectMocks
    private TokenUsageController controller;

    @Test
    @DisplayName("cost-report 复用 tokenusage 全局/本人读权限并透传时间窗与 scope")
    void getCostReportReusesTokenUsagePermissionsAndPassesArguments() {
        Authentication authentication = mock(Authentication.class);
        DataScope scope = DataScope.of("alice");
        CostReportDTO report = CostReportDTO.builder()
                .startTime(START).endTime(END)
                .byCurrency(List.of(CostReportDTO.CurrencyCost.builder()
                        .currency("USD").totalCost(new BigDecimal("1.50"))
                        .requestCount(2L).totalTokens(120L).build()))
                .unpricedRequestCount(1L).unpricedTotalTokens(30L).truncated(true)
                .build();
        when(dataScopeResolver.resolveWithKeys(authentication,
                PermissionCodes.MONITORING_TOKENUSAGE_READ,
                PermissionCodes.MONITORING_TOKENUSAGE_SELF_READ)).thenReturn(Mono.just(scope));
        when(tokenUsageService.getCostReport(START, END, scope)).thenReturn(report);

        ResponseEntity<RouterResponse<CostReportDTO>> result =
                controller.getCostReport(START, END, authentication).block();

        assertNotNull(result);
        assertEquals(HttpStatus.OK, result.getStatusCode());
        assertTrue(result.getBody().isSuccess());
        CostReportDTO data = result.getBody().getData();
        assertNotNull(data);
        assertEquals(1, data.getByCurrency().size());
        assertEquals("USD", data.getByCurrency().get(0).getCurrency());
        assertEquals(1L, data.getUnpricedRequestCount());
        assertTrue(data.getTruncated());
        verify(dataScopeResolver).resolveWithKeys(authentication,
                PermissionCodes.MONITORING_TOKENUSAGE_READ,
                PermissionCodes.MONITORING_TOKENUSAGE_SELF_READ);
        verify(tokenUsageService).getCostReport(START, END, scope);
    }

    @Test
    @DisplayName("未传 startTime/endTime 时把 null 交给 service 计算缺省 7 天窗口")
    void getCostReportAllowsMissingTimes() {
        Authentication authentication = mock(Authentication.class);
        DataScope scope = DataScope.unrestricted();
        when(dataScopeResolver.resolveWithKeys(any(), any(), any())).thenReturn(Mono.just(scope));
        when(tokenUsageService.getCostReport(isNull(), isNull(), eq(scope))).thenReturn(CostReportDTO.builder()
                .byCurrency(List.of()).unpricedRequestCount(0L).unpricedTotalTokens(0L).truncated(false).build());

        ResponseEntity<RouterResponse<CostReportDTO>> result =
                controller.getCostReport(null, null, authentication).block();

        assertNotNull(result);
        assertTrue(result.getBody().isSuccess());
        assertNotNull(result.getBody().getData());
        verify(tokenUsageService).getCostReport(null, null, scope);
    }

    @Test
    @DisplayName("权限解析为空时请求直接完成，不查询报表")
    void getCostReportCompletesEmptyWhenScopeDenied() {
        Authentication authentication = mock(Authentication.class);
        when(dataScopeResolver.resolveWithKeys(any(), any(), any())).thenReturn(Mono.empty());

        assertNull(controller.getCostReport(START, END, authentication).block());
        verify(tokenUsageService, never()).getCostReport(any(), any(), any());
    }
}
