# Monitoring JAiRouter with Prometheus + Grafana

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

Once in production, the three questions that matter most are: **how many requests per second, what is the error rate, and what is the P95 latency?** JAiRouter exposes Micrometer metrics on `/actuator/prometheus`; scrape them with Prometheus and chart them in Grafana. This guide gives a minimal working setup and common PromQL queries.

## Prerequisites

- JAiRouter is running and your monitoring stack can reach port `8080` (use the same Docker network or an intranet address).
- Prometheus and Grafana are available (this guide only provides scrape config and queries; it does not assume a specific monitoring deployment).
- Metrics exposure is enabled by default.

## Step 1: Confirm the metrics endpoint

```bash
curl -s http://localhost:8080/actuator/prometheus | head -20
```

Seeing metrics starting with `jairouter_` means it works. Other useful endpoints:

- `GET /actuator/health` (plus `/actuator/health/liveness`, `/actuator/health/readiness`)
- `GET /actuator/info`

`/actuator/health`, `/actuator/info`, and `/actuator/prometheus` allow anonymous access; all other `/actuator/**` endpoints require an ADMIN JWT.

## Step 2: Configure the Prometheus scrape job

Add a job to `prometheus.yml` (replace `jairouter:8080` with your gateway address; use `localhost:8080` on the same host):

```yaml
global:
  scrape_interval: 15s
  evaluation_interval: 15s

scrape_configs:
  - job_name: 'jairouter'
    metrics_path: '/actuator/prometheus'
    scrape_interval: 10s
    scrape_timeout: 5s
    honor_labels: true
    static_configs:
      - targets: ['jairouter:8080']
```

Reload Prometheus (for example `curl -X POST http://localhost:9090/-/reload` or restart it) and confirm `jairouter` is UP under **Status → Targets**.

> On Kubernetes you can use `kubernetes_sd_configs` or point `static_configs` at the Service; the essentials stay: path `/actuator/prometheus`, and a scrape timeout within the interval.

## Step 3: Metrics and PromQL

### Metric groups

| Group | Key metrics |
| --- | --- |
| Inbound requests | `jairouter_requests_total{service, method, status}`, `jairouter_request_duration_seconds` (Histogram), `jairouter_request_size_bytes`, `jairouter_response_size_bytes` |
| Backend calls | `jairouter_backend_calls_total`, `jairouter_backend_call_duration_seconds`, `jairouter_backend_health`, `jairouter_health_check_duration_seconds` |
| Rate limiting | `jairouter_rate_limit_events_total`, `jairouter_rate_limit_remaining`, `jairouter_rate_limit_usage_ratio` |
| Circuit breaker | `jairouter_circuit_breaker_state`, `jairouter_circuit_breaker_events_total` |
| Load balancing | `jairouter_loadbalancer_selections_total`, `jairouter_loadbalancer_delegations_total` |
| Security / quota | `jairouter_security_api_key_daily_token_usage`, `jairouter_security_api_key_daily_request_count`, `jairouter_security_api_key_quota_exceeded_total`, etc. |

Full metric names and labels: [Metrics Reference](../monitoring/metrics.md).

### Four essential queries

**1. Requests per second**

```promql
sum(rate(jairouter_requests_total[5m]))
```

**2. 5xx error rate (percent)**

```promql
sum(rate(jairouter_requests_total{status=~"5.."}[5m]))
/
sum(rate(jairouter_requests_total[5m])) * 100
```

**3. P95 latency (seconds)**

```promql
histogram_quantile(
  0.95,
  sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le)
)
```

**4. Requests per second by service type**

```promql
sum(rate(jairouter_requests_total[5m])) by (service)
```

## Step 4: Suggested Grafana panels

Create a dashboard with at least:

1. **Current RPS** (Stat): query 1.
2. **5xx ratio** (Stat / Gauge): query 2, thresholds at 1% and 5%.
3. **Latency distribution** (Time series): P50/P90/P99 curves via `histogram_quantile`.
4. **Requests by service** (Time series): query 4.
5. **Backend health** (State timeline / Table): `jairouter_backend_health`, `jairouter_circuit_breaker_state`.
6. **Rate-limit events** (Time series): `sum(rate(jairouter_rate_limit_events_total[5m])) by (service, result)` (labels depend on the actual metric; inspect in Explore).

Point the Grafana data source at your Prometheus instance and save/import the dashboard as you prefer.

## Alert rule examples

```yaml
groups:
  - name: jairouter
    rules:
      - alert: JAiRouterHighErrorRate
        expr: |
          sum(rate(jairouter_requests_total{status=~"5.."}[5m]))
          /
          sum(rate(jairouter_requests_total[5m])) > 0.05
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "JAiRouter 5xx ratio above 5%"
      - alert: JAiRouterHighLatency
        expr: |
          histogram_quantile(0.95,
            sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le)) > 2
        for: 10m
        labels:
          severity: warning
        annotations:
          summary: "JAiRouter P95 latency above 2 seconds"
```

Adjust thresholds and `for` durations and route alerts to your existing Alertmanager.

## Common issues

| Symptom | Check |
| --- | --- |
| Prometheus target is DOWN | Confirm `metrics_path: /actuator/prometheus`, target address/port reachability (service name inside containers) |
| No metrics | No traffic yet; send a few `/v1/chat/completions` requests and check again |
| `histogram_quantile` returns NaN | No `_bucket` samples in the window; verify traffic and metric name |
| 401/403 on `/actuator/env` | Expected — actuator endpoints other than health/info/prometheus need an ADMIN JWT |

More monitoring setup and metrics: [Monitoring Setup](../monitoring/setup.md) and [Metrics Reference](../monitoring/metrics.md).

## Next steps

- Build per-team API key usage panels: [Multi-tenant API keys, quotas and rate limits](./multi-tenant-api-keys.md).
- Errors spiking? Start with [Troubleshooting](../troubleshooting/common-issues.md) and [Error Codes](../api-reference/error-codes.md).
