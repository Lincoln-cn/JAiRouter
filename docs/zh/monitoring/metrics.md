# 监控指标参考

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本文档列出 JAiRouter 实际注册并导出到 Prometheus 的监控指标：指标名、类型、标签与常用查询。
指标通过 `/actuator/prometheus` 暴露（`config/base/monitoring-base.yml` 的
`management.endpoints.web.exposure.include` 已包含 `prometheus`）。

## 指标来源与命名规则

JAiRouter 的指标有两类来源：

| 来源 | 命名方式 | 说明 |
|------|----------|------|
| `DefaultMetricsCollector` 及其委托 `TracingMetricsDelegate` | `monitoring.prefix`（默认 `jairouter`）+ `_` + 后缀 | 请求、后端调用、限流、熔断、负载均衡、追踪与缓存指标 |
| 各组件直接注册的 Micrometer Meter | 固定名字（多数以 `jairouter.` / `jairouter_` 开头） | 安全、审计、JWT、配额、错误统计、运行时资源等 |

> **Micrometer → Prometheus 命名转换**：指标名中的 `.` 会被转换为 `_`；Counter 以 `_total` 结尾
> （名字已带 `_total` 时不再重复）；Timer 暴露 `_seconds_count` / `_seconds_sum` / `_seconds_max` /
> `_seconds_bucket`（若已启用直方图分桶）；DistributionSummary 暴露 `_count` / `_sum` / `_max`。
> **以 `/actuator/prometheus` 的实际输出为准。** 下文列出的名字均已按 Prometheus 暴露名书写。

默认情况下（除特别指明外）**不存在**按模型、用户或供应商拆分的业务指标；旧版本文档中出现的
`jairouter_model_calls_total`、`jairouter_user_sessions_*`、`jairouter_rate_limit_tokens`、
`jairouter_circuit_breaker_failure_rate`、`jairouter_backend_connection_pool_*` 等指标在当前代码中
没有注册点，已从本文档移除。

## HTTP 请求指标

以下指标由 `DefaultMetricsCollector` 注册，前缀取自 `monitoring.prefix`（默认 `jairouter_`）。

### jairouter_requests_total
**类型**: Counter  
**描述**: 业务请求总数  
**标签**:
- `service`: 服务类型（chat、embedding、rerank、tts、stt、imgGen、imgEdit 等）
- `method`: HTTP 方法或 `STREAM`（流式请求）
- `status`: 响应状态码字符串（如 `200`、`500`）

```promql
# 总请求率 (RPS)
sum(rate(jairouter_requests_total[5m]))

# 按服务类型分组的请求率
sum by (service) (rate(jairouter_requests_total[5m]))

# 5xx 错误率
sum(rate(jairouter_requests_total{status=~"5.."}[5m])) / sum(rate(jairouter_requests_total[5m])) * 100

# 成功率
sum(rate(jairouter_requests_total{status=~"2.."}[5m])) / sum(rate(jairouter_requests_total[5m])) * 100
```

### jairouter_request_duration_seconds
**类型**: Timer  
**描述**: 业务请求处理耗时  
**标签**:
- `service`: 服务类型
- `method`: HTTP 方法或 `STREAM`

```promql
# P95 响应时间
histogram_quantile(0.95, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))

# 按服务分组的 P99 响应时间
histogram_quantile(0.99, sum by (service, le) (rate(jairouter_request_duration_seconds_bucket[5m])))

# 平均响应时间
sum(rate(jairouter_request_duration_seconds_sum[5m])) / sum(rate(jairouter_request_duration_seconds_count[5m]))
```

### jairouter_request_size_bytes
**类型**: DistributionSummary  
**描述**: 请求体大小分布  
**标签**: `service`

```promql
# 平均请求大小
sum(rate(jairouter_request_size_bytes_sum[5m])) / sum(rate(jairouter_request_size_bytes_count[5m]))
```

### jairouter_response_size_bytes
**类型**: DistributionSummary  
**描述**: 响应体大小分布  
**标签**: `service`

```promql
# 按服务分组的平均响应大小
sum by (service) (rate(jairouter_response_size_bytes_sum[5m]))
  / sum by (service) (rate(jairouter_response_size_bytes_count[5m]))
```

