package org.unreal.modelrouter.monitor.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.common.exceptionhandler.GlobalControllerExceptionHandler;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleRequest;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleService;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleHistoryService;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleViews;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 告警规则管理 API 切片测试（v3.13 主题 A1，issue #2163）。
 *
 * <p>独立 WebFlux 切片（不走 Spring Security 过滤器，权限由 PermissionClosureTest 守）：
 * 验证响应形状、状态码、参数透传、操作人传递与审计事件。</p>
 */
@DisplayName("AlertRuleController：CRUD/启停/目录/审计与错误语义")
class AlertRuleControllerTest {

    private AlertRuleService service;
    private AlertRuleHistoryService historyService;
    private SecurityAuditService auditService;
    private Authentication authentication;
    private WebTestClient client;

    @BeforeEach
    void setUp() {
        service = mock(AlertRuleService.class);
        historyService = mock(AlertRuleHistoryService.class);
        auditService = mock(SecurityAuditService.class);
        authentication = mock(Authentication.class);
        when(authentication.getName()).thenReturn("alice");
        when(auditService.recordEvent(any(SecurityAuditEvent.class))).thenReturn(Mono.empty());
        client = WebTestClient.bindToController(new AlertRuleController(service, historyService, auditService))
                .controllerAdvice(new GlobalControllerExceptionHandler())
                .webFilter((exchange, chain) -> chain.filter(
                        exchange.mutate().principal(Mono.just((Principal) authentication)).build()))
                .build();
    }

