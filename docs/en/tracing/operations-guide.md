# Operations Guide

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2027-01-01
> **Git Commit**: 933eeadf
> **Author**: Lincoln
<!-- /版本信息 -->

This document provides a complete guide for operating the JAiRouter distributed tracing system in production environments.

## Production Deployment

### Environment Preparation

#### System Requirements
- **JVM**: OpenJDK 17 or higher
- **Memory**: Minimum 4GB, recommended 8GB+
- **CPU**: 4 cores or more
- **Disk**: SSD storage, at least 50GB available space

#### Dependency Services
```yaml
# docker-compose.yml example
version: '3.8'
services:
  jairouter:
    image: jairouter:latest
    environment:
      - JAIROUTER_TRACING_ENABLED=true
      - JAIROUTER_TRACING_EXPORTER_TYPE=otlp
    depends_on:
      - otel-collector
      
  otel-collector:
    image: otel/opentelemetry-collector:latest
    # This repository has no otel-config.yaml: provide your own Collector configuration
    # (at least an OTLP gRPC receiver on 4317 plus an exporter to your backend) and pass its
    # path explicitly via command; flag and path must match the Collector image you use
    command: ["--config", "/etc/otelcol/config.yaml"]
    ports:
      - "4317:4317"
    volumes:
      - ./otel-config.yaml:/etc/otelcol/config.yaml
```

> ⚠️ The `otel-collector` snippet above **cannot run as-is**: `otel-config.yaml` is not in this
> repository and must be created; it needs at least an OTLP gRPC receiver (4317) and an exporter to
> your backend, and the path in `command` must match the volume mount and how your image is invoked.

### Production Configuration

#### Basic Configuration
```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter-prod"
    service-version: "${app.version}"
    service-namespace: "production"

    # Sampling configuration
    #
    # Checked in issues #159 / #234: `default-ratio` and the four adaptive keys
    # base-sample-rate / max-traces-per-second / error-sample-rate / slow-request-threshold have no
    # backing fields; `strategy` however became real in issue #234, with values ratio / rule / adaptive.
    sampling:
      # This example enables adaptive sampling; for pure ratio sampling set strategy: ratio
      # (ratio is then used), or use rule plus rules to always sample matching spans.
      # adaptive also needs adaptive.enabled: true, otherwise it falls back to the global ratio.
      strategy: adaptive
      ratio: 0.01      # Global sampling ratio (v2.7.9+ default is 0.1; 1% for busy production; also the adaptive starting/fallback ratio)
      
      # Adaptive sampling (takes effect when strategy: adaptive and enabled: true)
      adaptive:
        enabled: true                 # Turn adaptive sampling on
        target-spans-per-second: 100  # Target spans per second
        min-ratio: 0.01               # Lower bound of the sampling ratio
        max-ratio: 1.0                # Upper bound of the sampling ratio
        adjustment-interval: 30       # Adjustment interval (seconds)
    
    # Export configuration (v2.7.x optimized)
    exporter:
      type: "otlp"
      # The implementation uses OtlpGrpcSpanExporter (OTLP gRPC); the default port is 4317
      # (tracing-base.yml default endpoint http://localhost:4317). This points at the collector's
      # gRPC port on the same compose network.
      otlp:
        endpoint: "http://otel-collector:4317"
        timeout: 10s
        compression: "gzip"

    # Performance configuration (v2.7.x optimized)
    performance:
      # Note: async-processing is only echoed by /actuator/info and has no behavior consumer in
      # the current code. Do not treat it as an async switch (the tracing processor always runs).
      async-processing: true
      # Async processing thread pool (issue #215: async.worker-threads / async.queue-size
      # were dead keys that never took effect; the names that match the code are thread-pool.*)
      thread-pool:
        core-size: 8
        queue-capacity: 8192
      batch:
        timeout: 30s
        size: 2048
      buffer:
        size: 8192
      
    # Sanitization: only `sanitization.enabled` (the switch) and `logging.sensitive-fields`
    # (extra field names on top of built-in fields/patterns — see TracingSanitizationService)
    # actually take effect. Note: `security.sanitization.inherit-global-rules` and
    # `sensitive-attributes` are only echoed by /actuator/info, and `additional-patterns` is loaded
    # into tracingSanitizationRules without any reader — none of the three affects sanitization.
    logging:
      sensitive-fields:
        - "authorization"
        - "cookie"
        - "x-api-key"
    security:
      sanitization:
        enabled: true
```