## 后端调用与健康检查指标

### jairouter_backend_calls_total
**类型**: Counter  
**描述**: 后端适配器调用总数  
**标签**:
- `adapter`: 适配器类型
- `instance`: 实例名称
- `status`: `success` 或 `failure`

```promql
# 后端调用率
sum(rate(jairouter_backend_calls_total[5m]))

# 按适配器分组的调用率
sum by (adapter) (rate(jairouter_backend_calls_total[5m]))

# 后端调用成功率
sum(rate(jairouter_backend_calls_total{status="success"}[5m]))
  / sum(rate(jairouter_backend_calls_total[5m])) * 100
```

### jairouter_backend_call_duration_seconds
**类型**: Timer  
**描述**: 后端调用耗时  
**标签**: `adapter`、`instance`

```promql
histogram_quantile(0.95, sum(rate(jairouter_backend_call_duration_seconds_bucket[5m])) by (le))
```

### jairouter_backend_health
**类型**: Gauge  
**描述**: 后端实例健康状态  
**标签**: `adapter`、`instance`  
**取值**: `1` 健康、`0` 不健康

```promql
# 健康实例数
sum(jairouter_backend_health)

# 不健康实例
jairouter_backend_health == 0

# 健康率
sum(jairouter_backend_health) / count(jairouter_backend_health) * 100
```

### jairouter_health_check_duration_seconds
**类型**: Timer  
**描述**: 健康检查耗时  
**标签**: `adapter`、`instance`

## 限流、熔断与负载均衡指标

### jairouter_rate_limit_events_total
**类型**: Counter  
**描述**: 限流判定事件总数  
**标签**:
- `service`: 服务名称
- `algorithm`: 限流算法（如 token_bucket、leaky_bucket、sliding_window、redis_sliding_window、warm_up）
- `result`: `allowed` 或 `rejected`

```promql
# 限流拒绝率
sum(rate(jairouter_rate_limit_events_total{result="rejected"}[5m]))
  / sum(rate(jairouter_rate_limit_events_total[5m])) * 100

# 按算法分组的拒绝数
sum by (algorithm) (rate(jairouter_rate_limit_events_total{result="rejected"}[5m]))
```

### jairouter_rate_limit_remaining
**类型**: Gauge  
**描述**: 限流器当前剩余量  
**标签**: `service`、`scope`、`algorithm`

### jairouter_rate_limit_usage_ratio
**类型**: Gauge  
**描述**: 限流器当前使用率（0~1）  
**标签**: `service`、`scope`、`algorithm`

### jairouter_circuit_breaker_state
**类型**: Gauge  
**描述**: 熔断器当前状态  
**标签**: `service`  
**取值**: `0` CLOSED、`1` OPEN、`2` HALF_OPEN

```promql
# 处于 OPEN 状态的熔断器
count(jairouter_circuit_breaker_state == 1)
```

### jairouter_circuit_breaker_events_total
**类型**: Counter  
**描述**: 熔断器事件总数  
**标签**: `service`、`event`

```promql
sum by (event) (rate(jairouter_circuit_breaker_events_total[5m]))
```

### jairouter_loadbalancer_selections_total
**类型**: Counter  
**描述**: 负载均衡器选择后端实例的总次数  
**标签**: `service`、`strategy`、`instance`

```promql
# 按策略分组的选择分布
sum by (strategy) (rate(jairouter_loadbalancer_selections_total[5m]))

# 最常被选中的实例
topk(5, sum by (instance) (rate(jairouter_loadbalancer_selections_total[5m])))
```

### jairouter_loadbalancer_delegations_total
**类型**: Counter  
**描述**: 负载均衡选择被委托给其他策略的次数  
**标签**: `service`、`configured_strategy`、`effective_strategy`

## 追踪与响应缓存指标

