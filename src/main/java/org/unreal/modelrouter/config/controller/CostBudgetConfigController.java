package org.unreal.modelrouter.config.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetPeriod;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetRequest;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetScopeType;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetService;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetView;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;

import java.util.List;

/**
 * 成本预算配置 API（落在既有 {@code /api/config/quota/**} 权限规则内）。
 */
@RestController
@RequestMapping("/api/config/quota/budgets")
public class CostBudgetConfigController {

    private final CostBudgetService budgetService;

    public CostBudgetConfigController(final CostBudgetService budgetService) {
        this.budgetService = budgetService;
    }

    /**
     * 列表；可按范围/周期/币种/启用状态过滤。
     */
    @GetMapping
    public ResponseEntity<RouterResponse<List<CostBudgetView>>> list(
            @RequestParam(required = false) final String scopeType,
            @RequestParam(required = false) final String scopeId,
            @RequestParam(required = false) final String period,
            @RequestParam(required = false) final String currency,
            @RequestParam(required = false) final Boolean enabled) {
        final CostBudgetScopeType parsedScopeType;
        final CostBudgetPeriod parsedPeriod;
        try {
            parsedScopeType = scopeType == null || scopeType.isBlank()
                    ? null : CostBudgetScopeType.valueOf(scopeType.trim());
            parsedPeriod = period == null || period.isBlank()
                    ? null : CostBudgetPeriod.valueOf(period.trim());
        } catch (final IllegalArgumentException ex) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("invalid scopeType or period", ErrorCode.INVALID_REQUEST.code()));
        }
        return ResponseEntity.ok(RouterResponse.success(
                budgetService.list(parsedScopeType, scopeId, parsedPeriod, currency, enabled)));
    }

    /**
     * 新建预算。
     */
    @PostMapping
    public ResponseEntity<RouterResponse<CostBudgetView>> create(@RequestBody(required = false) final CostBudgetRequest request) {
        if (request == null) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("request body is required", ErrorCode.INVALID_REQUEST.code()));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(RouterResponse.success(budgetService.create(request)));
    }

    /**
     * 更新预算（局部字段更新）。
     */
    @PutMapping("/{id}")
    public ResponseEntity<RouterResponse<CostBudgetView>> update(@PathVariable final Long id,
                                                                 @RequestBody(required = false) final CostBudgetRequest request) {
        if (request == null) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error("request body is required", ErrorCode.INVALID_REQUEST.code()));
        }
        return ResponseEntity.ok(RouterResponse.success(budgetService.update(id, request)));
    }

    /**
     * 删除预算。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<RouterResponse<Void>> delete(@PathVariable final Long id) {
        budgetService.delete(id);
        return ResponseEntity.ok(RouterResponse.<Void>success());
    }
}