#### JVM Tuning
```bash
# Production JVM parameters (JDK 17+: the -XX:+PrintGC* / -Xloggc family is deprecated)
-Xmx8g -Xms8g
-XX:+UseG1GC
-XX:MaxGCPauseMillis=200
-Xlog:gc*:file=/var/log/jairouter/gc.log:time,uptime,level,tags:filecount=5,filesize=50M
```

## Monitoring and Alerting

### Prometheus Metrics Configuration

#### Metric Collection
```yaml
# prometheus.yml
scrape_configs:
  - job_name: 'jairouter-tracing'
    static_configs:
      - targets: ['jairouter:8080']
    metrics_path: '/actuator/prometheus'
    scrape_interval: 30s
```

> ⚠️ The scrape job above carries no credentials, while `/actuator/prometheus` requires the ADMIN
> role by default (`jairouter.security.prometheus-public` defaults to `false`), so scraping it
> as-is returns `401`. Add the authentication the service requires in your scrape configuration
> (see the Prometheus documentation), or explicitly set
> `jairouter.security.prometheus-public=true` to allow anonymous scraping (evaluate the exposure
> risk first).

#### Key Metrics
```promql
# Trace requests (one per completed trace, tagged service/operation/status)
rate(jairouter_trace_requests_total[5m])

# Trace duration p95 (histogram; the recorder publishes percentile buckets)
histogram_quantile(0.95, sum by (le, service) (rate(jairouter_trace_duration_seconds_bucket[5m])))

# Error traces (tagged error_type)
rate(jairouter_trace_errors_total[5m])

# Tracing heap usage ratio reported by the performance monitor, 0-100
tracing_memory_usage
```

> ⚠️ The following metrics have **no production writer** in the current code and cannot be used
> to judge export or sampling health: `jairouter_tracing_export_total`,
> `jairouter_tracing_export_duration_seconds`, `jairouter_tracing_export_batch_size` and
> `jairouter_tracing_sampling_decisions_total` (their recording methods in `TracingMetricsDelegate`
> are only invoked from the metric-event replay path; no production code produces those events
> today). `jairouter_tracing_operations_total` and
> `jairouter_tracing_operation_duration_seconds` are written only by
> `AdapterMetricsRecorder.recordError` (`operation="adapter_error"`, `status="failure"`), not as
> general tracing operation counters.

### Alert Rules

```yaml
# tracing-alerts.yml
# Note: jairouter_tracing_export_total currently has no production writer, so the export failure
# alert is no longer provided; use the /actuator/health tracing component and logs instead.
groups:
  - name: jairouter_tracing
    rules:
      - alert: TracingMemoryUsageHigh
        expr: tracing_memory_usage > 85
        for: 1m
        labels:
          severity: critical
          service: jairouter
        annotations:
          summary: "High tracing system memory usage"
          
      - alert: TracingSlowRequests
        expr: histogram_quantile(0.95, sum by (le) (rate(jairouter_trace_duration_seconds_bucket[5m]))) > 5
        for: 3m
        labels:
          severity: warning
        annotations:
          summary: "95% of request processing time exceeds 5 seconds"
```

### Grafana Dashboard

#### Core Panel Configuration
```json
{
  "dashboard": {
    "title": "JAiRouter Tracing Monitoring",
    "panels": [
      {
        "title": "Request Tracing Overview",
        "type": "stat",
        "targets": [
          {
            "expr": "rate(jairouter_trace_requests_total[5m])",
            "legendFormat": "RPS"
          }
        ]
      }
    ]
  }
}
```

> The export status panel has been removed: `jairouter_tracing_export_total` has no production
> writer (see "Key Metrics").

## Capacity Planning

### Memory Planning

#### Span Memory Estimation
```bash
# Each Span occupies approximately 2KB of memory
# 1000 requests per second, 10% sampling rate; retention is bounded by max-spans-in-memory
# Worst case = 10000 retained spans * 2KB ≈ 20MB

# Recommended configuration
jairouter:
  tracing:
    # Checked in issue #159: the path is performance.memory, and there is no span-ttl knob
    # (the model has no fixed TTL; eviction is driven by memory-limit-mb plus gc-interval).
    performance:
      memory:
        max-spans-in-memory: 100000  # Adjust based on memory capacity
        memory-limit-mb: 100
        gc-interval: 60s
```