`TracingMetricsDelegate` 注册的指标同样使用 `monitoring.prefix`（默认 `jairouter_`）。

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jairouter_tracing_operations_total` | Counter | `operation` `status` | 追踪操作总数 |
| `jairouter_tracing_operation_duration_seconds` | Timer | `operation` | 追踪操作耗时 |
| `jairouter_tracing_export_total` | Counter | `exporter` `status` | 导出次数 |
| `jairouter_tracing_export_duration_seconds` | Timer | `exporter` | 导出耗时 |
| `jairouter_tracing_export_batch_size` | DistributionSummary | `exporter` | 导出批大小 |
| `jairouter_tracing_sampling_decisions_total` | Counter | `decision` `sampling_rate` | 采样决策数 |
| `jairouter_tracing_data_quality_span_count` | DistributionSummary | — | 链路 span 数 |
| `jairouter_tracing_data_quality_attribute_count` | DistributionSummary | — | span 属性数 |
| `jairouter_tracing_data_quality_error_count` | DistributionSummary | — | 数据质量错误数 |
| `jairouter_tracing_processing_total` | Counter | `processor` `status` | 处理器执行数 |
| `jairouter_tracing_processing_duration_seconds` | Timer | `processor` | 处理器耗时 |
| `jairouter_tracing_analysis_total` | Counter | `analyzer` `status` | 分析器执行数 |
| `jairouter_tracing_analysis_duration_seconds` | Timer | `analyzer` | 分析器耗时 |
| `jairouter_tracing_analysis_span_count` | DistributionSummary | `analyzer` | 分析 span 数 |
| `jairouter_cache_hit_tokens_total` | Counter | `adapter` `instance` | KV 缓存命中 token 数 |
| `jairouter_cache_miss_tokens_total` | Counter | `adapter` `instance` | KV 缓存未命中 token 数 |
| `jairouter_cache_hit_ratio` | Gauge | `adapter` `instance` | KV 缓存命中率 |
| `jairouter_response_cache_hits_total` | Counter | `service` `model` | 响应缓存命中数 |
| `jairouter_response_cache_misses_total` | Counter | `service` `model` | 响应缓存未命中数 |
| `jairouter_response_cache_hit_ratio` | Gauge | `service` `model` | 响应缓存命中率 |

### 追踪导出与静态资源指标

由 `TraceMetricsRecorder` 与 `WebResourceMetrics` 直接注册，名字为下划线形式，不受 `monitoring.prefix` 影响。

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jairouter_trace_requests_total` | Counter | `service` `operation` `status` | 链路总数 |
| `jairouter_trace_duration_seconds` | Timer（直方图） | `service` `operation` | 链路耗时，含 `_bucket` 后缀的分桶 |
| `jairouter_trace_errors_total` | Counter | `service` `operation` `error_type` | 异常链路数 |
| `jairouter_web_requests_total` | Counter | `status_class` | 静态资源请求数（`2xx`/`3xx`/`4xx`/`5xx`） |
| `jairouter_web_errors_total` | Counter | `status` `path_class` | 静态资源异常（按状态码与路径分类） |
| `jairouter_web_errors_by_client_total` | Counter | `client_hash` | 静态资源异常（按客户端指纹，用于识别扫描） |

`service` 的取值是 `gateway`（`/v1/**` 业务接口）、`console`（`/admin/api/**` 与 `/api/**` 管理面）、
`web`（前端静态资源）。

`error_type` 的取值：`http_4xx`、`http_5xx`、`upstream`（上游模型调用失败）、`internal`。

> **静态资源只做异常**：常规 `2xx`/`3xx` 只累指标、不建链路；`4xx`/`5xx` 才会留一条链路，
> 且同一客户端在同一路径上一分钟内只留一条——否则扫描器能把内存里的链路环挤满。

### 告警规则示例

```promql
# 业务错误率突增（5 分钟内超过 5%）
sum(rate(jairouter_trace_errors_total{service="gateway"}[5m]))
  / sum(rate(jairouter_trace_requests_total{service="gateway"}[5m])) > 0.05

# 某个 operation 的 p95 超过 3 秒
histogram_quantile(0.95,
  sum by (operation) (rate(jairouter_trace_duration_seconds_bucket{service="gateway"}[5m]))
) > 3

# 上游调用持续失败
sum by (error_type) (rate(jairouter_trace_errors_total{service="gateway",error_type="upstream"}[5m])) > 0.2

# 静态资源 4xx 突增（可能是扫描）
sum(rate(jairouter_web_errors_total[1m])) > 20
```

