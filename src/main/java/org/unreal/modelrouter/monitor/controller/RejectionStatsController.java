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
import org.unreal.modelrouter.monitor.rejection.RejectionStatsProperties;
import org.unreal.modelrouter.monitor.rejection.RejectionStatsQueryService;
import org.unreal.modelrouter.monitor.rejection.RejectionStatsViews;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 限流拒绝统计只读 API（v3.13.1 R，issue #2180）。
 *
 * <p>三个只读端点：汇总 / 时间序列 / 分组分解；本期不含控制台页面。
 * 数据范围由 {@link DataScopeResolver} 解析：持全局读码不受限，只持本人读码按
 * 「本人 userId 或本人创建的 API Key」过滤。读操作不写安全审计。</p>
 */
@RestController
@RequestMapping("/api/monitoring/rejection-stats")
public class RejectionStatsController {

    private final RejectionStatsQueryService service;
    private final DataScopeResolver dataScopeResolver;
    private final RejectionStatsProperties properties;

    public RejectionStatsController(final RejectionStatsQueryService service,
                                    final DataScopeResolver dataScopeResolver,
                                    final RejectionStatsProperties properties) {
        this.service = service;
        this.dataScopeResolver = dataScopeResolver;
        this.properties = properties;
    }

    @GetMapping("/summary")
    public Mono<ResponseEntity<RouterResponse<RejectionStatsViews.Summary>>> summary(
            final Authentication authentication,
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "filter", required = false) final List<String> filter) {
        return execute(authentication, scope -> service.summary(from, to, filter, scope));
    }

    @GetMapping("/timeseries")
    public Mono<ResponseEntity<RouterResponse<RejectionStatsViews.Timeseries>>> timeseries(
            final Authentication authentication,
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "filter", required = false) final List<String> filter,
            @RequestParam(value = "bucket", required = false) final String bucket) {
        return execute(authentication, scope -> service.timeseries(from, to, filter, bucket, scope));
    }

    @GetMapping("/breakdown")
    public Mono<ResponseEntity<RouterResponse<RejectionStatsViews.Breakdown>>> breakdown(
            final Authentication authentication,
            @RequestParam("groupBy") final String groupBy,
            @RequestParam(value = "from", required = false) final String from,
            @RequestParam(value = "to", required = false) final String to,
            @RequestParam(value = "filter", required = false) final List<String> filter,
            @RequestParam(value = "sortOrder", required = false) final String sortOrder,
            @RequestParam(value = "page", required = false, defaultValue = "0") final int page,
            @RequestParam(value = "size", required = false, defaultValue = "20") final int size) {
        return execute(authentication, scope -> service.breakdown(
                from, to, filter, groupBy, sortOrder, page, size, scope));
    }

    private <T> Mono<ResponseEntity<RouterResponse<T>>> execute(
            final Authentication authentication,
            final Function<DataScope, RejectionStatsQueryService.QueryResult<T>> query) {
        return dataScopeResolver.resolveWithKeys(authentication,
                        PermissionCodes.MONITORING_REJECTIONSTATS_READ,
                        PermissionCodes.MONITORING_REJECTIONSTATS_SELF_READ)
                .flatMap(scope -> {
                    if (!properties.isEnabled()) {
                        return Mono.error(ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "限流拒绝统计未启用"));
                    }
                    return Mono.fromCallable(() -> query.apply(scope))
                            .subscribeOn(Schedulers.boundedElastic());
                })
                .timeout(Duration.ofMillis(Math.max(1, properties.getQueryTimeoutMs())))
                .onErrorMap(TimeoutException.class,
                        e -> ApiException.of(ErrorCode.SERVICE_NOT_AVAILABLE.code(), "限流拒绝统计查询超时，请稍后重试"))
                .map(result -> {
                    RouterResponse<T> response = RouterResponse.success(result.data());
                    response.setMeta(result.meta());
                    return ResponseEntity.ok(response);
                });
    }
}