    private static String body(final WebTestClient.ResponseSpec spec) {
        byte[] bytes = spec.expectBody().returnResult().getResponseBody();
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private static AlertRuleViews.AlertRuleView view(final long id, final String name, final boolean enabled) {
        return new AlertRuleViews.AlertRuleView(id, name, "描述", "ERROR_RATE", "GT", new BigDecimal("10"),
                300, 0, "WARNING", enabled, "GLOBAL", null, 0, null, "alice", "alice",
                LocalDateTime.of(2027, 1, 1, 9, 0), LocalDateTime.of(2027, 1, 1, 9, 0), 0L,
                "FIRING", new BigDecimal("12.5"), LocalDateTime.of(2027, 1, 1, 10, 0));
    }

    private static String createJson(final String name) {
        return "{\"name\":\"" + name + "\",\"metric\":\"ERROR_RATE\",\"operator\":\"GT\","
                + "\"threshold\":10,\"severity\":\"WARNING\",\"scopeType\":\"GLOBAL\"}";
    }

    private SecurityAuditEvent captureAudit() {
        ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
        verify(auditService).recordEvent(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("列表：返回 Page 形状并透传筛选/分页参数")
    void listReturnsPageAndPassesParams() {
        when(service.list(1, 5, true, "WARNING", "ERROR_RATE", "重试"))
                .thenReturn(new PageImpl<>(List.of(view(2L, "重试率过高", true)), PageRequest.of(1, 5), 1));

        String json = body(client.get()
                .uri("/api/monitoring/alert-rules?page=1&size=5&enabled=true&severity=WARNING&metric=ERROR_RATE"
                        + "&keyword={kw}", "重试")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"success\":true"), json);
        assertTrue(json.contains("\"name\":\"重试率过高\""), json);
        assertTrue(json.contains("\"state\":\"FIRING\""), json);
        assertTrue(json.contains("\"content\":["), json);
        verify(auditService, never()).recordEvent(any());
    }

    @Test
    @DisplayName("创建：201 + data 形状 + ALERT_RULE_CREATED 审计（用户 alice，resource=alert_rule，action=CREATE）")
    void createReturns201AndAudits() {
        when(service.create(any(AlertRuleRequest.class), eq("alice"))).thenReturn(view(9L, "重试率过高", false));

        String json = body(client.post()
                .uri("/api/monitoring/alert-rules")
                .header("Content-Type", "application/json")
                .bodyValue(createJson("重试率过高"))
                .exchange()
                .expectStatus().isCreated());

        assertTrue(json.contains("\"success\":true"), json);
        assertTrue(json.contains("\"id\":9"), json);
        ArgumentCaptor<AlertRuleRequest> requestCaptor = ArgumentCaptor.forClass(AlertRuleRequest.class);
        verify(service).create(requestCaptor.capture(), eq("alice"));
        assertEquals("重试率过高", requestCaptor.getValue().name());
        assertEquals(new BigDecimal("10"), requestCaptor.getValue().threshold());

        SecurityAuditEvent event = captureAudit();
        assertEquals("ALERT_RULE_CREATED", event.getEventType());
        assertEquals("alice", event.getUserId());
        assertEquals("alert_rule", event.getResource());
        assertEquals("CREATE", event.getAction());
        assertTrue(event.isSuccess());
        assertNotNull(event.getAdditionalData());
        assertEquals(9L, ((Number) event.getAdditionalData().get("ruleId")).longValue());
        assertEquals("重试率过高", event.getAdditionalData().get("ruleName"));
    }

    @Test
    @DisplayName("创建：认证名为空白时操作人归一为 system（控制器层）")
    void createBlankAuthenticationNameBecomesSystem() {
        when(authentication.getName()).thenReturn("  ");
        when(service.create(any(AlertRuleRequest.class), eq("system"))).thenReturn(view(10L, "规则", false));

        client.post().uri("/api/monitoring/alert-rules")
                .header("Content-Type", "application/json")
                .bodyValue(createJson("规则"))
                .exchange()
                .expectStatus().isCreated();

        SecurityAuditEvent event = captureAudit();
        assertEquals("system", event.getUserId());
    }

    @Test
    @DisplayName("创建：审计抛出运行时异常不影响成功响应（fail-open）")
    void createAuditFailureDoesNotBreakResponse() {
        when(service.create(any(AlertRuleRequest.class), eq("alice"))).thenReturn(view(11L, "规则", false));
        when(auditService.recordEvent(any(SecurityAuditEvent.class))).thenThrow(new IllegalStateException("audit down"));

        String json = body(client.post().uri("/api/monitoring/alert-rules")
                .header("Content-Type", "application/json")
                .bodyValue(createJson("规则"))
                .exchange()
                .expectStatus().isCreated());

        assertTrue(json.contains("\"success\":true"), json);
    }

    @Test
    @DisplayName("详情：返回规则视图（含 state/lastValue）；不存在 → 404 + NOT_FOUND")
    void getReturnsViewAndNotFound() {
        when(service.get(1L)).thenReturn(view(1L, "重试率过高", true));

        String ok = body(client.get().uri("/api/monitoring/alert-rules/1").exchange().expectStatus().isOk());
        assertTrue(ok.contains("\"name\":\"重试率过高\""), ok);
        assertTrue(ok.contains("\"lastValue\":12.5"), ok);

        when(service.get(404L)).thenThrow(ApiException.of(ErrorCode.NOT_FOUND.code(), "告警规则不存在: 404"));
        String notFound = body(client.get().uri("/api/monitoring/alert-rules/404").exchange()
                .expectStatus().isNotFound());
        assertTrue(notFound.contains("\"errorCode\":\"NOT_FOUND\""), notFound);
        assertFalse(notFound.contains("\"success\":true"), notFound);
    }

    @Test
    @DisplayName("更新：200 + 请求体与操作人透传 + ALERT_RULE_UPDATED 审计")
    void updateReturns200AndAudits() {
        when(service.update(eq(1L), any(AlertRuleRequest.class), eq("alice")))
                .thenReturn(view(1L, "新名称", true));

        String json = body(client.put().uri("/api/monitoring/alert-rules/1")
                .header("Content-Type", "application/json")
                .bodyValue("{\"name\":\"新名称\",\"metric\":\"ERROR_RATE\",\"operator\":\"GT\","
                        + "\"threshold\":20,\"severity\":\"CRITICAL\",\"scopeType\":\"MODEL\","
                        + "\"scopeValue\":\"gpt-4o\",\"version\":3}")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"name\":\"新名称\""), json);
        ArgumentCaptor<AlertRuleRequest> requestCaptor = ArgumentCaptor.forClass(AlertRuleRequest.class);
        verify(service).update(eq(1L), requestCaptor.capture(), eq("alice"));
        assertEquals("MODEL", requestCaptor.getValue().scopeType());
        assertEquals("gpt-4o", requestCaptor.getValue().scopeValue());
        assertEquals(3L, requestCaptor.getValue().version());

        SecurityAuditEvent event = captureAudit();
        assertEquals("ALERT_RULE_UPDATED", event.getEventType());
        assertEquals("UPDATE", event.getAction());
        assertEquals("alice", event.getUserId());
    }

    @Test
    @DisplayName("更新：并发冲突 → 409 + CONFLICT_STATE")
    void updateConflictReturns409() {
        when(service.update(eq(1L), any(AlertRuleRequest.class), eq("alice")))
                .thenThrow(ApiException.of(ErrorCode.CONFLICT_STATE.code(), "告警规则已被其他人修改，请刷新后重试"));

        String json = body(client.put().uri("/api/monitoring/alert-rules/1")
                .header("Content-Type", "application/json")
                .bodyValue(createJson("新名称"))
                .exchange()
                .expectStatus().isEqualTo(409));

        assertTrue(json.contains("\"errorCode\":\"CONFLICT_STATE\""), json);
        verify(auditService, never()).recordEvent(any());
    }

    @Test
    @DisplayName("删除：200 + ALERT_RULE_DELETED 审计")
    void deleteReturnsSuccessAndAudits() {
        when(service.delete(1L)).thenReturn(view(1L, "重试率过高", true));

        String json = body(client.delete().uri("/api/monitoring/alert-rules/1").exchange().expectStatus().isOk());

        assertTrue(json.contains("\"success\":true"), json);
        SecurityAuditEvent event = captureAudit();
        assertEquals("ALERT_RULE_DELETED", event.getEventType());
        assertEquals("DELETE", event.getAction());
        assertEquals(1L, ((Number) event.getAdditionalData().get("ruleId")).longValue());
    }

    @Test
    @DisplayName("启停：enable/disable 分别传给 service.setEnabled(true/false)，审计附加 enabled 标志")
    void enableDisablePassesFlagAndAudits() {
        when(service.setEnabled(1L, true, "alice")).thenReturn(view(1L, "规则", true));
        when(service.setEnabled(1L, false, "alice")).thenReturn(view(1L, "规则", false));

        client.post().uri("/api/monitoring/alert-rules/1/enable").exchange().expectStatus().isOk();
        client.post().uri("/api/monitoring/alert-rules/1/disable").exchange().expectStatus().isOk();

        verify(service).setEnabled(1L, true, "alice");
        verify(service).setEnabled(1L, false, "alice");
        ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
        verify(auditService, times(2)).recordEvent(captor.capture());
        List<SecurityAuditEvent> events = captor.getAllValues();
        assertEquals("ALERT_RULE_STATUS_CHANGED", events.get(0).getEventType());
        assertEquals("ENABLE", events.get(0).getAction());
        assertEquals(true, events.get(0).getAdditionalData().get("enabled"));
        assertEquals("ALERT_RULE_STATUS_CHANGED", events.get(1).getEventType());
        assertEquals("DISABLE", events.get(1).getAction());
        assertEquals(false, events.get(1).getAdditionalData().get("enabled"));
    }

    @Test
    @DisplayName("指标目录：返回 5 项白名单形状，不触发审计")
    void metricsCatalogReturnsList() {
        when(service.catalog()).thenReturn(List.of(
                new AlertRuleViews.MetricInfo("REQUEST_COUNT", "请求数", "requests", "api_call_history",
                        "COUNT(*)", 30, "备注", false),
                new AlertRuleViews.MetricInfo("COST_AMOUNT", "成本金额", "currency", "token_usage",
                        "SUM(cost_amount)", 90, "备注", true)));

        String json = body(client.get().uri("/api/monitoring/alert-rules/metrics").exchange().expectStatus().isOk());

        assertTrue(json.contains("\"key\":\"REQUEST_COUNT\""), json);
        assertTrue(json.contains("\"requiresCurrency\":true"), json);
        assertTrue(json.indexOf("\"COST_AMOUNT\"") > json.indexOf("\"REQUEST_COUNT\""), "保持 service 返回顺序");
        verify(auditService, never()).recordEvent(any());
    }

    @Test
    @DisplayName("校验失败：service 抛 INVALID_PARAM → 400 且不审计")
    void validationErrorReturns400() {
        when(service.list(anyInt(), anyInt(), any(), any(), any(), any()))
                .thenThrow(ApiException.of(ErrorCode.INVALID_PARAM.code(), "size 必须在 [1, 100] 之间"));

        String json = body(client.get().uri("/api/monitoring/alert-rules?size=1000").exchange()
                .expectStatus().isBadRequest());

        assertTrue(json.contains("\"errorCode\":\"INVALID_PARAM\""), json);
        verify(auditService, never()).recordEvent(any());
    }

    private static AlertRuleViews.HistoryView historyView() {
        return new AlertRuleViews.HistoryView(
                1L, 2L, "错误率过高", "CRITICAL", "ERROR_RATE", "GTE",
                new BigDecimal("10"), new BigDecimal("12.5"), 300, 0,
                "MODEL", "gpt-x", null,
                LocalDateTime.of(2027, 1, 2, 11, 55), LocalDateTime.of(2027, 1, 2, 12, 0),
                LocalDateTime.of(2027, 1, 2, 12, 0), "FIRING", null);
    }

    @Test
    @DisplayName("全局历史：GET /history 透传筛选/分页，ruleId 传 null，返回 Page 形状且不审计")
    void globalHistoryReturnsPageAndPassesParams() {
        when(historyService.page(isNull(), eq("2027-01-01T00:00:00"), eq("2027-01-02T00:00:00"),
                eq("FIRING"), eq(1), eq(5)))
                .thenReturn(new PageImpl<>(List.of(historyView()), PageRequest.of(1, 5), 1));

        String json = body(client.get()
                .uri("/api/monitoring/alert-rules/history?from=2027-01-01T00:00:00&to=2027-01-02T00:00:00"
                        + "&eventType=FIRING&page=1&size=5")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"success\":true"), json);
        assertTrue(json.contains("\"eventType\":\"FIRING\""), json);
        assertTrue(json.contains("\"metricValue\":12.5"), json);
        assertTrue(json.contains("\"content\":["), json);
        verify(auditService, never()).recordEvent(any());
    }

