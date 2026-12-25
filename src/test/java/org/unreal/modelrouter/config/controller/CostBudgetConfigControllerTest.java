package org.unreal.modelrouter.config.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetException;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetPeriod;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetRequest;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetScopeType;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetService;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetView;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("B2 预算配置 API：路由委托、状态码 201/200、非法枚举/空体 400、异常建议映射 400/404/409（#2057）")
class CostBudgetConfigControllerTest {

    @Mock
    private CostBudgetService service;

    private CostBudgetConfigController controller;

    @BeforeEach
    void setUp() {
        controller = new CostBudgetConfigController(service);
    }

    private CostBudgetView view() {
        return new CostBudgetView(2L, CostBudgetScopeType.API_KEY, "kid-a", CostBudgetPeriod.MONTHLY, "USD",
                new BigDecimal("50.00"), true, LocalDateTime.of(2026, 12, 25, 9, 0), LocalDateTime.of(2026, 12, 25, 9, 0));
    }

    @Test
    @DisplayName("GET /api/config/quota/budgets 把字符串过滤参数解析成枚举/布尔并委托 service.list")
    void listParsesFiltersAndDelegates() {
        final CostBudgetView view = view();
        when(service.list(CostBudgetScopeType.API_KEY, "kid-a", CostBudgetPeriod.MONTHLY, "USD", Boolean.TRUE))
                .thenReturn(List.of(view));

        final ResponseEntity<RouterResponse<List<CostBudgetView>>> response =
                controller.list("API_KEY", "kid-a", "MONTHLY", "USD", true);

        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().isSuccess());
        assertEquals(List.of(view), response.getBody().getData());
    }

    @Test
    @DisplayName("GET 全部过滤参数为 null 表示不过滤")
    void listWithNullFilters() {
        when(service.list(null, null, null, null, null)).thenReturn(List.of());
        final ResponseEntity<RouterResponse<List<CostBudgetView>>> response = controller.list(null, null, null, null, null);
        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().getData().isEmpty());
    }

    @Test
    @DisplayName("GET 非法枚举值（scopeType/period）→ 400 且不调用 service")
    void listRejectsInvalidEnumNames() {
        final ResponseEntity<RouterResponse<List<CostBudgetView>>> badScope =
                controller.list("TENANT", null, null, null, null);
        assertEquals(400, badScope.getStatusCode().value());
        assertFalse(badScope.getBody().isSuccess());
        assertEquals(ErrorCode.INVALID_REQUEST.code(), badScope.getBody().getErrorCode());

        final ResponseEntity<RouterResponse<List<CostBudgetView>>> badPeriod =
                controller.list(null, null, "YEARLY", null, null);
        assertEquals(400, badPeriod.getStatusCode().value());
        assertEquals(ErrorCode.INVALID_REQUEST.code(), badPeriod.getBody().getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("POST 创建成功 → 201 返回带 id 的视图")
    void createReturns201WithView() {
        final CostBudgetRequest request = new CostBudgetRequest(CostBudgetScopeType.API_KEY, "kid-a",
                CostBudgetPeriod.MONTHLY, "USD", new BigDecimal("50"), true);
        final CostBudgetView view = view();
        when(service.create(request)).thenReturn(view);

        final ResponseEntity<RouterResponse<CostBudgetView>> response = controller.create(request);

        assertEquals(201, response.getStatusCode().value());
        assertTrue(response.getBody().isSuccess());
        assertEquals(view, response.getBody().getData());
        assertEquals(2L, response.getBody().getData().id());
    }

    @Test
    @DisplayName("PUT 更新委托 service.update(id, request)，返回 200 与视图")
    void updateDelegatesAndReturns200() {
        final CostBudgetRequest request = new CostBudgetRequest(null, null, null, null, new BigDecimal("60"), false);
        final CostBudgetView view = view();
        when(service.update(2L, request)).thenReturn(view);

        final ResponseEntity<RouterResponse<CostBudgetView>> response = controller.update(2L, request);

        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().isSuccess());
        assertEquals(view, response.getBody().getData());
        verify(service).update(2L, request);
    }

    @Test
    @DisplayName("DELETE 删除成功 → 200 success，data 为 null")
    void deleteDelegatesAndReturns200() {
        final ResponseEntity<RouterResponse<Void>> response = controller.delete(2L);

        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().isSuccess());
        assertNull(response.getBody().getData());
        verify(service).delete(2L);
    }

    @Test
    @DisplayName("空请求体：POST/PUT 返回 400，不调用 service")
    void nullBodyRejectedAs400() {
        final ResponseEntity<RouterResponse<CostBudgetView>> created = controller.create(null);
        assertEquals(400, created.getStatusCode().value());
        assertFalse(created.getBody().isSuccess());
        assertEquals(ErrorCode.INVALID_REQUEST.code(), created.getBody().getErrorCode());

        final ResponseEntity<RouterResponse<CostBudgetView>> updated = controller.update(2L, null);
        assertEquals(400, updated.getStatusCode().value());
        assertEquals(ErrorCode.INVALID_REQUEST.code(), updated.getBody().getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("业务异常自带 ApiException 语义：VALIDATION→400 INVALID_REQUEST；NOT_FOUND→404 NOT_FOUND；CONFLICT→409 CONFLICT_STATE；保留消息，由中央处理器输出")
    void exceptionCarriesStatusAndErrorCode() {
        final CostBudgetException validation = CostBudgetException.validation("金额必须大于 0");
        assertEquals(400, validation.getStatus().value());
        assertEquals(ErrorCode.INVALID_REQUEST.code(), validation.getErrorCode());
        assertEquals("金额必须大于 0", validation.getMessage());

        final CostBudgetException notFound = CostBudgetException.notFound(9L);
        assertEquals(404, notFound.getStatus().value());
        assertEquals(ErrorCode.NOT_FOUND.code(), notFound.getErrorCode());

        final CostBudgetException conflict = CostBudgetException.conflict("同范围同周期同币种预算已存在");
        assertEquals(409, conflict.getStatus().value());
        assertEquals(ErrorCode.CONFLICT_STATE.code(), conflict.getErrorCode());
        assertEquals("同范围同周期同币种预算已存在", conflict.getMessage());
    }
}
