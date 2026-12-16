# Monitoring Metrics Reference

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21  
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->



This document lists the metrics that JAiRouter actually registers and exports to Prometheus: metric names, types, labels, and common queries.
Metrics are exposed via `/actuator/prometheus` (`management.endpoints.web.exposure.include` in
`config/base/monitoring-base.yml` already includes `prometheus`).

## Metric Sources and Naming

JAiRouter metrics come from two sources:

| Source | Naming | Description |
|--------|--------|-------------|
| `DefaultMetricsCollector` and its delegate `TracingMetricsDelegate` | `monitoring.prefix` (default `jairouter`) + `_` + suffix | Request, backend call, rate limit, circuit breaker, load balancer, tracing, and cache metrics |
| Micrometer meters registered directly by components | Fixed names (mostly `jairouter.` / `jairouter_` prefixed) | Security, audit, JWT, quota, error statistics, runtime resources |

> **Micrometer → Prometheus naming**: dots in metric names become `_`; Counters end with `_total`
> (not duplicated if the name already ends with `_total`); Timers expose `_seconds_count` / `_seconds_sum` /
> `_seconds_max` / `_seconds_bucket` (when percentile histogram is enabled); DistributionSummary exposes
> `_count` / `_sum` / `_max`. **Always trust the actual output of `/actuator/prometheus`.** All names
> below are written in their Prometheus exposition form.

By default (unless stated otherwise) there are **no** business metrics split by model, user, or provider.
Metrics that appeared in older versions of this document, such as `jairouter_model_calls_total`,
`jairouter_user_sessions_*`, `jairouter_rate_limit_tokens`, `jairouter_circuit_breaker_failure_rate`,
and `jairouter_backend_connection_pool_*`, have no registration point in the current code and have been
removed from this document.

## HTTP Request Metrics

The following metrics are registered by `DefaultMetricsCollector`, with the prefix taken from
`monitoring.prefix` (default `jairouter_`).

### jairouter_requests_total
**Type**: Counter  
**Description**: Total business requests  
**Labels**:
- `service`: service type (chat, embedding, rerank, tts, stt, imgGen, imgEdit, etc.)
- `method`: HTTP method or `STREAM` (streaming requests)
- `status`: response status code as a string (e.g. `200`, `500`)

```promql
# Total request rate (RPS)
sum(rate(jairouter_requests_total[5m]))

# Request rate grouped by service type
sum by (service) (rate(jairouter_requests_total[5m]))

# 5xx error rate
sum(rate(jairouter_requests_total{status=~"5.."}[5m])) / sum(rate(jairouter_requests_total[5m])) * 100

# Success rate
sum(rate(jairouter_requests_total{status=~"2.."}[5m])) / sum(rate(jairouter_requests_total[5m])) * 100
```

### jairouter_request_duration_seconds
**Type**: Timer  
**Description**: Business request processing time  
**Labels**:
- `service`: service type
- `method`: HTTP method or `STREAM`

```promql
# P95 response time
histogram_quantile(0.95, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))

# P99 response time grouped by service
histogram_quantile(0.99, sum by (service, le) (rate(jairouter_request_duration_seconds_bucket[5m])))

# Average response time
sum(rate(jairouter_request_duration_seconds_sum[5m])) / sum(rate(jairouter_request_duration_seconds_count[5m]))
```

### jairouter_request_size_bytes
**Type**: DistributionSummary  
**Description**: Request body size distribution  
**Labels**: `service`

```promql
# Average request size
sum(rate(jairouter_request_size_bytes_sum[5m])) / sum(rate(jairouter_request_size_bytes_count[5m]))
```

### jairouter_response_size_bytes
**Type**: DistributionSummary  
**Description**: Response body size distribution  
**Labels**: `service`

```promql
# Average response size grouped by service
sum by (service) (rate(jairouter_response_size_bytes_sum[5m]))
  / sum by (service) (rate(jairouter_response_size_bytes_count[5m]))
```

