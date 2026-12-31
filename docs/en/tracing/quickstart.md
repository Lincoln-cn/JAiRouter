# Quick Start

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-06-15
> **Git Commit**: 933eeadf
> **Author**: Lincoln
<!-- /版本信息 -->

This guide will help you quickly enable and configure the distributed tracing feature of JAiRouter.

## Prerequisites

- Java 17 or higher
- JAiRouter service is running normally
- Basic understanding of YAML configuration files

## Basic Configuration

### 1. Enable Tracing

Add tracing configuration in `application.yml`:

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    service-version: "1.0.0"
```

### 2. Configure Sampling Strategy

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    sampling:
      strategy: "ratio"  # Options: ratio (default), rule, adaptive — see config-reference (issue #234)
      ratio: 1.0         # 100% sampling (recommended for development)
```

### 3. Select Exporter

#### Console Log Export (Recommended for Development)

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    exporter:
      type: "logging"
```

#### Jaeger Compatibility Configuration (Actually Uses OTLP)

`type: "jaeger"` is a compatibility entry: the implementation converts `jaeger.endpoint` to the OTLP gRPC
port 4317 and sends via the OTLP gRPC exporter (the `http://localhost:14268/api/traces` below is rewritten
to `http://localhost:4317`). Native Jaeger protocol has been removed; for production, use the OTLP
configuration below directly.

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    exporter:
      type: "jaeger"
      jaeger:
        endpoint: "http://localhost:14268/api/traces"
```

#### OTLP Export (Standard Protocol)

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    exporter:
      type: "otlp"
      otlp:
        # Checked in issue #159: there is no protocol knob (OtlpConfig only has endpoint /
        # timeout / headers / compression); OTLP runs over gRPC.
        endpoint: "http://localhost:4317"
```

## Verify Configuration

### 1. Start Service

```bash
# Using Maven to start
mvn spring-boot:run

# Or using Docker
docker-compose up
```

### 2. Check Tracing Logs

After startup, you should see tracing logs similar to the following in the console:

```json
{
  "timestamp": "2024-01-15T10:30:15.123Z",
  "level": "INFO",
  "service": "jairouter",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "spanId": "00f067aa0ba902b7",
  "message": "Request processed successfully",
  "duration": 150,
  "http.method": "POST",
  "http.url": "/api/v1/chat/completions"
}
```

### 3. Send Test Request

```bash
# Send API request
curl -X POST http://localhost:8080/api/v1/chat/completions \
  -H "X-API-Key: <your-api-key>" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "gpt-3.5-turbo",
    "messages": [{"role": "user", "content": "Hello"}]
  }'
```

### 4. View Tracing Data

Depending on your configured exporter type:

#### Log Export
Check tracing information in application logs:

```bash
# View latest tracing logs
tail -f logs/jairouter-all.log | grep traceId
```

#### Jaeger UI
Open browser and visit `http://localhost:16686`, search for service name "jairouter".

#### OTLP Collector
Check your OTEL collector configuration and backend storage.

## Configure Sampling Strategy

### Ratio Sampling (Development Environment)

```yaml
jairouter:
  tracing:
    sampling:
      # Sampling strategy (real since issue #234): ratio uses the ratio only, rule matches rules,
      # adaptive needs its sub-config enabled.
      strategy: "ratio"
      ratio: 1.0  # 100% sampling for development debugging
```

### Rule Sampling (Production Environment)

```yaml
jairouter:
  tracing:
    sampling:
      # Rule sampling needs strategy: rule (issue #234); a rule is condition + ratio
      # (condition is an attribute expression supporting >= / <= / == / !=, see
      # RuleBasedSamplingStrategy.matchesRule); the five old keys do not exist.
      # Requests matching no rule fall back to sampling.ratio.
      strategy: "rule"
      rules:
        - condition: "http.status_code >= 500"                 # Error requests: always sample
          ratio: 1.0
        - condition: "http.route == /api/v1/chat/completions"  # Critical route: 50%
          ratio: 0.5
```

### Adaptive Sampling (Recommended)

```yaml
jairouter:
  tracing:
    sampling:
      # Adaptive sampling needs strategy: adaptive AND adaptive.enabled=true (issue #234); the three
      # old keys do not exist.
      strategy: "adaptive"
      adaptive:
        enabled: true
        target-spans-per-second: 100  # Target spans per second
        min-ratio: 0.1                # Lower bound of the sampling ratio
        max-ratio: 1.0                # Upper bound of the sampling ratio
        adjustment-interval: 30       # Adjustment interval (seconds)
```

## Performance Tuning

### 1. Async Export Configuration

```yaml
jairouter:
  tracing:
    # Checked in issue #224: the batch processor parameters are **not** under open-telemetry
    # (the old sdk.trace.processors.batch.* keys had no consumer and were deleted) but under
    # performance.
    performance:
      batch:
        size: 100          # Max spans per export batch
        timeout: 30s       # Export timeout (also used as the schedule delay)
      buffer:
        size: 2048         # Queue capacity
```

