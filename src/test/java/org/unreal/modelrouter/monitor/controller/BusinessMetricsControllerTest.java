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
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricDefinition;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsProperties;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsQueryService;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsViews;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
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
 * 业务指标控制器测试（v3.13 B1，issue #2159）。
 *
 * <p>独立 WebFlux 切片（不走 Spring Security 过滤器）：验证响应形状（data/meta、
 * value=null 与 currency=null 显式序列化）、参数透传、查询超时与未启用时的错误语义。</p>
 */
class BusinessMetricsControllerTest {

    private BusinessMetricsQueryService service;
    private DataScopeResolver resolver;
    private BusinessMetricsProperties properties;
    private Authentication authentication;
    private WebTestClient client;

    @BeforeEach
    void setUp() {
        service = mock(BusinessMetricsQueryService.class);
        resolver = mock(DataScopeResolver.class);
        properties = new BusinessMetricsProperties();
        authentication = mock(Authentication.class);
        when(resolver.resolveWithKeys(any(),
                eq(PermissionCodes.MONITORING_BUSINESSMETRICS_READ),
                eq(PermissionCodes.MONITORING_BUSINESSMETRICS_SELF_READ)))
                .thenReturn(Mono.just(DataScope.unrestricted()));
        client = WebTestClient.bindToController(
                        new BusinessMetricsController(service, resolver, properties))
                .controllerAdvice(new GlobalControllerExceptionHandler())
                .webFilter((exchange, chain) -> chain.filter(
                        exchange.mutate().principal(Mono.just((Principal) authentication)).build()))
                .build();
    }