## Backend Call and Health Check Metrics

### jairouter_backend_calls_total
**Type**: Counter  
**Description**: Total backend adapter calls  
**Labels**:
- `adapter`: adapter type
- `instance`: instance name
- `status`: `success` or `failure`

```promql
# Backend call rate
sum(rate(jairouter_backend_calls_total[5m]))

# Call rate grouped by adapter
sum by (adapter) (rate(jairouter_backend_calls_total[5m]))

# Backend call success rate
sum(rate(jairouter_backend_calls_total{status="success"}[5m]))
  / sum(rate(jairouter_backend_calls_total[5m])) * 100
```

### jairouter_backend_call_duration_seconds
**Type**: Timer  
**Description**: Backend call duration  
**Labels**: `adapter`, `instance`

```promql
histogram_quantile(0.95, sum(rate(jairouter_backend_call_duration_seconds_bucket[5m])) by (le))
```

### jairouter_backend_health
**Type**: Gauge  
**Description**: Backend instance health status  
**Labels**: `adapter`, `instance`  
**Values**: `1` healthy, `0` unhealthy

```promql
# Number of healthy instances
sum(jairouter_backend_health)

# Unhealthy instances
jairouter_backend_health == 0

# Health ratio
sum(jairouter_backend_health) / count(jairouter_backend_health) * 100
```

### jairouter_health_check_duration_seconds
**Type**: Timer  
**Description**: Health check duration  
**Labels**: `adapter`, `instance`

## Rate Limit, Circuit Breaker, and Load Balancer Metrics

### jairouter_rate_limit_events_total
**Type**: Counter  
**Description**: Total rate limit decisions  
**Labels**:
- `service`: service name
- `algorithm`: rate limit algorithm (e.g. token_bucket, leaky_bucket, sliding_window, redis_sliding_window, warm_up)
- `result`: `allowed` or `rejected`

```promql
# Rate limit rejection ratio
sum(rate(jairouter_rate_limit_events_total{result="rejected"}[5m]))
  / sum(rate(jairouter_rate_limit_events_total[5m])) * 100

# Rejections grouped by algorithm
sum by (algorithm) (rate(jairouter_rate_limit_events_total{result="rejected"}[5m]))
```

### jairouter_rate_limit_remaining
**Type**: Gauge  
**Description**: Current remaining capacity of the rate limiter  
**Labels**: `service`, `scope`, `algorithm`

### jairouter_rate_limit_usage_ratio
**Type**: Gauge  
**Description**: Current usage ratio of the rate limiter (0~1)  
**Labels**: `service`, `scope`, `algorithm`

### jairouter_circuit_breaker_state
**Type**: Gauge  
**Description**: Current circuit breaker state  
**Labels**: `service`  
**Values**: `0` CLOSED, `1` OPEN, `2` HALF_OPEN

```promql
# Circuit breakers in OPEN state
count(jairouter_circuit_breaker_state == 1)
```

### jairouter_circuit_breaker_events_total
**Type**: Counter  
**Description**: Total circuit breaker events  
**Labels**: `service`, `event`

```promql
sum by (event) (rate(jairouter_circuit_breaker_events_total[5m]))
```

### jairouter_loadbalancer_selections_total
**Type**: Counter  
**Description**: Total backend instance selections by the load balancer  
**Labels**: `service`, `strategy`, `instance`

```promql
# Selection distribution grouped by strategy
sum by (strategy) (rate(jairouter_loadbalancer_selections_total[5m]))

# Most frequently selected instances
topk(5, sum by (instance) (rate(jairouter_loadbalancer_selections_total[5m])))
```

### jairouter_loadbalancer_delegations_total
**Type**: Counter  
**Description**: Number of load balancing selections delegated to another strategy  
**Labels**: `service`, `configured_strategy`, `effective_strategy`

## Tracing and Response Cache Metrics

Metrics registered by `TracingMetricsDelegate` also use `monitoring.prefix` (default `jairouter_`).

