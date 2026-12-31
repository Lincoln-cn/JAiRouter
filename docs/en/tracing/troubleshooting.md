# Troubleshooting

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2027-01-01
> **Git Commit**: b9fa976b
> **Author**: Lincoln
<!-- /版本信息 -->

This document provides diagnosis and solutions for common issues with the JAiRouter distributed tracing feature.

## Tracing Data Issues

### 1. Missing Tracing Data

**Symptoms**:
- No traceId and spanId in logs
- No tracing data in monitoring panels
- Exporter not receiving tracing information

**Diagnosis Steps**:

🔑 **Admin credentials are required**: the `/actuator/**` calls below go through the **normal authentication chain** — by default only
> `/actuator/health` (including the `liveness` / `readiness` sub-paths) and `/actuator/info` are anonymous (for k8s probes);
> `/actuator/prometheus` is **not** anonymous by default (`jairouter.security.prometheus-public=false`) — set it to `true`
> to allow anonymous scraping. Everything else needs the ADMIN role. **Without credentials you get `401 AUTH_MISSING`.**
> (Before the fix even a valid ADMIN JWT got 401: the auth chain was excluded while `hasRole("ADMIN")` was
> still required, so the two cancelled out — see issue #340.)
>
> Fetch a JWT and call the endpoint (verified locally):
>
> ```bash
> TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
>   -H 'Content-Type: application/json' \
>   -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)
> curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics | jq
> ```

```bash
# 1. Check if tracing is enabled (health component `tracing`; needs ADMIN)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'

# 2. Check the runtime view of jairouter.tracing
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config | jq

# 3. Check the effective sampling configuration
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config \
  | jq '.sampling'
```

**Common Causes and Solutions**:

| Cause | Solution |
|------|----------|
| Tracing not enabled | Set `jairouter.tracing.enabled=true` |
| Sampling rate too low | Temporarily set `sampling.ratio=1.0` for testing |
| Exporter configuration error | Check exporter endpoint and authentication configuration |
| Filter order issue | Ensure TracingWebFilter is at the front of the filter chain |

### 2. Partial Data Loss

**Symptoms**:
- Only some requests have tracing data
- Child Spans missing
- Async operations have no tracing information

**Solutions**:

```yaml
# Temporarily increase sampling rate for debugging
jairouter:
  tracing:
    sampling:
      ratio: 1.0

# Enable debug logs (checked in #159: tracing has no logging.level field, use Spring's own level)
logging:
  level:
    org.unreal.modelrouter.monitor.tracing: DEBUG
```

## Performance Issues

### 1. Tracing Causing Performance Degradation

**Symptoms**:
- Significantly increased response time
- Rising CPU usage
- High memory usage

**Performance Analysis**:

```bash
# List tracing-related meters (names contain `tracing` / `trace`)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics \
  | jq '.names[] | select(test("tracing|trace"))'

# Check GC situation
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.gc.pause

# View thread usage
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.threads.live
```

**Optimization Measures**:

```yaml
jairouter:
  tracing:
    # Reduce sampling rate
    sampling:
      ratio: 0.1
    
    # Note on async processing: there is no async section; performance.async-processing is only
    # echoed by /actuator/info and has no behavior consumer today, so do not treat it as a switch
    # (the async tracing processor always runs). The pool lives under performance.thread-pool;
    # the batch processor knobs also live under performance, not under open-telemetry. Merged
    # into one performance mapping below.
    performance:
      thread-pool:
        core-size: 4
      # Optimize batch processing
      batch:
        size: 512
        timeout: 5s
```

### 2. Memory Leak

**Symptoms**:
- Continuously growing heap memory
- OutOfMemoryError occurs
- Frequent GC but memory not released

**Troubleshooting Steps**:

```bash
# 1. Check the heap usage ratio reported by the tracing performance monitor (0-100)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/tracing.memory.usage

# 2. Check the async processor queue and drop counters
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing.details.asyncProcessor'

# 3. Generate a heap dump
jcmd <pid> GC.heap_dump /tmp/heap.hprof
```

**Solutions**:

```yaml
jairouter:
  tracing:
    # Checked in issue #159: the real path is performance.memory, and cleanup-interval /
    # span-ttl do not exist (memory pressure is driven by memory-limit-mb).
    performance:
      memory:
        max-spans-in-memory: 5000    # Limit Span count
        memory-limit-mb: 80          # Tighten the limit to evict sooner
        gc-interval: 15s             # Check more often
```

## Configuration Issues

### 1. Configuration Not Taking Effect

**Symptoms**:
- No changes after modifying configuration
- Configuration validation fails
- Configuration errors at startup

**Check Configuration Syntax**:

```bash
# Validate YAML syntax
python -c "import yaml; yaml.safe_load(open('application.yml'))"

# Check configuration binding (runtime view of jairouter.tracing)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config | jq
```

**Common Configuration Errors**:

```yaml
# ❌ Wrong configuration
jairouter:
  tracing:
    sampling:
      ratio: 1.5                   # Out of range [0.0, 1.0]
    exporter:
      otlp:
        endpoint: "localhost:4317"   # Missing protocol
```

**The correct form of the same configuration** (the two halves are split into separate blocks so
each one passes YAML syntax validation):

```yaml
# ✅ Correct configuration  
jairouter:
  tracing:
    sampling:
      ratio: 1.0
    exporter:
      otlp:
        endpoint: "http://localhost:4317"
```

### 2. Dynamic Configuration Update Failure

**Diagnostic Methods**:

```bash
# Component-level health view (needs ADMIN)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health | jq '.components'

# Read the current runtime configuration (there is no configuration-history endpoint)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config | jq
```

## Exporter Issues

### 1. Jaeger Connection Failure

**Error Message**:
```
Failed to export spans to Jaeger: Connection refused
```

**Resolution Steps**:

```bash
# 1. Verify network connectivity to Jaeger's OTLP gRPC port (4317)
telnet localhost 4317

# 2. Check that the port is listening
netstat -an | grep 4317
```

**Configuration Adjustment**:

```yaml
jairouter:
  tracing:
    exporter:
      type: "jaeger"
      jaeger:
        # Jaeger is actually exported over OTLP gRPC (4317); the legacy 14268/api/traces value is converted to 4317
        endpoint: "http://jaeger:4317"  # Use service name
        timeout: 30s                                # Increase timeout
        # Checked in issue #159: there is no retry-enabled knob
        # (JaegerConfig only has endpoint / timeout / headers).
```

### 2. OTLP Export Errors

**Common Errors**:

| Error | Cause | Solution |
|------|------|----------|
| `UNAUTHENTICATED` | Authentication failure | Check API key configuration |
| `RESOURCE_EXHAUSTED` | Insufficient quota | Reduce sampling rate or contact service provider |
| `DEADLINE_EXCEEDED` | Timeout | Increase export timeout |

## Context Propagation Issues

### 1. Context Loss in Reactive Streams

**Issue Manifestation**:
- No traceId in async operations
- Child Span creation fails
- MDC information missing

**Solutions**:

```java
// ✅ Correct reactive context propagation
return Mono.just(data)
    .flatMap(this::processAsync)
    .contextWrite(Context.of("tracing", TracingContextHolder.getCurrentContext()));

// ❌ Wrong usage - no context propagation
return Mono.just(data)
    .flatMap(this::processAsync);
```

### 2. Context Loss in Thread Pools

**Configure Thread Pool Context Propagation**:

```java
@Bean
public TaskExecutor tracingTaskExecutor() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(4);
    // There is no built-in TracingTaskDecorator: capture and restore the tracing context yourself
    executor.setTaskDecorator(runnable -> {
        TracingContext captured = TracingContextHolder.getCurrentContext();
        return () -> {
            TracingContext previous = TracingContextHolder.getCurrentContext();
            TracingContextHolder.setCurrentContext(captured);
            try {
                runnable.run();
            } finally {
                TracingContextHolder.setCurrentContext(previous);
            }
        };
    });
    return executor;
}
```

## Debugging Tips

### 1. Enable Debug Logs

```yaml
logging:
  level:
    org.unreal.modelrouter.monitor.tracing: DEBUG
    io.opentelemetry: DEBUG
```

### 2. Use Query and Management Endpoints

```bash
# Recent traces
curl -s -H "X-Jairouter-Token: $TOKEN" 'http://localhost:8080/api/tracing/query/recent?limit=20' | jq

# Trace statistics
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/query/statistics | jq

# Export the buffered traces (JSON format, up to 100 records; without startTime/endTime no time range is applied)
curl -s -X POST -H "X-Jairouter-Token: $TOKEN" -H "Content-Type: application/json" \
  -d '{"format":"json","maxRecords":100}' \
  'http://localhost:8080/api/tracing/query/export' | jq
```

### 3. Local Testing Tools

```bash
# Send a request, then look the trace up by traceId in the logs
curl -s http://localhost:8080/api/v1/chat/completions \
  -H 'Content-Type: application/json' -d '{}'

# Tracing state is not exposed through a response header; read it from the health component
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'
```

## Monitoring Alerts

### 1. Key Metrics Monitoring

```yaml
# Prometheus alert rules
# Note: jairouter_tracing_export_total / jairouter_tracing_sampling_decisions_total have no
# production writer today (TracingMetricsDelegate is not wired into any production code), so
# do not build alerts on them. The rules below use the metrics TraceMetricsRecorder really writes.
groups:
  - name: tracing_alerts
    rules:
      - alert: TracingErrorRateHigh
        expr: sum(rate(jairouter_trace_errors_total[5m])) > 0.1
        labels:
          severity: warning
          
      - alert: TracingMemoryHigh
        expr: tracing_memory_usage > 80
        labels:
          severity: critical
```

### 2. Health Checks

```bash
# Tracing health is a component of the main health endpoint (needs ADMIN for details)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'

# Expected shape (details.elapsed / values vary)
{
  "status": "UP",
  "details": {
    "enabled": true,
    "serviceName": "gateway",
    "performanceStatus": "UP",
    "asyncProcessor": {
      "running": true,
      "queueSize": 0,
      "processedCount": 0,
      "droppedCount": 0,
      "successRate": 1.0
    },
    "memoryManager": {
      "heapUsageRatio": 0.1,
      "cacheSize": 0,
      "cacheHitRatio": 0.0,
      "pressureLevel": "LOW"
    },
    "openTelemetry": { "enabled": true, "sdkDisabled": false },
    "exporter": { "type": "jaeger", "loggingEnabled": false }
  }
}
```

## Common Error Codes

The tracing module emits **no** coded error identifiers: no `TRACING_*` code exists anywhere in the
repository. Diagnose tracing failures with the logs and the `/actuator` endpoints described above;
for client-visible error codes see the [error code reference](../api-reference/error-codes.md).

## Getting Support

If you encounter unresolved issues:

1. **View Logs**: Enable DEBUG level logs for detailed information
2. **Check Configuration**: Use actuator endpoints to validate configuration
3. **Performance Analysis**: Use JVM tools to analyze performance issues
4. **Community Support**: Submit issue reports in GitHub Issues

## Next Steps

- [Performance Tuning](performance-tuning.md) - Optimize tracing system performance
- [Operations Guide](operations-guide.md) - Production environment operations best practices
- [Configuration Reference](config-reference.md) - View detailed configuration options