### 2. Memory Management

```yaml
jairouter:
  tracing:
    # Checked in issue #159: the real path is performance.memory, and cleanup-interval /
    # span-ttl do not exist (the fields are max-spans-in-memory / memory-limit-mb / gc-interval).
    performance:
      memory:
        max-spans-in-memory: 10000
        memory-limit-mb: 100
        gc-interval: 60s
```

### 3. Dynamic Sampling Rate Adjustment

It is recommended to start with a low sampling rate in production environments:

```yaml
jairouter:
  tracing:
    sampling:
      # Adaptive sampling requires both strategy: adaptive and adaptive.enabled=true
      strategy: "adaptive"
      adaptive:
        enabled: true
        target-spans-per-second: 50
        min-ratio: 0.01    # 1% lower bound of the sampling ratio
        max-ratio: 1.0
```

## Integration Monitoring

### 1. Integration with Prometheus

The tracing system exposes the following monitoring metrics (only some of them are actually written in the current version; see below):

```yaml
management:
  endpoints:
    web:
      exposure:
        include: "health,info,metrics,prometheus"
  metrics:
    export:
      prometheus:
        enabled: true
```

Visit `http://localhost:8080/actuator/prometheus` to view tracing-related metrics. Under the default security
configuration, `/actuator/prometheus` requires the `ADMIN` role (`/actuator/**` is protected by ADMIN);
to allow anonymous scraping, set `jairouter.security.prometheus-public=true`.

### 2. Key Metrics

Trace metrics actually written in the current version (recorded by `TraceMetricsRecorder` when the HTTP trace is recorded):

- `jairouter_trace_requests_total` - total traces (tags: `service`, `operation`, `status`)
- `jairouter_trace_duration_seconds` - trace duration histogram (tags: `service`, `operation`; only traces with duration > 0)
- `jairouter_trace_errors_total` - total error traces (tags: `service`, `operation`, `error_type`; only traces with an error span)

Example PromQL queries (using only the metrics written above):

```promql
# Total traces and error ratio
sum(rate(jairouter_trace_requests_total[5m]))
sum(rate(jairouter_trace_errors_total[5m])) / sum(rate(jairouter_trace_requests_total[5m]))

# Trace p95 duration (seconds)
histogram_quantile(0.95, sum by (le) (rate(jairouter_trace_duration_seconds_bucket[5m])))
```

> **Export, sampling and processing metrics are not wired to a producer in the current version.** The
> `TracingMetricsDelegate` metrics `jairouter_tracing_operations_total`, `jairouter_tracing_operation_duration_seconds`,
> `jairouter_tracing_export_total`, `jairouter_tracing_export_duration_seconds`,
> `jairouter_tracing_export_batch_size`, `jairouter_tracing_sampling_decisions_total`,
> `jairouter_tracing_processing_total`, `jairouter_tracing_processing_duration_seconds`
> are registered but no production caller records them: Prometheus has no samples and `/actuator/metrics/<name>` may return 404.
> The `jairouter_tracing_operations_total` and `jairouter_tracing_operation_duration_seconds` metrics are only written on the
> adapter error path (`operation="adapter_error"`), so they do not represent normal requests. Do not build alerts or dashboards that rely on these metrics.
> Data-quality (`jairouter_tracing_data_quality_*`) and analysis (`jairouter_tracing_analysis_*`) metrics are likewise not wired.
>
> The internal Micrometer metrics of `TracingPerformanceMonitor` use `tracing.*` names without the `jairouter_` prefix:
> `tracing.overhead` and `tracing.processing.latency` are recorded on the request path; `tracing.memory.usage` is a Gauge
> computed on read (heap usage percentage); `tracing.performance.anomalies` is only incremented when the operation name hits the built-in
> slow-operation threshold table (`trace.export`, `span.process`, `memory.check`, `batch.process`), which does not include the
> operation names recorded on the request path (`http.request`, `error.handling` and the WebFilter's `METHOD /path`), so normal requests do not increase it.

## Common Issues

### Q: Tracing data is not exported

**Check items:**
1. Confirm `jairouter.tracing.enabled=true`
2. Check if exporter configuration is correct
3. Verify network connection (Jaeger/OTLP endpoint)
4. Check error messages in application logs

### Q: Performance impact is too large

**Optimization suggestions:**
1. Reduce sampling rate: `sampling.ratio: 0.1`
2. Enable async export
3. Adjust batch size
4. Monitor memory usage

### Q: Tracing context is lost

**Troubleshooting steps:**
1. Check if async operations correctly propagate context
2. Confirm the execution order of custom filters
3. Verify WebFlux configuration

## Next Steps

- [Configuration Reference](config-reference.md) - View all configuration options
- [Usage Guide](usage-guide.md) - API reference and best practices
- [Troubleshooting](troubleshooting.md) - Solve common problems
- [Performance Tuning](performance-tuning.md) - Optimize tracing performance
