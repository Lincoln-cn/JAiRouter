package org.unreal.modelrouter.monitor.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleRequest;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleHistoryService;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleService;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleViews;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 自定义告警规则管理 API（v3.13 主题 A1，issue #2163）。
 *
 * <p>端点：分页列表、创建、详情、更新、删除、启用、禁用、可告警指标目录，
 * 以及规则触发/恢复历史的分页查询（A3，issue #2165：单规则与全局两个入口）。
 * 规则的评估、状态机与通知属于 A2，不在本控制器内。
 * 写操作成功后记录安全审计事件（{@code ALERT_RULE_*_*}）；读操作不审计。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/monitoring/alert-rules")
public class AlertRuleController {

    private static final String RESOURCE = "alert_rule";

    private final AlertRuleService service;
    private final AlertRuleHistoryService historyService;
    private final SecurityAuditService securityAuditService;

    public AlertRuleController(final AlertRuleService service,
                               final AlertRuleHistoryService historyService,
                               final SecurityAuditService securityAuditService) {
        this.service = service;
        this.historyService = historyService;
        this.securityAuditService = securityAuditService;
    }

    @GetMapping
    public Mono<ResponseEntity<RouterResponse<Page<AlertRuleViews.AlertRuleView>>>> list(
            @RequestParam(value = "page", defaultValue = "0") final int page,
            @RequestParam(value = "size", defaultValue = "20") final int size,
            @RequestParam(value = "enabled", required = false) final Boolean enabled,
            @RequestParam(value = "severity", required = false) final String severity,
            @RequestParam(value = "metric", required = false) final String metric,
            @RequestParam(value = "keyword", required = false) final String keyword) {
        return execute(() -> service.list(page, size, enabled, severity, metric, keyword));
    }

    @PostMapping
    public Mono<ResponseEntity<RouterResponse<AlertRuleViews.AlertRuleView>>> create(
            final Authentication authentication,
            @RequestBody final AlertRuleRequest request) {
        final String operator = operatorOf(authentication);
        return execute(() -> {
            final AlertRuleViews.AlertRuleView view = service.create(request, operator);
            audit(AuditEventType.ALERT_RULE_CREATED.name(), "CREATE", operator,
                    auditData(view, "创建告警规则"));
            return view;
        }, HttpStatus.CREATED);
    }

    @GetMapping("/{id}")
    public Mono<ResponseEntity<RouterResponse<AlertRuleViews.AlertRuleView>>> get(
            @PathVariable("id") final Long id) {
        return execute(() -> service.get(id));
    }

    @PutMapping("/{id}")
    public Mono<ResponseEntity<RouterResponse<AlertRuleViews.AlertRuleView>>> update(
            final Authentication authentication,
            @PathVariable("id") final Long id,
            @RequestBody final AlertRuleRequest request) {
        final String operator = operatorOf(authentication);
        return execute(() -> {
            final AlertRuleViews.AlertRuleView view = service.update(id, request, operator);
            audit(AuditEventType.ALERT_RULE_UPDATED.name(), "UPDATE", operator,
                    auditData(view, "更新告警规则"));
            return view;
        });
    }

    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<RouterResponse<Void>>> delete(
            final Authentication authentication,
            @PathVariable("id") final Long id) {
        final String operator = operatorOf(authentication);
        return Mono.fromRunnable(() -> {
                    final AlertRuleViews.AlertRuleView view = service.delete(id);
                    audit(AuditEventType.ALERT_RULE_DELETED.name(), "DELETE", operator,
                            auditData(view, "删除告警规则"));
                })
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(ResponseEntity.ok(RouterResponse.<Void>success()));
    }

    @PostMapping("/{id}/enable")
    public Mono<ResponseEntity<RouterResponse<AlertRuleViews.AlertRuleView>>> enable(
            final Authentication authentication,
            @PathVariable("id") final Long id) {
        return setEnabled(authentication, id, true);
    }

