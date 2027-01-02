# Application Configuration

<!-- 版本信息 -->
> **Doc Version**: 2.0.0
> **Last Updated**: 2026-05-21
> **Git Commit**: 61384b4a
> **Author**: Lincoln
<!-- /版本信息 -->

This document details the basic application configuration of JAiRouter, including server configuration, WebClient configuration, monitoring configuration, and more.

## Configuration File Locations

| Location | Description |
|----------|-------------|
| `src/main/resources/application.yml` | Main configuration file |
| `src/main/resources/config/{module}/*.yml` | Module configuration files |
| `/app/config/*.yml` | External configuration (Docker deployment) |
| `application-{profile}.yml` | Environment-specific configuration |

## Modular Configuration Structure (v2.8.x)

JAiRouter adopts a **modular configuration management** approach, splitting complex configurations into multiple independent configuration files by function and service module.

### Configuration Module Overview

```
config/
├── common/              # Common infrastructure
│   ├── server.yml       # Server configuration
│   ├── webclient.yml    # WebClient configuration
│   ├── cluster.yml      # Multi-replica (cluster) configuration
│   ├── scheduling.yml   # Scheduled task configuration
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
│   ├── pools.yml        # Resource pool configuration
│   ├── rules.yml        # Routing rule configuration
│   ├── guard.yml        # Streaming guard rules
│   ├── pricing.yml      # Model prices (cost attribution)
│   ├── tags-header.yml  # Caller tag-header admission (persisted values)
│   └── services.yml     # Service instance configuration
├── auth/                # Authentication service
│   ├── jwt.yml          # JWT authentication configuration
│   ├── api-key.yml      # API key configuration
│   ├── audit.yml        # Audit configuration
│   ├── sanitization.yml # Data sanitization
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
    ├── persistence-base.yml
    └── pii-reversible.yml
```

### Configuration Import

The main `application.yml` imports all module configurations:

```yaml
spring:
  config:
    import:
      # External configuration (highest priority)
      - optional:file:/app/config/application.yml
      - optional:file:/app/config/auth/jwt.yml
      - optional:file:/app/config/router/services.yml

      # common module
      - classpath:config/common/server.yml
      - classpath:config/common/webclient.yml
      - classpath:config/common/logging.yml

      # config-service module
      - classpath:config/config-service/core.yml

      # router module
      - classpath:config/router/adapter.yml
      - classpath:config/router/loadbalancer.yml
      - classpath:config/router/ratelimit.yml
- classpath:config/router/health-check.yml
      - classpath:config/router/circuitbreaker.yml
      - classpath:config/router/fallback.yml
      - classpath:config/router/pricing.yml
      - classpath:config/router/tags-header.yml
      - classpath:config/router/services.yml

      # auth module
      - classpath:config/auth/jwt.yml
      - classpath:config/auth/api-key.yml
      - classpath:config/auth/audit.yml
      - classpath:config/auth/sanitization.yml
      - classpath:config/auth/login-guard.yml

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
```

### Cost Prices (cost.pricing)

When usage is persisted, the cost is computed from the price that was in effect at the time of
the call and stored in the `cost_amount` and `cost_currency` columns of `token_usage`. Prices come
from `jairouter.cost.pricing.models` in `config/router/pricing.yml` and are imported into the
`model_pricing` table on startup.

```yaml
jairouter:
  cost:
    pricing:
      models:
        - provider: openai
          model-name: gpt-4o
          input-per-million: 2.50
          output-per-million: 10.00
          currency: USD
          effective-from: 2026-01-01T00:00:00
```

- Prices are **per million tokens**, matching vendor price lists; `currency` is an ISO 4217 code.
- The unique key is `provider + model-name + effective-from`: importing the same key again only
  overwrites the prices, it does not add a row.
- **Price changes are not backdated**: supply a new `effective-from` when changing prices, so
  historical usage keeps its old price. Changing only the price silently rewrites that baseline row.
- With nothing configured the table is empty, every usage cost is `NULL` (unknown) and the
  `byCostCurrency` list of the statistics endpoint is empty too - that is the expected "cost not
  enabled" state, not a fault.
- A failed import only logs a warning and never blocks startup: missing cost data is an analytics
  gap that must not keep the gateway from starting.

### Configuration Priority

Configuration loading follows this priority order (higher priority overrides lower priority):

1. Command-line arguments (highest priority)
2. Environment variables
3. External configuration files (`/app/config/`)
4. Environment-specific configuration files (`application-{profile}.yml`)
5. Module configuration files (`config/{module}/*.yml`)
6. Base configuration modules (lowest priority)

---

## Server Configuration

### File: `config/common/server.yml`

```yaml
server:
  port: 8080                    # Service port
  compression:
    enabled: true               # Enable response compression
    mime-types: application/json,text/plain,text/html
  http2:
    enabled: true               # Enable HTTP/2
```

### Advanced Server Configuration

```yaml
server:
  netty:
    connection-timeout: 45s     # Netty connection timeout
    h2c-max-content-length: 0   # H2C maximum content length
```

### Upload Size Limit