异常链路同时会落一行结构化日志（`trace.error trace_id=... service=... operation=... duration_ms=...
status=... error_type=...`），日志系统可以直接检索，也可以交给外部告警系统。

## 安全、审计与配额指标

### 安全指标（SecurityMetrics）

| 指标（Prometheus 名） | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jairouter_security_authentication_attempts_total` | Counter | — | 认证尝试数 |
| `jairouter_security_authentication_duration_seconds` | Timer | — | 认证耗时 |
| `jairouter_security_authentication_successes_total` | Counter | `auth_type` | 认证成功数 |
| `jairouter_security_authentication_failures_total` | Counter | `auth_type` `failure_reason` | 认证失败数 |
| `jairouter_security_jwt_validations_total` | Counter | `result`（success/failure） | JWT 校验结果 |
| `jairouter_security_jwt_refreshes_total` | Counter | — | JWT 刷新数 |
| `jairouter_security_jwt_expired_total` | Counter | — | 过期 JWT 数 |
| `jairouter_security_jwt_validation_duration_seconds` | Timer | — | JWT 校验耗时 |
| `jairouter_security_sanitization_operations_total` | Counter | `content_type` `direction` | 脱敏操作数 |
| `jairouter_security_sanitization_duration_seconds` | Timer | `operation` | 脱敏耗时 |
| `jairouter_security_violations_total` | Counter | `violation_type` `severity` | 安全违规数 |

### 审计指标（AuditMetricsService）

所有指标带 `application=jairouter` 标签：

| 指标 | 类型 | 说明 |
| --- | --- | --- |
| `jairouter_audit_events_total` | Counter | 审计事件总数 |
| `jairouter_audit_events_success_total` | Counter | 写入成功的审计事件数 |
| `jairouter_audit_events_failure_total` | Counter | 写入失败的审计事件数 |
| `jairouter_audit_event_write_duration_seconds` | Timer | 审计事件写入耗时 |
| `jairouter_audit_total_events` | Gauge | 当前累计审计事件数 |

### 配额与守卫指标

| 指标（Prometheus 名） | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jairouter_quota_counter_redis_commands_total` | Counter | `outcome`（success/failure） | 配额 Redis 命令数 |
| `jairouter_quota_counter_redis_command_duration_seconds` | Timer | `outcome` | 配额 Redis 命令耗时 |
| `jairouter_quota_counter_redis_enabled` | Gauge | — | 配额 Redis 后端是否启用（1/0） |
| `jairouter_quota_counter_degraded_total` | Counter | `reason` | 配额降级次数 |
| `jairouter_guard_decisions_total` | Counter | `action` `policy` | 流式护栏判定数 |

### 错误统计指标（ErrorMetricsCollector）

前缀默认 `jairouter.errors`（`jairouter.monitoring.error-tracking.metrics.counter-prefix`）：

| 指标（Prometheus 名） | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jairouter_errors_total` | Counter | — | 错误总数 |
| `jairouter_errors_<category>_total` | Counter | `error_code` `severity` `module` `model` `operation` `error_type` | 按类别的错误数（标签仅非空时加） |
| `jairouter_errors_duration_seconds` | Timer | `error_type` `operation` `error_code` `severity` `module` `model` | 错误处理耗时 |

## 运行时与资源指标

| 指标（Prometheus 名） | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jairouter_http_server_requests_active` | Gauge | — | 当前活动 HTTP 请求数 |
| `jairouter_outbound_requests_inflight` | Gauge | — | 当前进行中的出站请求数 |
| `jairouter_sse_active_connections` | Gauge | `endpoint` | 当前 SSE 连接数 |
| `jairouter_ws_active_sessions` | Gauge | `endpoint` | 当前 WebSocket 会话数 |
| `jairouter_eventloop_delay` | Timer | — | 事件循环延迟（`jairouter.metrics.eventloop.enabled` 控制） |
| `jairouter_cache_response_size` | Gauge | — | 响应缓存条目数（Caffeine） |
| `jairouter_security_active_users` | Gauge | — | 活跃用户数（按用户维度缓存估算） |
| `jairouter_security_apikeys_active` | Gauge | — | 当前缓存的 API Key 数 |

