# Monitoring Setup Guide

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21  
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->



This document describes how to set up and configure the monitoring features of JAiRouter, including basic configuration, monitoring stack deployment, and verification steps.

## Environment Requirements

### System Requirements
- **Operating System**: Windows 10+, Linux, macOS
- **Java**: 17+
- **Docker**: 20.10+ (for monitoring stack deployment)
- **Memory**: At least 4GB available memory
- **Disk**: At least 10GB available space

### Network Ports
- **JAiRouter**: 8080 (application port; actuator and management endpoints use the same port, 8080)
- **Prometheus**: 9090
- **Grafana**: 3001
- **AlertManager**: 9093

## Quick Deployment

### Method 1: One-click Deployment Script (current limitation)

> **Note**: The current `scripts/monitoring/setup-monitoring.ps1` / `setup-monitoring.sh` require
> `monitoring/grafana/provisioning/datasources/prometheus.yml` and
> `monitoring/grafana/provisioning/dashboards/jairouter-dashboards.yml` during configuration validation,
> but the repository ships `datasources.yml` and `dashboards.yml`. Running the script without options
> therefore fails at configuration validation and exits with a non-zero status. Use "Method 2: Manual
> Deployment" below until the script is fixed.

#### Windows PowerShell
```powershell
# The script only supports -Help / -Clean / -Status
.\scripts\monitoring\setup-monitoring.ps1 -Status

# Show help
.\scripts\monitoring\setup-monitoring.ps1 -Help
```

#### Linux/macOS
```bash
# Give execution permission to script
chmod +x scripts/monitoring/setup-monitoring.sh

# The script only supports --help/-h, --clean, --status
./scripts/monitoring/setup-monitoring.sh --status

# Show help
./scripts/monitoring/setup-monitoring.sh --help
```

### Method 2: Manual Deployment

The monitoring stack `docker-compose.monitoring.yml` **does not include a `jairouter` service**; `jairouter` is defined in the root `docker-compose.yml` (service name and container name are both `jairouter`). The monitoring stack reaches the main stack through the external network `jairouter-network`, which must already exist.

#### 1. Start the main application stack (creates the network)
```bash
# The main stack requires these two environment variables (see docker-compose.yml comments)
export JWT_SECRET="<a JWT secret of at least 32 characters>"
export INITIAL_ADMIN_PASSWORD="<admin password>"

docker-compose -f docker-compose.yml up -d
```

#### 2. Set the network name created by the main stack
```bash
# List the network created by the main stack (Compose prefixes it with the project name)
docker network ls --filter name=jairouter-network

# The monitoring stack looks for the unprefixed jairouter-network by default; set the actual name explicitly
export JAIROUTER_NETWORK_NAME="<main project name>_jairouter-network"
```
In Windows PowerShell use `$env:JAIROUTER_NETWORK_NAME = "<main project name>_jairouter-network"`.

#### 3. Start the monitoring stack
```bash
docker-compose -f docker-compose.monitoring.yml up -d
```

#### 4. Verify service status
```bash
# Check service status
docker-compose -f docker-compose.monitoring.yml ps

# Check service logs
docker-compose -f docker-compose.monitoring.yml logs
```

## Basic Configuration

### JAiRouter Application Configuration

Enable monitoring in `application.yml`:

```yaml
# Monitoring metrics configuration
monitoring:
  # Enable monitoring configuration (bound to MonitoringProperties)
  enabled: true
  
  # Metric prefix
  prefix: "jairouter"
  
  # Metric collection interval
  collection-interval: 10s
  
  # Enabled metric categories
  enabled-categories:
    - system      # System metrics
    - business    # Business metrics
    - infrastructure  # Infrastructure metrics
  
  # Custom tags
  custom-tags:
    environment: "${spring.profiles.active:default}"
    version: "@project.version@"

# Spring Actuator configuration
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
      base-path: /actuator
  
  endpoint:
    health:
      show-details: always
    prometheus:
      cache:
        time-to-live: 10s
  
  metrics:
    export:
      prometheus:
        enabled: true
        descriptions: true
        step: 10s
```

> **Conditional registration switch**: `monitoring.metrics.enabled` (default `true`) is read only by `MonitoringEnabledCondition` and controls whether monitoring-related `@Conditional` beans are registered. It is not a field of `MonitoringProperties` and is separate from `monitoring.enabled` above.

### Prometheus Configuration

The repository ships `monitoring/prometheus/prometheus.yml`; the core scrape configuration is:

```yaml
global:
  scrape_interval: 15s
  evaluation_interval: 15s

rule_files:
  - "rules/*.yml"

scrape_configs:
  - job_name: 'jairouter'
    static_configs:
      - targets: ['jairouter:8080']
    metrics_path: '/actuator/prometheus'
    scrape_interval: 10s
    scrape_timeout: 5s
    honor_labels: true

alerting:
  alertmanagers:
    - static_configs:
        - targets:
          - alertmanager:9093
```

> Scrape authentication: with the default `jairouter.security.prometheus-public: false`, `/actuator/prometheus` requires ADMIN credentials, and the `jairouter` job above sends no credentials, so scraping returns 401. To make scraping work, either explicitly set `jairouter.security.prometheus-public: true` in JAiRouter to make the endpoint anonymous (metric labels may expose sensitive information, so use this only on a controlled network), or send the `ADMIN` JWT in the `X-Jairouter-Token` request header on scrape requests (for example through a reverse proxy that injects the header; Prometheus's native `authorization` Bearer header is not recognized by this project — gateway JWT authentication reads only the `X-Jairouter-Token` header by default).

### Grafana Configuration

#### Data Source Auto Configuration

The repository uses `monitoring/grafana/provisioning/datasources/datasources.yml`:

```yaml
apiVersion: 1

datasources:
  - name: Prometheus
    type: prometheus
    access: proxy
    url: http://prometheus:9090
    isDefault: false
    editable: true
```

#### Dashboard Auto Import

The repository uses `monitoring/grafana/provisioning/dashboards/dashboards.yml`:

```yaml
apiVersion: 1

providers:
  - name: 'JAiRouter Dashboards'
    orgId: 1
    folder: 'JAiRouter'
    folderUid: 'jairouter'
    type: file
    disableDeletion: false
    updateIntervalSeconds: 30
    allowUiUpdates: true
    options:
      path: /var/lib/grafana/dashboards
      foldersFromFilesStructure: false
```

## Docker Compose Configuration

### Actual Deployment Structure

The repository's `docker-compose.monitoring.yml` contains only monitoring components (`prometheus`, `grafana`, `alertmanager`, `loki`, `promtail`, `tempo`, `node-exporter`, `redis`, `mysqld-exporter`, `blackbox-exporter`); it **does not include a `jairouter` service**. `jairouter` is defined in the main `docker-compose.yml`.

The monitoring stack's network configuration is:

```yaml
networks:
  jairouter-network:
    external: true
    name: ${JAIROUTER_NETWORK_NAME:-jairouter-network}
```

Therefore `jairouter-network` must be created by the main stack first (or created manually). The main `docker-compose.yml` defines `jairouter-network` without a fixed `name`, so Compose prefixes it with the project name; use `docker network ls --filter name=jairouter-network` to find the actual name and set `JAIROUTER_NETWORK_NAME` before starting the monitoring stack. See "Method 2: Manual Deployment" above for the startup order.

## Verify Installation

### 1. Check Service Status

```bash
# Check all service status
docker-compose -f docker-compose.monitoring.yml ps

# Check JAiRouter health status
curl http://localhost:8080/actuator/health

# Check Prometheus target status
curl http://localhost:9090/api/v1/targets
```

### 2. Verify Metrics Collection

🔑 **Admin credentials are required**: the `/actuator/**` calls below go through the **normal authentication chain** — by default only
> `/actuator/health` (including the `liveness` / `readiness` sub-paths) and `/actuator/info` are anonymous;
> `/actuator/prometheus` also needs the ADMIN role by default and is anonymous only when
> `jairouter.security.prometheus-public: true` is explicitly set (`security-base.yml` defaults to `prometheus-public: false`); all other actuator endpoints also need the
> ADMIN role. **Without credentials you get `401 AUTH_MISSING`.**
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
# Check metrics endpoint (ADMIN required by default, using the $TOKEN obtained above;
# anonymous only when jairouter.security.prometheus-public: true is explicitly set)
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/prometheus

# Check a specific metric (ADMIN required, using the $TOKEN obtained above)
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_requests_total
```

### 3. Verify Grafana Dashboard

1. Visit http://localhost:3001
2. Log in with admin/admin
3. Check data source connection status
4. Verify dashboard displays data correctly

## Environment-Specific Configuration

### Development Environment

```yaml
# application-dev.yml
monitoring:
  enabled: true
  sampling:
    request-metrics: 1.0
    backend-metrics: 1.0
  performance:
    async-processing: false

management:
  endpoints:
    web:
      exposure:
        include: "*"
```

### Production Environment

```yaml
# application-prod.yml
monitoring:
  enabled: true
  sampling:
    request-metrics: 0.1
    backend-metrics: 0.5
  performance:
    async-processing: true
    batch-size: 500

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
```

### Test Environment

```yaml
# application-test.yml
monitoring:
  enabled: false
  # Conditional registration switch (default true): not a MonitoringProperties field
  metrics:
    enabled: false

management:
  endpoints:
    web:
      exposure:
        include: health
```

## Security Configuration

### Endpoint Security

- Actuator uses the same port as the application, `8080`: `monitoring-base.yml` does not set `management.server.port`, and Prometheus scrapes `jairouter:8080/actuator/prometheus`.
- Do not set `management.server.port: 8081`, `management.endpoints.web.path-mapping.prometheus: /metrics`, or `management.security.enabled`: they move actuator away from the `8080` port and default path used by the docs and Prometheus, breaking scraping and health checks. `management.security.enabled` has been removed since Spring Boot 2, and the `spring.security.user.*` Basic-auth example does not apply to this project's current security configuration.
- Current authentication: by default only `/actuator/health` (including the `liveness`/`readiness` sub-paths) and `/actuator/info` are anonymous; `/actuator/prometheus` and all other actuator endpoints require an `ADMIN` JWT (via the `X-Jairouter-Token` header). `/actuator/prometheus` is anonymous only when `jairouter.security.prometheus-public: true` is explicitly set (`security-base.yml` defaults to `prometheus-public: false`). `/api/**` requires a JWT or API Key and is checked against the permission rules.

### Network Security

```yaml
# Restrict Prometheus access
networks:
  monitoring:
    driver: bridge
    ipam:
      config:
        - subnet: 172.20.0.0/16
```

## Performance Optimization

### Metrics Sampling Configuration

```yaml
monitoring:
  sampling:
    request-metrics: 0.1    # 10% sampling
    backend-metrics: 0.5    # 50% sampling
    infrastructure-metrics: 0.1
```

### Asynchronous Processing Configuration

```yaml
monitoring:
  performance:
    async-processing: true
    batch-size: 100
    buffer-size: 1000
```

## Troubleshooting

### Common Issues

#### 1. Metrics Endpoint Unreachable
**Symptom**: Accessing `/actuator/prometheus` returns 404

**Solution**:
```yaml
management:
  endpoints:
    web:
      exposure:
        include: prometheus
```

#### 2. Grafana Cannot Connect to Prometheus
**Symptom**: Dashboard shows "No data"

**Solution**:
```bash
# Check network connectivity
docker exec grafana curl http://prometheus:9090/api/v1/query?query=up

# Check Prometheus configuration
docker exec prometheus cat /etc/prometheus/prometheus.yml
```

#### 3. Monitoring Data is Empty
**Symptom**: Prometheus endpoint returns empty data

**Solution**:
```yaml
monitoring:
  enabled: true
  enabled-categories:
    - system
    - business
    - infrastructure
```

### Log Checking

```bash
# Check JAiRouter logs
docker logs jairouter

# Check Prometheus logs
docker logs prometheus

# Check Grafana logs
docker logs grafana
```

## Maintenance Operations

### Backup Configuration

```bash
# Backup configuration files
tar -czf monitoring-config-backup-$(date +%Y%m%d).tar.gz monitoring/

# Backup Grafana data
docker exec grafana tar -czf /tmp/grafana-backup.tar.gz /var/lib/grafana
docker cp grafana:/tmp/grafana-backup.tar.gz ./grafana-backup-$(date +%Y%m%d).tar.gz
```

### Update Monitoring Stack

```bash
# Pull latest images
docker-compose -f docker-compose.monitoring.yml pull

# Restart services
docker-compose -f docker-compose.monitoring.yml up -d
```

### Clean Up Old Data

```bash
# Clean up unused Docker volumes
docker volume prune

# Clean up old Prometheus data (use with caution)
docker exec prometheus rm -rf /prometheus/01*
```

## Next Steps

After setup is complete, you can:

1. [Configure Grafana Dashboards](dashboards.md)
2. [Set up Alert Rules](alerts.md)
3. [Learn about Available Metrics](metrics.md)
4. [Perform Performance Optimization](performance.md)

---

**Note**: Before deploying in production environments, ensure appropriate security measures and resource limits are configured.
