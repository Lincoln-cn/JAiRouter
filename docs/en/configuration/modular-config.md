# Modular Configuration Guide

<!-- 版本信息 -->
> **Doc Version**: 2.0.0
> **Last Updated**: 2026-05-21
> **Git Commit**: 61384b4a
> **Author**: Lincoln
<!-- /版本信息 -->

## Overview

JAiRouter adopts a **modular configuration management** approach, splitting complex configurations into multiple independent configuration files by function and service module. This design improves configuration maintainability, readability, and reusability.

## Configuration Module Structure (v2.8.x)

### Directory Structure

```
config/
├── common/              # Common infrastructure
│   ├── server.yml       # Server configuration
│   ├── webclient.yml    # WebClient configuration
│   └── logging.yml      # Logging configuration
├── config-service/      # Configuration service
│   └── core.yml         # ConfigurationService settings
├── router/              # Router service
│   ├── adapter.yml      # Adapter configuration
│   ├── loadbalancer.yml # Load balancer configuration
│   ├── ratelimit.yml    # Rate limiting configuration
│   ├── health-check.yml # Health check configuration
│   ├── circuitbreaker.yml # Circuit breaker configuration
│   ├── fallback.yml     # Fallback configuration
│   └── services.yml     # Service instance configuration
├── auth/                # Authentication service
│   ├── jwt.yml          # JWT authentication configuration
│   ├── api-key.yml      # API key configuration
│   ├── audit.yml        # Audit configuration
│   ├── sanitization.yml # Data sanitization configuration
│   └── login-guard.yml  # Login brute-force rate limiting
├── monitor/             # Monitoring service
│   ├── slow-query-alerts.yml
│   ├── error-tracking.yml
│   ├── persistence-monitoring-base.yml
│   ├── business-metrics.yml
│   ├── alert-rules.yml
│   └── rejection-stats.yml
├── tracing/             # Tracing service
│   └── tracing-base.yml
├── persistence/         # Persistence service
│   └── state-persistence-base.yml
├── base/                # Base configurations (legacy)
│   ├── server-base.yml
│   └── model-services-base.yml
└── security/            # Security configurations (legacy)
    ├── security-base.yml
    └── persistence-base.yml
```

### Module Categories

| Module | Directory | Purpose |
|--------|-----------|---------|
| **Common** | `config/common/` | Shared infrastructure (server, webclient, logging) |
| **Config Service** | `config/config-service/` | Configuration management service |
| **Router** | `config/router/` | Routing, load balancing, rate limiting, circuit breaker |
| **Auth** | `config/auth/` | Authentication (JWT, API Key), audit, sanitization |
| **Monitor** | `config/monitor/` | Performance monitoring, error tracking |
| **Tracing** | `config/tracing/` | Distributed tracing |
| **Persistence** | `config/persistence/` | State persistence |

---

## Main Configuration Import

### application.yml

```yaml
spring:
  config:
    import:
      # common module
      - classpath:config/common/server.yml
      - classpath:config/common/webclient.yml
      - classpath:config/common/logging.yml
      - classpath:config/common/scheduling.yml
      - classpath:config/common/cluster.yml

      # config-service module
      - classpath:config/config-service/core.yml

      # router module
      - classpath:config/router/adapter.yml
      - classpath:config/router/loadbalancer.yml
      - classpath:config/router/ratelimit.yml
- classpath:config/router/health-check.yml
      - classpath:config/router/circuitbreaker.yml
      - classpath:config/router/fallback.yml
      - classpath:config/router/services.yml
      - classpath:config/router/rules.yml
      - classpath:config/router/pools.yml
      - classpath:config/router/guard.yml
      - classpath:config/router/pricing.yml
      - classpath:config/router/tags-header.yml

      # auth module
      - classpath:config/auth/jwt.yml
      - classpath:config/auth/api-key.yml
      - classpath:config/auth/audit.yml
      - classpath:config/auth/sanitization.yml
      - classpath:config/auth/login-guard.yml
      - classpath:config/security/pii-reversible.yml

      # monitor module
      - classpath:config/base/monitoring-base.yml
      - classpath:config/monitor/slow-query-alerts.yml
      - classpath:config/monitor/error-tracking.yml
      - classpath:config/monitor/persistence-monitoring-base.yml
      - classpath:config/monitor/business-metrics.yml
      - classpath:config/monitor/alert-rules.yml
      - classpath:config/monitor/rejection-stats.yml

      # tracing module
      - classpath:config/tracing/tracing-base.yml

      # persistence module
      - classpath:config/persistence/state-persistence-base.yml

      # Backward-compatible configuration (legacy paths)
      - classpath:config/base/server-base.yml
      - classpath:config/base/model-services-base.yml
      - classpath:config/security/security-base.yml
      - classpath:config/security/persistence-base.yml

      # External configuration (highest priority: later import wins, must stay last)
      - optional:file:/app/config/application.yml
      - optional:file:/app/config/auth/jwt.yml
      - optional:file:/app/config/router/services.yml
```

