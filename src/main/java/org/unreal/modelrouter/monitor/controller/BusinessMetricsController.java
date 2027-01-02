package org.unreal.modelrouter.monitor.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.auth.security.permission.PermissionCodes;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsProperties;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsQueryService;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsViews;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 业务指标统一查询 API（v3.13 B1，issue #2159；B2 环比/同比对比见 issue #2160）。
 *
 * <p>四个只读端点：目录 / 汇总 / 时间序列 / 分组分解。数据范围由
 * {@link DataScopeResolver} 解析：持全局读码不受限，只持本人读码按本人及其创建的 API Key 过滤。
 * 读操作不写安全审计。</p>
 */
@RestController
@RequestMapping("/api/monitoring/business-metrics")
public class BusinessMetricsController {

    private final BusinessMetricsQueryService service;
    private final DataScopeResolver dataScopeResolver;
    private final BusinessMetricsProperties properties;

    public BusinessMetricsController(final BusinessMetricsQueryService service,
                                     final DataScopeResolver dataScopeResolver,
                                     final BusinessMetricsProperties properties) {
        this.service = service;
        this.dataScopeResolver = dataScopeResolver;
        this.properties = properties;
    }

    @GetMapping("/catalog")
    public Mono<ResponseEntity<RouterResponse<BusinessMetricsViews.Catalog>>> catalog(
            final Authentication authentication) {
        return execute(authentication, scope -> service.catalog());
    }

    @GetMapping("/summary")
    public Mono<ResponseEntity<RouterResponse<BusinessMetricsViews.Summary>>> summary(
            final Authentication authentication,
            @RequestParam("metrics") final String metrics,
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "filter", required = false) final List<String> filter,
            @RequestParam(value = "currency", required = false) final String currency,
            @RequestParam(value = "compare", required = false) final String compare) {
        return execute(authentication, scope -> service.summary(metrics, from, to, filter, currency, compare, scope));
    }

    @GetMapping("/timeseries")
    public Mono<ResponseEntity<RouterResponse<BusinessMetricsViews.Timeseries>>> timeseries(
            final Authentication authentication,
            @RequestParam("metrics") final String metrics,
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "filter", required = false) final List<String> filter,
            @RequestParam(value = "currency", required = false) final String currency,
            @RequestParam(value = "bucket", required = false) final String bucket,
            @RequestParam(value = "compare", required = false) final String compare) {
        return execute(authentication, scope -> service.timeseries(metrics, from, to, filter, currency, bucket, compare, scope));
    }

    @GetMapping("/breakdown")
    public Mono<ResponseEntity<RouterResponse<BusinessMetricsViews.Breakdown>>> breakdown(
            final Authentication authentication,
            @RequestParam("metrics") final String metrics,
            @RequestParam("groupBy") final String groupBy,
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "filter", required = false) final List<String> filter,
            @RequestParam(value = "currency", required = false) final String currency,
            @RequestParam(value = "sortBy", required = false) final String sortBy,
            @RequestParam(value = "sortOrder", required = false) final String sortOrder,
            @RequestParam(value = "page", required = false, defaultValue = "0") final int page,
            @RequestParam(value = "size", required = false, defaultValue = "20") final int size) {
        return execute(authentication, scope -> service.breakdown(metrics, from, to, filter, currency,
                groupBy, sortBy, sortOrder, page, size, scope));
    }

    private <T> Mono<ResponseEntity<RouterResponse<T>>> execute(
            final Authentication authentication,
            final Function<DataScope, BusinessMetricsQueryService.QueryResult<T>> query) {
        return dataScopeResolver.resolveWithKeys(authentication,
                        PermissionCodes.MONITORING_BUSINESSMETRICS_READ,
                        PermissionCodes.MONITORING_BUSINESSMETRICS_SELF_READ)
                .flatMap(scope -> {
                    if (!properties.isEnabled()) {
                        return Mono.error(ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "业务指标查询未启用"));
                    }
                    return Mono.fromCallable(() -> query.apply(scope))
                            .subscribeOn(Schedulers.boundedElastic());
                })
                .timeout(Duration.ofMillis(Math.max(1, properties.getQueryTimeoutMs())))
                .onErrorMap(TimeoutException.class,
                        e -> ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "业务指标查询超时，请缩小时间范围后重试"))
                .map(result -> {
                    RouterResponse<T> response = RouterResponse.success(result.data());
                    response.setMeta(result.meta());
                    return ResponseEntity.ok(response);
                });
    }
}
