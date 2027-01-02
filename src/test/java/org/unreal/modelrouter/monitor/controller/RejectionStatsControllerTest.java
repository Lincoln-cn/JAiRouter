package org.unreal.modelrouter.monitor.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.auth.security.permission.PermissionCodes;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.common.exceptionhandler.GlobalControllerExceptionHandler;
import org.unreal.modelrouter.monitor.rejection.RejectionStatsProperties;
import org.unreal.modelrouter.monitor.rejection.RejectionStatsQueryService;
import org.unreal.modelrouter.monitor.rejection.RejectionStatsViews;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 限流拒绝统计控制器测试（v3.13.1 R，issue #2180）。
 *
 * <p>独立 WebFlux 切片（不走 Spring Security 过滤器）：验证响应形状（data/meta、
 * null 键显式序列化）、参数透传、查询超时与未启用时的错误语义。</p>
 */
class RejectionStatsControllerTest {

    private RejectionStatsQueryService service;
    private DataScopeResolver resolver;
    private RejectionStatsProperties properties;
    private Authentication authentication;
    private WebTestClient client;

    @BeforeEach
    void setUp() {
        service = mock(RejectionStatsQueryService.class);
        resolver = mock(DataScopeResolver.class);
        properties = new RejectionStatsProperties();
        authentication = mock(Authentication.class);
        when(resolver.resolveWithKeys(any(),
                eq(PermissionCodes.MONITORING_REJECTIONSTATS_READ),
                eq(PermissionCodes.MONITORING_REJECTIONSTATS_SELF_READ)))
                .thenReturn(Mono.just(DataScope.unrestricted()));
        client = WebTestClient.bindToController(
                        new RejectionStatsController(service, resolver, properties))
                .controllerAdvice(new GlobalControllerExceptionHandler())
                .webFilter((exchange, chain) -> chain.filter(
                        exchange.mutate().principal(Mono.just((Principal) authentication)).build()))
                .build();
    }

    private static String body(final WebTestClient.ResponseSpec spec) {
        byte[] bytes = spec.expectBody().returnResult().getResponseBody();
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private static RejectionStatsViews.Range range() {
        return new RejectionStatsViews.Range(
                "2027-01-01T00:00:00", "2027-01-02T00:00:00",
                "2027-01-01T00:00:00", "2027-01-02T00:00:00", false);
    }

    private static Map<String, Object> meta() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("timezone", "Asia/Shanghai");
        meta.put("serverTimezone", "Asia/Shanghai");
        meta.put("generatedAt", "2027-01-02T00:00:00");
        return meta;
    }