---

## Configuration Priority

`spring.config.import` follows a simple rule: **within one list, later entries win** — a later import overrides the same keys from an earlier one. That is why `application.yml` orders them as:

1. Classpath module configuration (`config/**`, priority increases top to bottom)
2. **External mounted configuration** (`/app/config/application.yml`, `/app/config/auth/jwt.yml`, `/app/config/router/services.yml` — deliberately the last three entries)

Above the imports, normal Spring Boot precedence still applies: `application-{profile}.yml` < environment variables < command-line arguments.

> **Upgrade note (v3.5.2+, #634)**: previously the external imports came **first**, so same-named keys in mounted files were silently overridden by classpath defaults; now they take effect. Before upgrading, make sure the keys under `/app/config` hold the values you want — the startup log prints `外部配置已生效（按后导入者优先覆盖 classpath 同名键）: …`, and the absence of that line means the mount was not read.
>
> **Single definition (v3.5.3+, #643)**: `model.services` is defined exactly once, in `config/router/services.yml`; `config/base/model-services-base.yml` now only holds the global policies (`load-balance` / `adapter` / `rate-limit` / `circuit-breaker` / `fallback`). The previous duplication — where the base file silently won because it was imported later — is gone.

---

## Module Configuration Details

### Common Module

#### Server Configuration (`config/common/server.yml`)

```yaml
server:
  port: 8080                    # Service port
  compression:
    enabled: true               # Enable response compression
    mime-types: application/json,text/plain,text/html
  http2:
    enabled: true               # Enable HTTP/2
```

#### WebClient Configuration (`config/common/webclient.yml`)

```yaml
webclient:
  connect-timeout: 10000        # Connection timeout (ms)
  read-timeout: 60000           # Read timeout (ms)
  write-timeout: 60000          # Write timeout (ms)
  max-in-memory-size: 10MB      # Max in-memory buffer size
  pool:
    max-connections: 500        # Maximum connections
    acquire-timeout: 10000      # Acquire timeout (ms)
```

#### Logging Configuration (`config/common/logging.yml`)

```yaml
logging:
  level:
    root: INFO
    org.unreal.modelrouter: DEBUG
  pattern:
    console: "%d{yyyy-MM-dd HH:mm:ss} [%thread] %-5level %logger{36} - %msg%n"
  file:
    name: logs/jairouter.log
    max-size: 10MB
    max-history: 30
```

---

### Router Module

#### Adapter Configuration (`config/router/adapter.yml`)

```yaml
model:
  adapter: "ollama"                       # Default adapter type
```

#### Load Balancer Configuration (`config/router/loadbalancer.yml`)

```yaml
model:
  load-balance:
    type: "random"                        # random, round-robin, least-connections, ip-hash
```

#### Rate Limiting Configuration (`config/router/ratelimit.yml`)

```yaml
model:
  rate-limit:
    enabled: true
    algorithm: "token-bucket"             # Supported: token-bucket, sliding-window
```

#### Circuit Breaker Configuration (`config/router/circuitbreaker.yml`)

```yaml
model:
  circuit-breaker:
    enabled: true
    failureThreshold: 5                   # Failures to trigger open
    successThreshold: 3                   # Successes to close
    timeout: 60000                        # Open state timeout (ms)
```

---

### Auth Module

#### JWT Configuration (`config/auth/jwt.yml`)

```yaml
jairouter:
  security:
    jwt:
      enabled: false                    # Enable JWT authentication
      jwt-header: "X-Jairouter-Token"     # Custom JWT header
      secret: "${JWT_SECRET:}"          # JWT secret (use env var)
      algorithm: "HS256"                # Signing algorithm
      expiration-minutes: 60            # Access token expiration
      refresh-expiration-days: 1        # window (days) after expiry during which refresh is allowed
      issuer: "jairouter"               # Token issuer
      blacklist-enabled: true           # Enable token blacklist
```

#### API Key Configuration (`config/auth/api-key.yml`)

```yaml
jairouter:
  security:
    api-key:
      enabled: true                     # Enable API key authentication
      header-name: "X-API-Key"          # API key header name
      hash-algorithm: "SHA-256"         # Key hashing algorithm
```

#### Audit Configuration (`config/auth/audit.yml`)

```yaml
jairouter:
  security:
    audit:
      enabled: true                     # Enable audit logging
      log-level: "INFO"                 # Log level
      retention-days: 90                # Default retention days
```

#### Data Sanitization Configuration (`config/auth/sanitization.yml`)

```yaml
# config/auth/sanitization.yml (excerpt; the file is authoritative)
jairouter:
  security:
    sanitization:
      response:
        enabled: false                # response sanitization switch (prod/staging enable it explicitly)
        sensitive-words:              # word-boundary matches
          - "password"
          - "account"
          - "secret"
          - "token"
        masking-char: "*"
        scope:
          mode: exclude               # exclude / include
          patterns: []
```

---

### Monitor Module

#### Slow Query Alerts (`config/monitor/slow-query-alerts.yml`)

```yaml
jairouter:
  monitoring:
    slow-query-alert:
      enabled: true
      global:
        enabled: true
        min-interval-ms: 300000         # Alert cooldown
```

#### Error Tracking (`config/monitor/error-tracking.yml`)

```yaml
jairouter:
  monitoring:
    error-tracking:
      enabled: false                    # Disabled by default
      aggregation-window-minutes: 5     # Aggregation window
      sanitization:
        enabled: true
```

---

### Tracing Module

#### Tracing Configuration (`config/tracing/tracing-base.yml`)

```yaml
jairouter:
  tracing:
    enabled: false
    service-name: "jairouter"
    sampling:
      strategy: ratio                 # ratio / rule / adaptive
      ratio: 0.1                      # 10% sampling by default
    open-telemetry:
      enabled: true
```

---

### Persistence Module

#### State Persistence (`config/persistence/state-persistence-base.yml`)

```yaml
jairouter:
  persistence:
    redis:
      enabled: false                  # Tier 1: enable for shared state across replicas
    file:
      enabled: true                   # Tier 3: last-resort file storage
      path: ./data/state              # File storage path
    recovery:
      enabled: true                   # Startup recovery and recovery APIs
```

The Tier 2 H2 layer is always enabled through `StoreManager`. See
[State Persistence Configuration](state-persistence.md) for the effective keys and runtime semantics.

---

## Environment-Specific Configuration

### Development (`application-dev.yml`)

```yaml
spring:
  config:
    activate:
      on-profile: dev

logging:
  level:
    root: DEBUG

jairouter:
  security:
    jwt:
      enabled: false                    # Disable JWT in dev
  monitoring:
    enabled: false                      # Disable monitoring in dev
```

### Production (`application-prod.yml`)

```yaml
spring:
  config:
    activate:
      on-profile: prod

logging:
  level:
    root: INFO

jairouter:
  security:
    jwt:
      enabled: true
      secret: "${JWT_SECRET}"           # Must be set via env var
  monitoring:
    enabled: true
```

---

## External Configuration (Docker)

Mount external configuration files to override defaults:

```bash
docker run -d \
  --name jairouter \
  -p 8080:8080 \
  -v /path/to/config:/app/config \
  -e JWT_SECRET="your-secret-key" \
  sodlinken/jairouter:latest
```

### External Configuration Structure

```
/app/config/
├── application.yml      # Override main config
├── auth/
│   └── jwt.yml          # Override JWT config
└── router/
    └── services.yml     # Override service instances
```

---

## Configuration Best Practices

1. **Use environment variables** for sensitive values (secrets, passwords)
2. **Use external configuration** for Docker deployments
3. **Use profile-specific configuration** for different environments
4. **Keep module configurations** focused and independent
5. **Document custom configurations** in your deployment guide

---

## Troubleshooting

### Configuration Not Taking Effect

1. Check configuration file paths
2. Confirm environment configuration files are loaded
3. Verify configuration priority order
4. Check for syntax errors

### Configuration Conflicts

1. Understand configuration priority rules
2. Check for duplicate configuration items
3. Confirm environment variables don't override expected values
4. Use `--debug` flag to view configuration loading process

---

*Last updated: 2026-05-21*