| Metric | Type | Labels | Description |
| --- | --- | --- | --- |
| `jairouter_tracing_operations_total` | Counter | `operation` `status` | Total tracing operations |
| `jairouter_tracing_operation_duration_seconds` | Timer | `operation` | Tracing operation duration |
| `jairouter_tracing_export_total` | Counter | `exporter` `status` | Export count |
| `jairouter_tracing_export_duration_seconds` | Timer | `exporter` | Export duration |
| `jairouter_tracing_export_batch_size` | DistributionSummary | `exporter` | Export batch size |
| `jairouter_tracing_sampling_decisions_total` | Counter | `decision` `sampling_rate` | Sampling decisions |
| `jairouter_tracing_data_quality_span_count` | DistributionSummary | — | Span count per trace |
| `jairouter_tracing_data_quality_attribute_count` | DistributionSummary | — | Attribute count per span |
| `jairouter_tracing_data_quality_error_count` | DistributionSummary | — | Data quality error count |
| `jairouter_tracing_processing_total` | Counter | `processor` `status` | Processor executions |
| `jairouter_tracing_processing_duration_seconds` | Timer | `processor` | Processor duration |
| `jairouter_tracing_analysis_total` | Counter | `analyzer` `status` | Analyzer executions |
| `jairouter_tracing_analysis_duration_seconds` | Timer | `analyzer` | Analyzer duration |
| `jairouter_tracing_analysis_span_count` | DistributionSummary | `analyzer` | Analyzed span count |
| `jairouter_cache_hit_tokens_total` | Counter | `adapter` `instance` | KV cache hit tokens |
| `jairouter_cache_miss_tokens_total` | Counter | `adapter` `instance` | KV cache miss tokens |
| `jairouter_cache_hit_ratio` | Gauge | `adapter` `instance` | KV cache hit ratio |
| `jairouter_response_cache_hits_total` | Counter | `service` `model` | Response cache hits |
| `jairouter_response_cache_misses_total` | Counter | `service` `model` | Response cache misses |
| `jairouter_response_cache_hit_ratio` | Gauge | `service` `model` | Response cache hit ratio |

### Trace Export and Static Asset Metrics

Registered directly by `TraceMetricsRecorder` and `WebResourceMetrics`. Names use underscores and are
not affected by `monitoring.prefix`.

| Metric | Type | Labels | Description |
| --- | --- | --- | --- |
| `jairouter_trace_requests_total` | Counter | `service` `operation` `status` | Total traces |
| `jairouter_trace_duration_seconds` | Timer (histogram) | `service` `operation` | Trace duration with `_bucket` series |
| `jairouter_trace_errors_total` | Counter | `service` `operation` `error_type` | Error traces |
| `jairouter_web_requests_total` | Counter | `status_class` | Static asset requests (`2xx`/`3xx`/`4xx`/`5xx`) |
| `jairouter_web_errors_total` | Counter | `status` `path_class` | Static asset errors by status and path class |
| `jairouter_web_errors_by_client_total` | Counter | `client_hash` | Static asset errors by client fingerprint |

`service` values are `gateway` (`/v1/**` business APIs), `console` (`/admin/api/**` and `/api/**` management),
and `web` (frontend static assets).

`error_type` values: `http_4xx`, `http_5xx`, `upstream` (upstream model call failure), `internal`.

> **Static assets record errors only**: normal `2xx`/`3xx` only increment metrics and create no trace;
> `4xx`/`5xx` leave one trace, at most one per client and path per minute — otherwise scanners could fill
> the in-memory trace ring.

### Example Alerting Rules

```promql
# Business error rate spike (over 5% in 5 minutes)
sum(rate(jairouter_trace_errors_total{service="gateway"}[5m]))
  / sum(rate(jairouter_trace_requests_total{service="gateway"}[5m])) > 0.05

# p95 for a single operation above 3 seconds
histogram_quantile(0.95,
  sum by (operation) (rate(jairouter_trace_duration_seconds_bucket{service="gateway"}[5m]))
) > 3

# Upstream calls keep failing
sum by (error_type) (rate(jairouter_trace_errors_total{service="gateway",error_type="upstream"}[5m])) > 0.2

# Static asset 4xx spike (possible scan)
sum(rate(jairouter_web_errors_total[1m])) > 20
```