## JVM 与进程指标

Spring Boot / Micrometer 自动暴露的标准指标，常用如下：

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jvm_memory_used_bytes` | Gauge | `area` `id` | JVM 内存使用量 |
| `jvm_memory_max_bytes` | Gauge | `area` `id` | JVM 内存上限 |
| `jvm_gc_pause_seconds` | Timer | `action` `cause` | GC 暂停时间 |
| `jvm_threads_live_threads` | Gauge | — | 当前活跃线程数 |
| `process_cpu_seconds_total` | Counter | — | 进程 CPU 累计耗时 |
| `up` | Gauge | `job` | Prometheus 抓取目标存活 |

```promql
# 堆内存使用率
jvm_memory_used_bytes{area="heap"} / jvm_memory_max_bytes{area="heap"} * 100

# 平均 GC 暂停时间
sum(rate(jvm_gc_pause_seconds_sum[5m])) / sum(rate(jvm_gc_pause_seconds_count[5m]))

# CPU 使用率
rate(process_cpu_seconds_total[5m]) * 100
```

## 常用查询模式

### 错误率

```promql
# 业务 HTTP 5xx 错误率
sum(rate(jairouter_requests_total{status=~"5.."}[5m])) / sum(rate(jairouter_requests_total[5m])) * 100

# 后端调用失败率
sum(rate(jairouter_backend_calls_total{status="failure"}[5m]))
  / sum(rate(jairouter_backend_calls_total[5m])) * 100
```

### 响应时间

```promql
# P50 / P95 / P99
histogram_quantile(0.50, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))
histogram_quantile(0.95, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))
histogram_quantile(0.99, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))
```

### 服务健康

```promql
# 服务可用性
up{job="jairouter"}

# 后端健康率
sum(jairouter_backend_health) / count(jairouter_backend_health) * 100

# 处于 OPEN 状态的熔断器
count(jairouter_circuit_breaker_state == 1)
```

### 容量规划

```promql
# 24 小时请求量
increase(jairouter_requests_total[24h])

# 日峰值请求率
max_over_time(sum(rate(jairouter_requests_total[5m]))[24h:5m])
```

## 自定义指标

自定义指标通过注入 `MeterRegistry` 注册，Micrometer 会自动完成 Prometheus 命名转换：

```java
@Component
public class CustomMetrics {
    private final Counter customCounter;

    public CustomMetrics(MeterRegistry registry) {
        this.customCounter = Counter.builder("jairouter.custom.counter")
            .description("自定义计数器")
            .tag("type", "business")
            .register(registry);
    }

    public void record() {
        customCounter.increment();
    }
}
```

## Recording Rules

```yaml
# rules/jairouter-recording-rules.yml
groups:
  - name: jairouter.recording
    interval: 30s
    rules:
      - record: jairouter:request_rate_5m
        expr: sum(rate(jairouter_requests_total[5m]))

      - record: jairouter:error_rate_5m
        expr: sum(rate(jairouter_requests_total{status=~"5.."}[5m]))
          / sum(rate(jairouter_requests_total[5m]))

      - record: jairouter:response_time_p95_5m
        expr: histogram_quantile(0.95,
          sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))

      - record: jairouter:backend_health_ratio
        expr: sum(jairouter_backend_health) / count(jairouter_backend_health)
```

## 标签最佳实践

1. **低基数**：避免把用户 ID、IP、请求 ID 等高基数数据放进标签
2. **有意义**：标签应服务于聚合与告警
3. **一致性**：同义字段在不同指标中使用同一标签名
4. **谨慎新增**：新增标签前确认基数可控

```promql
# 推荐：按低基数标签聚合
sum by (service, status) (rate(jairouter_requests_total[5m]))
```

## 相关文档

- [监控设置指南](setup.md)
- [Grafana 仪表板使用指南](dashboards.md)
- [告警配置指南](alerts.md)
- [故障排查指南](troubleshooting.md)

---

**提示**: 指标与本文档均以代码注册点为准；如发现文档与 `/actuator/prometheus` 实际输出不一致，以代码和端点输出为准并反馈问题。