    @PostMapping("/{id}/disable")
    public Mono<ResponseEntity<RouterResponse<AlertRuleViews.AlertRuleView>>> disable(
            final Authentication authentication,
            @PathVariable("id") final Long id) {
        return setEnabled(authentication, id, false);
    }

    /**
     * 可告警指标目录（5 项白名单）。
     */
    @GetMapping("/metrics")
    public Mono<ResponseEntity<RouterResponse<List<AlertRuleViews.MetricInfo>>>> metrics() {
        return execute(service::catalog);
    }

    /**
     * 全局告警历史（所有规则，含已删除规则的历史），按发生时间倒序分页。
     */
    @GetMapping("/history")
    public Mono<ResponseEntity<RouterResponse<Page<AlertRuleViews.HistoryView>>>> history(
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "eventType", required = false) final String eventType,
            @RequestParam(value = "page", defaultValue = "0") final int page,
            @RequestParam(value = "size", defaultValue = "20") final int size) {
        return execute(() -> historyService.page(null, from, to, eventType, page, size));
    }

    /**
     * 单个规则的告警历史，按发生时间倒序分页。规则删除后历史保留，查询不校验规则是否存在。
     */
    @GetMapping("/{id}/history")
    public Mono<ResponseEntity<RouterResponse<Page<AlertRuleViews.HistoryView>>>> ruleHistory(
            @PathVariable("id") final Long id,
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "eventType", required = false) final String eventType,
            @RequestParam(value = "page", defaultValue = "0") final int page,
            @RequestParam(value = "size", defaultValue = "20") final int size) {
        return execute(() -> historyService.page(id, from, to, eventType, page, size));
    }

    private Mono<ResponseEntity<RouterResponse<AlertRuleViews.AlertRuleView>>> setEnabled(
            final Authentication authentication, final Long id, final boolean enabled) {
        final String operator = operatorOf(authentication);
        return execute(() -> {
            final AlertRuleViews.AlertRuleView view = service.setEnabled(id, enabled, operator);
            audit(AuditEventType.ALERT_RULE_STATUS_CHANGED.name(), enabled ? "ENABLE" : "DISABLE", operator,
                    statusAuditData(view, enabled));
            return view;
        });
    }

    private <T> Mono<ResponseEntity<RouterResponse<T>>> execute(final Supplier<T> action) {
        return execute(action, HttpStatus.OK);
    }

    private <T> Mono<ResponseEntity<RouterResponse<T>>> execute(final Supplier<T> action, final HttpStatus status) {
        return Mono.fromCallable(action::get)
                .subscribeOn(Schedulers.boundedElastic())
                .map(data -> ResponseEntity.status(status).body(RouterResponse.success(data)));
    }

    private static Map<String, Object> auditData(final AlertRuleViews.AlertRuleView view, final String detail) {
        return Map.of(
                "ruleId", view.id(),
                "ruleName", view.name(),
                "detail", detail);
    }

    private static Map<String, Object> statusAuditData(final AlertRuleViews.AlertRuleView view, final boolean enabled) {
        return Map.of(
                "ruleId", view.id(),
                "ruleName", view.name(),
                "enabled", enabled,
                "detail", enabled ? "启用告警规则" : "禁用告警规则");
    }

    private void audit(final String eventType, final String action, final String operator,
                       final Map<String, Object> detail) {
        try {
            final SecurityAuditEvent event = SecurityAuditEvent.builder()
                    .eventType(eventType)
                    .userId(operator)
                    .resource(RESOURCE)
                    .action(action)
                    .success(true)
                    .additionalData(detail)
                    .build();
            securityAuditService.recordEvent(event).subscribe(null,
                    error -> log.warn("记录告警规则审计失败: eventType={}, error={}", eventType, error.getMessage()));
        } catch (RuntimeException ex) {
            log.warn("记录告警规则审计失败: eventType={}, error={}", eventType, ex.getMessage());
        }
    }

    private static String operatorOf(final Authentication authentication) {
        if (authentication == null) {
            return "system";
        }
        final String name = authentication.getName();
        return name == null || name.isBlank() ? "system" : name;
    }
}
