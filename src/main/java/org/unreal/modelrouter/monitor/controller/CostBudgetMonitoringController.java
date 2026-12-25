package org.unreal.modelrouter.monitor.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetStatus;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetStatusService;
import org.unreal.modelrouter.common.controller.response.RouterResponse;

import java.util.List;

/**
 * 成本预算状态查询 API（落在既有 {@code /api/monitoring/quota/**} 权限规则内）。
 */
@RestController
@RequestMapping("/api/monitoring/quota/budgets")
public class CostBudgetMonitoringController {

    private final CostBudgetStatusService statusService;

    public CostBudgetMonitoringController(final CostBudgetStatusService statusService) {
        this.statusService = statusService;
    }

    /**
     * 全部预算的实时状态。
     */
    @GetMapping
    public ResponseEntity<RouterResponse<List<CostBudgetStatus>>> list() {
        return ResponseEntity.ok(RouterResponse.success(statusService.list()));
    }

    /**
     * 单个预算的实时状态；不存在时由 CostBudgetException 映射为 404。
     */
    @GetMapping("/{id}")
    public ResponseEntity<RouterResponse<CostBudgetStatus>> get(@PathVariable final Long id) {
        return ResponseEntity.ok(RouterResponse.success(statusService.get(id)));
    }
}