#### Dynamic Adjustment Strategy
```yaml
# Checked in issue #159: neither memory-threshold nor auto-cleanup has a backing field.
# Memory pressure is driven by memory-limit-mb (eviction starts once it is exceeded) and the
# check frequency is gc-interval.
jairouter:
  tracing:
    performance:
      memory:
        memory-limit-mb: 80   # Lower the limit to evict sooner
        gc-interval: 30s      # Check more often
```

### Storage Planning

#### Log Storage
```yaml
# logback-spring.xml
<configuration>
    <appender name="TRACING_FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
        <file>/var/log/jairouter/tracing.log</file>
        <rollingPolicy class="ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy">
            <fileNamePattern>/var/log/jairouter/tracing.%d{yyyy-MM-dd}.%i.log.gz</fileNamePattern>
            <maxFileSize>100MB</maxFileSize>
            <maxHistory>30</maxHistory>
            <totalSizeCap>10GB</totalSizeCap>
        </rollingPolicy>
    </appender>
</configuration>
```

## Security Operations

### Data Sanitization Check

```bash
# Regularly check if sensitive data is properly sanitized
grep -r "password\|token\|secret" /var/log/jairouter/tracing.log

# Check sensitive information in configuration
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/tracing/actuator/config | \
  jq '.security.sanitization.sensitiveAttributes'
```

### Access Control Audit

> Checked in issues #159 / #224 batch B: the whole `jairouter.tracing.security.audit` section
> **does not exist** — its fields (`enabled` / `audit-data-access` / `audit-config-changes` /
> `storage.audit-log-retention` and 7 more) had no consumer anywhere: tracing-side auditing was never
> implemented. The fields and the example were removed.
>
> Auditing should be implemented (a consumer first) before the configuration comes back. Note the
> distinction: the auth module has its own, real security auditing (`SecurityProperties.audit` plus the
> `/api/security/audit` endpoints) — unrelated to this section.

### Encryption Configuration Management

```bash
# Manage sensitive configuration using environment variables
export JAIROUTER_TRACING_EXPORTER_OTLP_HEADERS_API_KEY="your-api-key"

# Or use Kubernetes Secret
kubectl create secret generic tracing-config \
  --from-literal=api-key=your-api-key
```

## Performance Tuning

### Real-time Performance Monitoring

🔑 **Admin credentials are required**: the `/actuator/**` calls below go through the **normal authentication chain** — only
> `/actuator/health` (including the `liveness` / `readiness` sub-paths) and `/actuator/info` are anonymous (for k8s
> probes); everything else (including `/actuator/prometheus`) needs the ADMIN role. Prometheus scraping must carry the
> required credentials, or you can explicitly set `jairouter.security.prometheus-public=true` to allow anonymous
> scraping (evaluate the exposure risk first). **Without credentials you get `401 AUTH_MISSING`.**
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
# Monitoring script example
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)
while true; do
    echo "=== $(date) ==="
    
    # CPU usage
    echo "CPU: $(top -bn1 | grep "Cpu(s)" | awk '{print $2}' | cut -d'%' -f1)"
    
    # Memory usage
    echo "Memory: $(free -m | awk 'NR==2{printf "%.1f%%", $3*100/$2}')"
    
    # Trace requests (real writer: TraceMetricsRecorder; /actuator/metrics uses the Micrometer name)
    curl -s -H "X-Jairouter-Token: $TOKEN" \
      http://localhost:8080/actuator/metrics/jairouter_trace_requests_total | \
      jq '.measurements[0].value'
    
    sleep 30
done
```

### Automated Tuning

> Checked in issue #159: **there is no `jairouter.tracing.auto-tuning` section** — nothing in the
> code base binds it, so the example had no effect. The only "automatic" behaviors that exist are
> `sampling.adaptive.*` (adjusts the sampling ratio towards a target span rate) and
> `performance.memory.gc-interval` (periodic memory-pressure check) — see "Memory Planning" above.

## Backup and Recovery

### Configuration Backup

```bash
# Daily configuration backup script
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)
DATE=$(date +%Y%m%d)
BACKUP_DIR="/backup/jairouter-config"

# Backup current configuration
mkdir -p $BACKUP_DIR
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/tracing/actuator/config > \
  $BACKUP_DIR/config-$DATE.json