    private static String body(final WebTestClient.ResponseSpec spec) {
        byte[] bytes = spec.expectBody().returnResult().getResponseBody();
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private static BusinessMetricsViews.Range range() {
        return new BusinessMetricsViews.Range(
                "2027-01-01T00:00:00", "2027-01-02T00:00:00",
                "2027-01-01T00:00:00", "2027-01-02T00:00:00", false);
    }

    private static BusinessMetricsQueryService.QueryResult<BusinessMetricsViews.Summary> summaryResult() {
        BusinessMetricsViews.Summary summary = new BusinessMetricsViews.Summary(
                range(), null,
                Map.of("request_count", new BusinessMetricsViews.MetricValue(5L, 5L, "requests")));
        return new BusinessMetricsQueryService.QueryResult<>(summary,
                Map.of("timezone", "Asia/Shanghai", "serverTimezone", "Asia/Shanghai",
                        "generatedAt", "2027-01-02T00:00:00"));
    }

    @Test
    @DisplayName("summary：返回 data 与顶格 meta，显式序列化 null 的 currency")
    void summaryReturnsDataAndMeta() {
        when(service.summary(eq("request_count"), isNull(), isNull(), isNull(), isNull(), isNull(),
                eq(DataScope.unrestricted()))).thenReturn(summaryResult());

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/summary?metrics=request_count")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"success\":true"), json);
        assertTrue(json.contains("\"data\":{"), json);
        assertTrue(json.contains("\"currency\":null"), "契约要求 currency 显式出现: " + json);
        assertTrue(json.contains("\"request_count\":{\"value\":5,\"sampleCount\":5,\"unit\":\"requests\"}"), json);
        assertTrue(json.contains("\"meta\":{"), "应返回顶格 meta: " + json);
        assertTrue(json.contains("\"timezone\":\"Asia/Shanghai\""), json);
        assertFalse(json.contains("\"errorCode\""), "成功响应不应带 errorCode: " + json);
        verify(resolver).resolveWithKeys(authentication,
                PermissionCodes.MONITORING_BUSINESSMETRICS_READ,
                PermissionCodes.MONITORING_BUSINESSMETRICS_SELF_READ);
    }

    @Test
    @DisplayName("timeseries：空桶 value=null 显式序列化")
    void timeseriesNullValueIsSerializedExplicitly() {
        BusinessMetricsViews.Timeseries ts = new BusinessMetricsViews.Timeseries(
                range(), null, "hour",
                Map.of("request_count", List.of(
                        new BusinessMetricsViews.TimeseriesPoint(
                                "2027-01-01T00:00:00", "2027-01-01T01:00:00", null, 0L))));
        when(service.timeseries(eq("request_count"), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(),
                eq(DataScope.unrestricted())))
                .thenReturn(new BusinessMetricsQueryService.QueryResult<>(ts,
                        Map.of("timezone", "Asia/Shanghai")));

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/timeseries?metrics=request_count")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"value\":null"), "空桶必须显式出现 value=null: " + json);
        assertTrue(json.contains("\"bucketStart\":\"2027-01-01T00:00:00\""), json);
        assertTrue(json.contains("\"sampleCount\":0"), json);
    }

    @Test
    @DisplayName("breakdown：query 参数（filter 重复、groupBy、分页、排序）透传到服务")
    void breakdownPassesParametersToService() {
        BusinessMetricsViews.Breakdown bd = new BusinessMetricsViews.Breakdown(
                range(), null, "model",
                List.of(new BusinessMetricsViews.BreakdownRow("gpt-4o", null,
                        Map.of("request_count", new BusinessMetricsViews.MetricValue(3L, 3L, "requests")))),
                1, 1, 2, 50);
        when(service.breakdown(eq("request_count"), isNull(), isNull(),
                eq(List.of("serviceType:chat", "userId:alice")), isNull(),
                eq("model"), eq("name"), eq("asc"), eq(2), eq(50), eq(DataScope.unrestricted())))
                .thenReturn(new BusinessMetricsQueryService.QueryResult<>(bd, Map.of("timezone", "Asia/Shanghai")));

        String json = body(client.get()
                .uri(uri -> uri.path("/api/monitoring/business-metrics/breakdown")
                        .queryParam("metrics", "request_count")
                        .queryParam("groupBy", "model")
                        .queryParam("filter", "serviceType:chat")
                        .queryParam("filter", "userId:alice")
                        .queryParam("sortBy", "name")
                        .queryParam("sortOrder", "asc")
                        .queryParam("page", "2")
                        .queryParam("size", "50")
                        .build())
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"rows\":[{"), json);
        assertTrue(json.contains("\"key\":\"gpt-4o\""), json);
        assertTrue(json.contains("\"totalElements\":1"), json);
        assertTrue(json.contains("\"groupBy\":\"model\""), json);
        verify(service).breakdown(eq("request_count"), isNull(), isNull(),
                eq(List.of("serviceType:chat", "userId:alice")), isNull(),
                eq("model"), eq("name"), eq("asc"), eq(2), eq(50), eq(DataScope.unrestricted()));
    }

    @Test
    @DisplayName("参数错误：ApiException(INVALID_PARAM) 映射为 400 + RouterResponse.error")
    void invalidParamMapsTo400() {
        when(service.summary(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(ApiException.of("INVALID_PARAM", "未知指标: nope"));

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/summary?metrics=nope")
                .exchange()
                .expectStatus().isBadRequest());

        assertTrue(json.contains("\"success\":false"), json);
        assertTrue(json.contains("\"errorCode\":\"INVALID_PARAM\""), json);
        assertTrue(json.contains("未知指标: nope"), json);
    }

    @Test
    @DisplayName("缺少必填参数 metrics：WebFlux 参数绑定失败映射为 400")
    void missingRequiredParamMapsTo400() {
        client.get().uri("/api/monitoring/business-metrics/summary")
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("查询超时：映射为 503 SERVICE_NOT_AVAILABLE")
    void queryTimeoutMapsTo503() {
        properties.setQueryTimeoutMs(50);
        when(service.summary(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    Thread.sleep(400);
                    return summaryResult();
                });

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/summary?metrics=request_count")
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
                .uri("/api/monitoring/business-metrics/summary?metrics=request_count")
                .exchange()
                .expectStatus().isEqualTo(503));

        assertTrue(json.contains("\"errorCode\":\"SERVICE_NOT_AVAILABLE\""), json);
        assertTrue(json.contains("未启用"), json);
        verify(service, never()).summary(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("catalog：无需查询参数，返回目录与 meta")
    void catalogReturnsItems() {
        BusinessMetricsViews.Catalog catalog = new BusinessMetricsViews.Catalog(List.of(
                new BusinessMetricsViews.MetricInfo("request_count", "请求量", "requests",
                        "api_call_history", 30,
                        BusinessMetricDefinition.REQUEST_COUNT.getDimensions(),
                        false, false, "COUNT(*)", "note")));
        when(service.catalog()).thenReturn(new BusinessMetricsQueryService.QueryResult<>(
                catalog, Map.of("timezone", "Asia/Shanghai", "generatedAt", "2027-01-02T00:00:00")));

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/catalog")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"items\":[{"), json);
        assertTrue(json.contains("\"key\":\"request_count\""), json);
        assertTrue(json.contains("\"retentionDays\":30"), json);
        assertTrue(json.contains("\"dimensions\":[\"serviceType\",\"model\",\"provider\",\"apiKeyId\",\"userId\"]"), json);
    }

    @Test
    @DisplayName("summary：compare 透传并序列化 comparison（基线值、changePct）")
    void summaryPassesCompareAndSerializesComparison() {
        BusinessMetricsViews.SummaryComparison cmp = new BusinessMetricsViews.SummaryComparison(
                "prev_period", range(), Map.of("request_count",
                new BusinessMetricsViews.ComparedMetric(
                        new BusinessMetricsViews.MetricValue(20L, 20L, "requests"), -50.0)));
        BusinessMetricsViews.Summary summary = new BusinessMetricsViews.Summary(
                range(), null,
                Map.of("request_count", new BusinessMetricsViews.MetricValue(10L, 10L, "requests")),
                cmp, false, false);
        when(service.summary(eq("request_count"), isNull(), isNull(), isNull(), isNull(),
                eq("prev_period"), eq(DataScope.unrestricted())))
                .thenReturn(new BusinessMetricsQueryService.QueryResult<>(summary,
                        Map.of("timezone", "Asia/Shanghai")));

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/summary?metrics=request_count&compare=prev_period")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"comparison\":{\"compare\":\"prev_period\""), json);
        assertTrue(json.contains("\"baseline\":{\"value\":20,\"sampleCount\":20,\"unit\":\"requests\"}"), json);
        assertTrue(json.contains("\"changePct\":-50.0"), json);
        assertTrue(json.contains("\"baselineClamped\":false"), json);
        assertTrue(json.contains("\"baselineUnavailable\":false"), json);
    }

    @Test
    @DisplayName("summary：基线不可用时 comparison=null 显式序列化且 baselineUnavailable=true")
    void summaryUnavailableComparisonIsSerializedAsNull() {
        BusinessMetricsViews.Summary summary = new BusinessMetricsViews.Summary(
                range(), null,
                Map.of("request_count", new BusinessMetricsViews.MetricValue(5L, 5L, "requests")),
                null, false, true);
        when(service.summary(eq("request_count"), isNull(), isNull(), isNull(), isNull(),
                eq("prev_year"), eq(DataScope.unrestricted())))
                .thenReturn(new BusinessMetricsQueryService.QueryResult<>(summary,
                        Map.of("timezone", "Asia/Shanghai")));

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/summary?metrics=request_count&compare=prev_year")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"comparison\":null"), json);
        assertTrue(json.contains("\"baselineClamped\":false"), json);
        assertTrue(json.contains("\"baselineUnavailable\":true"), json);
    }

    @Test
    @DisplayName("timeseries：compare 透传并序列化逐桶 baselineValue/changePct 与 comparison")
    void timeseriesPassesCompareAndSerializesBaselinePoint() {
        BusinessMetricsViews.Timeseries ts = new BusinessMetricsViews.Timeseries(
                range(), null, "hour",
                Map.of("request_count", List.of(
                        new BusinessMetricsViews.TimeseriesPoint(
                                "2027-01-01T00:00:00", "2027-01-01T01:00:00", 3L, 3L, 2L, 50.0))),
                new BusinessMetricsViews.TimeseriesComparison("prev_period", range()), false, false);
        when(service.timeseries(eq("request_count"), isNull(), isNull(), isNull(), isNull(), isNull(),
                eq("prev_period"), eq(DataScope.unrestricted())))
                .thenReturn(new BusinessMetricsQueryService.QueryResult<>(ts,
                        Map.of("timezone", "Asia/Shanghai")));

        String json = body(client.get()
                .uri("/api/monitoring/business-metrics/timeseries?metrics=request_count&compare=prev_period")
                .exchange()
                .expectStatus().isOk());

        assertTrue(json.contains("\"comparison\":{\"compare\":\"prev_period\""), json);
        assertTrue(json.contains("\"baselineValue\":2"), json);
        assertTrue(json.contains("\"changePct\":50.0"), json);
        assertTrue(json.contains("\"baselineClamped\":false"), json);
    }
}