Error traces also emit a structured log line (`trace.error trace_id=... service=... operation=... duration_ms=...
status=... error_type=...`), which log systems can search directly or feed to external alerting.

## Security, Audit, and Quota Metrics

### Security Metrics (SecurityMetrics)

| Metric (Prometheus name) | Type | Labels | Description |
| --- | --- | --- | --- |
| `jairouter_security_authentication_attempts_total` | Counter | — | Authentication attempts |
| `jairouter_security_authentication_duration_seconds` | Timer | — | Authentication duration |
| `jairouter_security_authentication_successes_total` | Counter | `auth_type` | Successful authentications |
| `jairouter_security_authentication_failures_total` | Counter | `auth_type` `failure_reason` | Failed authentications |
| `jairouter_security_jwt_validations_total` | Counter | `result` (success/failure) | JWT validation results |
| `jairouter_security_jwt_refreshes_total` | Counter | — | JWT refreshes |
| `jairouter_security_jwt_expired_total` | Counter | — | Expired JWTs |
| `jairouter_security_jwt_validation_duration_seconds` | Timer | — | JWT validation duration |
| `jairouter_security_sanitization_operations_total` | Counter | `content_type` `direction` | Sanitization operations |
| `jairouter_security_sanitization_duration_seconds` | Timer | `operation` | Sanitization duration |
| `jairouter_security_violations_total` | Counter | `violation_type` `severity` | Security violations |

### Audit Metrics (AuditMetricsService)

All metrics carry the `application=jairouter` label:

| Metric | Type | Description |
| --- | --- | --- |
| `jairouter_audit_events_total` | Counter | Total audit events |
| `jairouter_audit_events_success_total` | Counter | Audit events written successfully |
| `jairouter_audit_events_failure_total` | Counter | Audit events that failed to write |
| `jairouter_audit_event_write_duration_seconds` | Timer | Audit event write duration |
| `jairouter_audit_total_events` | Gauge | Current cumulative audit event count |

### Quota and Guard Metrics

| Metric (Prometheus name) | Type | Labels | Description |
| --- | --- | --- | --- |
| `jairouter_quota_counter_redis_commands_total` | Counter | `outcome` (success/failure) | Quota Redis commands |
| `jairouter_quota_counter_redis_command_duration_seconds` | Timer | `outcome` | Quota Redis command duration |
| `jairouter_quota_counter_redis_enabled` | Gauge | — | Whether the quota Redis backend is enabled (1/0) |
| `jairouter_quota_counter_degraded_total` | Counter | `reason` | Quota degradation count |
| `jairouter_guard_decisions_total` | Counter | `action` `policy` | Stream guard decisions |

### Error Statistics Metrics (ErrorMetricsCollector)

Prefix defaults to `jairouter.errors` (`jairouter.monitoring.error-tracking.metrics.counter-prefix`):

| Metric (Prometheus name) | Type | Labels | Description |
| --- | --- | --- | --- |
| `jairouter_errors_total` | Counter | — | Total errors |
| `jairouter_errors_<category>_total` | Counter | `error_code` `severity` `module` `model` `operation` `error_type` | Errors by category (labels added only when non-empty) |
| `jairouter_errors_duration_seconds` | Timer | `error_type` `operation` `error_code` `severity` `module` `model` | Error processing duration |

## Runtime and Resource Metrics