    @Test
    @DisplayName("summary：返回 data 与顶格 meta，九个原因全部序列化")
    void summaryReturnsDataAndMeta() {
        Map<String, Long> byReason = new LinkedHashMap<>();
        byReason.put("GLOBAL_LIMIT", 3L);
        byReason.put("SERVICE_LIMIT", 1L);
        RejectionStatsViews.Summary summary = new RejectionStatsViews.Summary(range(), 4L, byReason);
        when(service.summary(isNull(), isNull(), isNull(), eq(DataScope.unrestricted())))
                .thenReturn(new RejectionStatsQueryService.QueryResult<>(summary, meta()));

        String json = body(client.get()
                .uri("/api/monitoring/rejection-stats/summary")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"success\":true"), json);
        assertTrue(json.contains("\"data\":{"), json);
        assertTrue(json.contains("\"total\":4"), json);
        assertTrue(json.contains("\"GLOBAL_LIMIT\":3"), json);
        assertTrue(json.contains("\"meta\":{"), "应返回顶格 meta: " + json);
        assertTrue(json.contains("\"timezone\":\"Asia/Shanghai\""), json);
        assertFalse(json.contains("\"errorCode\""), "成功响应不应带 errorCode: " + json);
        verify(resolver).resolveWithKeys(authentication,
                PermissionCodes.MONITORING_REJECTIONSTATS_READ,
                PermissionCodes.MONITORING_REJECTIONSTATS_SELF_READ);
    }

    @Test
    @DisplayName("timeseries：参数透传，空桶 count=0 序列化")
    void timeseriesReturnsPoints() {
        RejectionStatsViews.Timeseries ts = new RejectionStatsViews.Timeseries(
                range(), "hour", List.of(
                new RejectionStatsViews.TimeseriesPoint(
                        "2027-01-01T00:00:00", "2027-01-01T01:00:00", 0L),
                new RejectionStatsViews.TimeseriesPoint(
                        "2027-01-01T01:00:00", "2027-01-01T02:00:00", 2L)));
        when(service.timeseries(eq("2027-01-01T00:00:00"), eq("2027-01-02T00:00:00"),
                eq(List.of("serviceType:CHAT")), eq("hour"), eq(DataScope.unrestricted())))
                .thenReturn(new RejectionStatsQueryService.QueryResult<>(ts, meta()));

        String json = body(client.get()
                .uri(uri -> uri.path("/api/monitoring/rejection-stats/timeseries")
                        .queryParam("from", "2027-01-01T00:00:00")
                        .queryParam("to", "2027-01-02T00:00:00")
                        .queryParam("filter", "serviceType:CHAT")
                        .queryParam("bucket", "hour")
                        .build())
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"bucket\":\"hour\""), json);
        assertTrue(json.contains("\"count\":0"), json);
        assertTrue(json.contains("\"count\":2"), json);
        assertTrue(json.contains("\"bucketStart\":\"2027-01-01T00:00:00\""), json);
    }

    @Test
    @DisplayName("breakdown：重复 filter / groupBy / 分页 / 排序透传；null 分组键显式序列化")
    void breakdownPassesParametersAndSerializesNullKey() {
        RejectionStatsViews.Breakdown bd = new RejectionStatsViews.Breakdown(
                range(), "userId",
                List.of(new RejectionStatsViews.BreakdownRow("alice", 2L),
                        new RejectionStatsViews.BreakdownRow(null, 1L)),
                2L, 1, 0, 20);
        when(service.breakdown(isNull(), isNull(),
                eq(List.of("reason:QUOTA_LIMIT", "serviceType:CHAT")),
                eq("userId"), eq("asc"), eq(0), eq(20), eq(DataScope.unrestricted())))
                .thenReturn(new RejectionStatsQueryService.QueryResult<>(bd, meta()));

        String json = body(client.get()
                .uri(uri -> uri.path("/api/monitoring/rejection-stats/breakdown")
                        .queryParam("groupBy", "userId")
                        .queryParam("filter", "reason:QUOTA_LIMIT")
                        .queryParam("filter", "serviceType:CHAT")
                        .queryParam("sortOrder", "asc")
                        .build())
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"key\":\"alice\""), json);
        assertTrue(json.contains("\"key\":null"), "null 分组键必须显式出现: " + json);
        assertTrue(json.contains("\"totalElements\":2"), json);
        assertTrue(json.contains("\"groupBy\":\"userId\""), json);
        verify(service).breakdown(isNull(), isNull(),
                eq(List.of("reason:QUOTA_LIMIT", "serviceType:CHAT")),
                eq("userId"), eq("asc"), eq(0), eq(20), eq(DataScope.unrestricted()));
    }

    @Test
    @DisplayName("参数错误：ApiException(INVALID_PARAM) 映射为 400 + RouterResponse.error")
    void invalidParamMapsTo400() {
        when(service.summary(any(), any(), any(), any()))
                .thenThrow(ApiException.of("INVALID_PARAM", "查询跨度超过上限 30 天"));

        String json = body(client.get()
                .uri("/api/monitoring/rejection-stats/summary")
                .exchange()
                .expectStatus().isBadRequest());

        assertTrue(json.contains("\"success\":false"), json);
        assertTrue(json.contains("\"errorCode\":\"INVALID_PARAM\""), json);
        assertTrue(json.contains("查询跨度超过上限 30 天"), json);
    }

    @Test
    @DisplayName("缺少必填参数 groupBy：WebFlux 参数绑定失败映射为 400")
    void missingRequiredGroupByMapsTo400() {
        client.get().uri("/api/monitoring/rejection-stats/breakdown")
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("查询超时：映射为 503 SERVICE_NOT_AVAILABLE")
    void queryTimeoutMapsTo503() {
        properties.setQueryTimeoutMs(50);
        when(service.summary(any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    Thread.sleep(400);
                    return new RejectionStatsQueryService.QueryResult<>(
                            new RejectionStatsViews.Summary(range(), 0L, Map.of()), meta());
                });

        String json = body(client.get()
                .uri("/api/monitoring/rejection-stats/summary")
                .exchange()
                .expectStatus().isEqualTo(503));

        assertTrue(json.contains("\"errorCode\":\"SERVICE_NOT_AVAILABLE\""), json);
        assertTrue(json.contains("超时"), json);
    }

    @Test
    @DisplayName("功能未启用：返回 503 且不调用查询服务")
    void disabledReturns503() {
        properties.setEnabled(false);

        String json = body(client.get()
                .uri("/api/monitoring/rejection-stats/summary")
                .exchange()
                .expectStatus().isEqualTo(503));

        assertTrue(json.contains("\"errorCode\":\"SERVICE_NOT_AVAILABLE\""), json);
        assertTrue(json.contains("未启用"), json);
        verify(service, never()).summary(any(), any(), any(), any());
    }
}