Audio transcription and image editing read the uploaded content into memory before forwarding it upstream, so a global limit applies (#862): requests above it are rejected with `413`, and the error body reports the file name, actual size and the limit.

```yaml
jairouter:
  multipart:
    max-file-size-bytes: 26214400   # default 25 MiB, shared by audio and images
```

Size the limit with concurrency in mind: limit x concurrent uploads is the worst-case heap footprint. If larger files are genuinely required, prefer a "spool to a temp file, stream upstream" implementation over raising the limit.

---

## WebClient Configuration

### File: `config/common/webclient.yml`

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

---

## Logging Configuration

### File: `config/common/logging.yml`

```yaml
logging:
  level:
    root: INFO
    org.unreal.modelrouter: DEBUG
    org.springframework.web: INFO
  pattern:
    console: "%d{yyyy-MM-dd HH:mm:ss} [%thread] %-5level %logger{36} - %msg%n"
  file:
    name: logs/jairouter.log
    max-size: 10MB
    max-history: 30
```

---

## Authentication Configuration

### JWT Configuration

#### File: `config/auth/jwt.yml`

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

### API Key Configuration

#### File: `config/auth/api-key.yml`

```yaml
jairouter:
  security:
    api-key:
      enabled: true                     # Enable API key authentication
      header-name: "X-API-Key"          # API key header name
      hash-algorithm: "SHA-256"         # Key hashing algorithm
```

---

## Router Configuration

### Adapter Configuration

#### File: `config/router/adapter.yml`

```yaml
model:
  adapter: "ollama"                       # Default adapter type
```

### Load Balancer Configuration

#### File: `config/router/loadbalancer.yml`

```yaml
model:
  load-balance:
    type: "random"                        # Default: random, round-robin, least-connections, ip-hash
```

### Rate Limiting Configuration

#### File: `config/router/ratelimit.yml`

```yaml
model:
  rate-limit:
    enabled: true
    algorithm: "token-bucket"             # Supported: token-bucket, sliding-window
```

### Circuit Breaker Configuration

#### File: `config/router/circuitbreaker.yml`

```yaml
model:
  circuit-breaker:
    enabled: true
    failureThreshold: 5                   # Failures to trigger open
    successThreshold: 3                   # Successes to close
    timeout: 60000                        # Open state timeout (ms)
```

---

## Monitoring Configuration

### File: `config/base/monitoring-base.yml`

```yaml
# config/base/monitoring-base.yml (excerpt; the file is authoritative)
monitoring:
  enabled: true                       # master switch

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
  endpoint:
    health:
      probes:
        enabled: true                 # Kubernetes liveness/readiness probe groups
```

---

## Tracing Configuration

### File: `config/tracing/tracing-base.yml`

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "gateway"
    sampling:
      strategy: ratio                 # ratio / rule / adaptive
      ratio: 0.1                      # 10% by default since v2.7.9 (was 1.0)
    open-telemetry:
      enabled: true
```

---

## Persistence Configuration

### File: `config/persistence/state-persistence-base.yml`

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

## Encryption Key for Security Configuration Backups

Security configuration backups (`SecurityConfigurationBackupService`) are encrypted with AES-256-GCM
before being stored. The key comes from `jairouter.security.encryption.key` (Base64, 32 bytes):

```yaml
jairouter:
  security:
    encryption:
      key: "${JAIR_SECURITY_ENCRYPTION_KEY:}"   # inject from the environment
```

- **When unset**: a per-process temporary key is generated; startup logs a warning that encrypted data
  written during this run cannot be decrypted after a restart, and only the key fingerprint is logged
  (never the key itself). After a restart, old backups can no longer be decrypted (#880).
- **When set**: decryption works across restarts and replicas. Generate it with `openssl rand -base64 32`.

---

## Environment-Specific Configuration

### Development (`application-dev.yml`)

```yaml
spring:
  config:
    activate:
      on-profile: dev

jairouter:
  security:
    jwt:
      enabled: false                    # Disable JWT in dev
  monitoring:
    enabled: false                      # Disable monitoring in dev

logging:
  level:
    root: DEBUG
```

### Production (`application-prod.yml`)

```yaml
spring:
  config:
    activate:
      on-profile: prod

jairouter:
  security:
    jwt:
      enabled: true
      secret: "${JWT_SECRET}"           # Must be set via env var
  monitoring:
    enabled: true

logging:
  level:
    root: INFO
```

---

## External Configuration (Docker)

When deploying with Docker, you can mount external configuration files:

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

## Environment Variables

| Variable | Description | Default |
|----------|-------------|---------|
| `JWT_SECRET` | JWT signing secret | (required in prod) |
| `INITIAL_ADMIN_PASSWORD` | Initial admin password | (required in prod) |
| `REDIS_HOST` | Redis host | localhost |
| `REDIS_PORT` | Redis port | 6379 |
| `REDIS_PASSWORD` | Redis password | (empty) |
| `SERVER_PORT` | Server port | 8080 |

---

## Configuration Best Practices

1. **Use environment variables** for sensitive values (secrets, passwords)
2. **Use external configuration** for Docker deployments
3. **Use profile-specific configuration** for different environments
4. **Keep module configurations** focused and independent
5. **Document custom configurations** in your deployment guide

---

*Last updated: 2026-05-21*
