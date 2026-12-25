package org.unreal.modelrouter.monitor.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetException;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetLevel;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetPeriod;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetScopeType;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetStatus;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetStatusService;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.constants.ErrorCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("B2 预算实时状态 API：委托 service.list()/get(id)，不存在传播 NOT_FOUND（#2057）")
class CostBudgetMonitoringControllerTest {

    @Mock
    private CostBudgetStatusService statusService;

    private CostBudgetMonitoringController controller;

    @BeforeEach
    void setUp() {
        controller = new CostBudgetMonitoringController(statusService);
    }

    private CostBudgetStatus status() {
        return new CostBudgetStatus(3L, CostBudgetScopeType.GLOBAL, "*", CostBudgetPeriod.DAILY, "USD",
                new BigDecimal("100"), new BigDecimal("85"), new BigDecimal("15"), new BigDecimal("0.850000"),
                CostBudgetLevel.WARNING, true, LocalDateTime.of(2026, 12, 25, 0, 0),
                LocalDateTime.of(2026, 12, 26, 0, 0), LocalDateTime.of(2026, 12, 25, 12, 0));
    }

    @Test
    @DisplayName("GET /api/monitoring/quota/budgets 返回实时状态列表（含停用项由 service 决定）")
    void listDelegates() {
        final CostBudgetStatus status = status();
        when(statusService.list()).thenReturn(List.of(status));

        final ResponseEntity<RouterResponse<List<CostBudgetStatus>>> response = controller.list();

        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().isSuccess());
        assertEquals(List.of(status), response.getBody().getData());
        assertEquals(CostBudgetLevel.WARNING, response.getBody().getData().get(0).level());
        assertTrue(response.getBody().getData().get(0).enabled());
    }

    @Test
    @DisplayName("GET /api/monitoring/quota/budgets/{id} 返回单个状态")
    void getDelegates() {
        final CostBudgetStatus status = status();
        when(statusService.get(3L)).thenReturn(status);

        final ResponseEntity<RouterResponse<CostBudgetStatus>> response = controller.get(3L);

        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().isSuccess());
        assertEquals(status, response.getBody().getData());
    }

    @Test
    @DisplayName("GET 单个不存在的预算：service 抛自带 404 语义的 ApiException 子类（不返回空 success）")
    void getMissingPropagatesNotFound() {
        when(statusService.get(999L)).thenThrow(CostBudgetException.notFound(999L));

        final CostBudgetException ex = assertThrows(CostBudgetException.class, () -> controller.get(999L));
        assertEquals(CostBudgetException.Kind.NOT_FOUND, ex.getKind());
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        assertEquals(ErrorCode.NOT_FOUND.code(), ex.getErrorCode());
    }
}