| Metric (Prometheus name) | Type | Labels | Description |
| --- | --- | --- | --- |
| `jairouter_http_server_requests_active` | Gauge | — | Active HTTP requests |
| `jairouter_outbound_requests_inflight` | Gauge | — | In-flight outbound requests |
| `jairouter_sse_active_connections` | Gauge | `endpoint` | Active SSE connections |
| `jairouter_ws_active_sessions` | Gauge | `endpoint` | Active WebSocket sessions |
| `jairouter_eventloop_delay` | Timer | — | Event loop delay (`jairouter.metrics.eventloop.enabled`) |
| `jairouter_cache_response_size` | Gauge | — | Response cache entry count (Caffeine) |
| `jairouter_security_active_users` | Gauge | — | Active users (estimated from per-user cache) |
| `jairouter_security_apikeys_active` | Gauge | — | API keys currently cached |

## JVM and Process Metrics

Standard metrics auto-exported by Spring Boot / Micrometer; common ones:

| Metric | Type | Labels | Description |
| --- | --- | --- | --- |
| `jvm_memory_used_bytes` | Gauge | `area` `id` | JVM memory usage |
| `jvm_memory_max_bytes` | Gauge | `area` `id` | JVM memory limit |
| `jvm_gc_pause_seconds` | Timer | `action` `cause` | GC pause time |
| `jvm_threads_live_threads` | Gauge | — | Live thread count |
| `process_cpu_seconds_total` | Counter | — | Process CPU time |
| `up` | Gauge | `job` | Prometheus scrape target liveness |

```promql
# Heap memory usage
jvm_memory_used_bytes{area="heap"} / jvm_memory_max_bytes{area="heap"} * 100

# Average GC pause time
sum(rate(jvm_gc_pause_seconds_sum[5m])) / sum(rate(jvm_gc_pause_seconds_count[5m]))

# CPU usage
rate(process_cpu_seconds_total[5m]) * 100
```

## Common Query Patterns

### Error Rate

```promql
# Business HTTP 5xx error rate
sum(rate(jairouter_requests_total{status=~"5.."}[5m])) / sum(rate(jairouter_requests_total[5m])) * 100

# Backend call failure rate
sum(rate(jairouter_backend_calls_total{status="failure"}[5m]))
  / sum(rate(jairouter_backend_calls_total[5m])) * 100
```

### Response Time

```promql
# P50 / P95 / P99
histogram_quantile(0.50, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))
histogram_quantile(0.95, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))
histogram_quantile(0.99, sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le))
```

### Service Health

```promql
# Service availability
up{job="jairouter"}

# Backend health ratio
sum(jairouter_backend_health) / count(jairouter_backend_health) * 100

# Circuit breakers in OPEN state
count(jairouter_circuit_breaker_state == 1)
```

### Capacity Planning

```promql
# 24-hour request volume
increase(jairouter_requests_total[24h])

# Daily peak request rate
max_over_time(sum(rate(jairouter_requests_total[5m]))[24h:5m])
```

## Custom Metrics

Register custom metrics by injecting `MeterRegistry`; Micrometer handles the Prometheus naming conversion:

```java
@Component
public class CustomMetrics {
    private final Counter customCounter;

    public CustomMetrics(MeterRegistry registry) {
        this.customCounter = Counter.builder("jairouter.custom.counter")
            .description("Custom counter")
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

## Label Best Practices

1. **Low cardinality**: never put user IDs, IPs, request IDs, or other high-cardinality data in labels
2. **Meaningful**: labels should serve aggregation and alerting
3. **Consistent**: use the same label name for the same concept across metrics
4. **Add carefully**: verify cardinality is bounded before adding a label

```promql
# Recommended: aggregate by low-cardinality labels
sum by (service, status) (rate(jairouter_requests_total[5m]))
```

## Related Documentation

- [Monitoring Setup Guide](setup.md)
- [Grafana Dashboard Guide](dashboards.md)
- [Alerting Configuration Guide](alerts.md)
- [Troubleshooting Guide](troubleshooting.md)

---

**Tip**: Both metrics and this document follow code registration points; if the document disagrees with the actual `/actuator/prometheus` output, trust the code and endpoint output and report the discrepancy.