    @Test
    @DisplayName("单规则历史：GET /{id}/history 透传规则 id；未给参数时 page=0、size=20")
    void ruleHistoryPassesIdAndDefaults() {
        when(historyService.page(eq(2L), isNull(), isNull(), isNull(), eq(0), eq(20)))
                .thenReturn(new PageImpl<>(List.of(historyView()), PageRequest.of(0, 20), 1));

        String json = body(client.get().uri("/api/monitoring/alert-rules/2/history")
                .exchange().expectStatus().isOk());

        assertTrue(json.contains("\"success\":true"), json);
        assertTrue(json.contains("\"ruleId\":2"), json);
        verify(auditService, never()).recordEvent(any());
    }

    @Test
    @DisplayName("历史参数非法（eventType 不支持）：400 INVALID_PARAM 且不审计")
    void historyInvalidEventTypeReturns400() {
        when(historyService.page(isNull(), isNull(), isNull(), eq("BOGUS"), eq(0), eq(20)))
                .thenThrow(ApiException.of(ErrorCode.INVALID_PARAM.code(), "不支持的 eventType: BOGUS"));

        String json = body(client.get().uri("/api/monitoring/alert-rules/history?eventType=BOGUS")
                .exchange().expectStatus().isBadRequest());

        assertTrue(json.contains("\"errorCode\":\"INVALID_PARAM\""), json);
        verify(auditService, never()).recordEvent(any());
    }
}