# Keep 30 days of backups
find $BACKUP_DIR -name "config-*.json" -mtime +30 -delete
```

### Tracing Data Backup

> Checked in issue #159: **there is no `exporter.backup` section** — tracing has no built-in
> backup/archival capability (nothing in the code base binds it). For long-term retention, point
> `exporter.type` at a backend that stores data (an OTLP backend / a log pipeline), or back up the
> database as described under "Configuration Backup".

## Upgrade and Maintenance

### Rolling Upgrade Strategy

```bash
# Rolling upgrade script
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)

# 1. Health check
curl -f -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq -e '.components.tracing' > /dev/null || exit 1

# 2. Export current configuration
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config \
  > /tmp/pre-upgrade-config.json

# 3. Perform upgrade
docker-compose pull jairouter
docker-compose up -d jairouter

# 4. Post-upgrade verification
sleep 30
curl -f -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq -e '.components.tracing' > /dev/null || {
    echo "Upgrade failed, rolling back..."
    docker-compose down
    # Rollback logic
}
```

### Maintenance Window Operations

```bash
# Maintenance mode script
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)
case $1 in
    "enter")
        # Enter maintenance mode
        echo "Entering maintenance mode..."
        
        # Reduce sampling rate to reduce load
        curl -X PUT http://localhost:8080/api/tracing/actuator/config \
             -H "Content-Type: application/json" \
             -H "X-Jairouter-Token: $TOKEN" \
             -d '{"sampling": {"strategy": "ratio", "ratio": 0.01}}'
        
        # Wait for current spans to be processed
        sleep 60
        ;;
        
    "exit")
        # Exit maintenance mode
        echo "Exiting maintenance mode..."
        
        # Restore normal sampling rate
        curl -X PUT http://localhost:8080/api/tracing/actuator/config \
             -H "Content-Type: application/json" \
             -H "X-Jairouter-Token: $TOKEN" \
             -d '{"sampling": {"strategy": "ratio", "ratio": 0.1}}'
        ;;
esac
```

## Emergency Response

### Common Emergency Scenarios

#### 1. Tracing System Overload
```bash
# Emergency sampling rate reduction (runtime update of jairouter.tracing.sampling)
curl -X PUT http://localhost:8080/api/tracing/actuator/config \
     -H "Content-Type: application/json" \
     -H "X-Jairouter-Token: $TOKEN" \
     -d '{"sampling": {"strategy": "ratio", "ratio": 0.001}}'

# Temporarily disable tracing (there is no duration parameter; re-enable via /enable)
curl -X POST http://localhost:8080/api/tracing/actuator/disable \
     -H "X-Jairouter-Token: $TOKEN"
```

#### 2. Exporter Failure
```yaml
# Checked in issue #159: there are no exporter.fallback keys. To degrade the same way, simply
# switch the exporter type to logging (that exporter does exist).
jairouter:
  tracing:
    exporter:
      type: "logging"
      logging:
        enabled: true
```

#### 3. Memory Leak
```bash
# Force GC and memory cleanup
# Force a memory cleanup of the tracing buffer (not a JVM System.gc())
curl -X POST http://localhost:8080/api/tracing/performance/memory/gc \
     -H "X-Jairouter-Token: $TOKEN"
```

### Emergency Contact

Establish emergency response procedures:
1. **Monitoring Alerts** → Automatic notification to operations team
2. **Issue Classification** → Determine impact scope and priority  
3. **Emergency Handling** → Execute predefined emergency scripts
4. **Issue Follow-up** → Record and analyze root causes

## Best Practices Summary

### 1. Monitoring Strategy
- Set multi-level alerts (warning, critical, emergency)
- Regularly check tracing data integrity
- Monitor system resource usage trends

### 2. Performance Optimization
- Adjust sampling rate based on business needs
- Regularly clean up expired data
- Properly configure batch processing size

### 3. Security Control
- Regularly review sensitive data filtering rules
- Enable configuration change audit logs
- Implement principle of least privilege

### 4. Disaster Recovery
- Establish backup and recovery procedures
- Prepare emergency response plans
- Regularly conduct failure drills

## Next Steps

- [Troubleshooting](troubleshooting.md) - Detailed problem diagnosis and solutions
- [Performance Tuning](performance-tuning.md) - In-depth performance optimization guide
- [Usage Guide](usage-guide.md) - API reference and best practices
