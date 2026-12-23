# Rate Limiting Configuration

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->

JAiRouter provides multiple rate limiting algorithms, supporting global, service-level, and instance-level rate limiting configurations, as well as independent rate limiting based on client IP. This document details the configuration and usage of various rate limiting strategies.

## Modular Configuration Overview

Starting from v1.0.0, JAiRouter adopts a modular configuration structure with rate limiting related configurations moved to separate configuration files:

- Main configuration file: `application.yml`
- Global rate-limiting policy: `config/base/model-services-base.yml`
- Service-level / instance-level rate-limit settings: `config/router/services.yml` (since v3.5.3 `model.services` is defined exactly once, in `config/router/services.yml`, see #643)

Global policy lives in `config/base/model-services-base.yml`; each service keeps its rate-limit block and its `instances` list together in `config/router/services.yml`.

## Rate Limiting Overview

### Supported Algorithms

| Algorithm | Characteristics | Use Cases | Burst Handling |
|-----------|-----------------|-----------|----------------|
| **Token Bucket** | Allows burst traffic | Steady traffic + occasional bursts | Excellent |
| **Leaky Bucket** | Smooths output traffic | Requires steady output | Moderate |
| **Sliding Window** | Precise time window control | Precise traffic control | Moderate |
| **Warm Up** | Cold start protection | Service startup scenarios | Gradual |

### Rate Limiting Hierarchy

```mermaid
graph TB
    A[Global Rate Limiting Configuration] --> B[Service-Level Rate Limiting Configuration]
    B --> C[Instance-Level Rate Limiting Configuration]
    
    A --> D[Default Algorithm and Parameters]
    B --> E[Service-Specific Rate Limiting]
    C --> F[Instance-Independent Rate Limiting]
    
    G[Client IP Rate Limiting] --> B
    G --> C
    
    style A fill:#e1f5fe
    style B fill:#f3e5f5
    style C fill:#e8f5e8
    style G fill:#fff3e0
```

> **Layer order (v2.8.8)**: Requests pass through **service-level → instance-level** checks (global / client-IP limits apply when enabled). Exceeding the service limit returns `429 Too Many Requests`; exceeding an instance limit skips to the next instance, and `503` is returned only when all instances are limited. The rule engine's **RATE_LIMIT** action additionally provides per-rule-ID limiting (see [routing-rules.md](./routing-rules.md)).
>
> **Back-off hint (since v3.5.2, #624)**: service-level `429` and all-instances-limited `503` now both carry `Retry-After: 1` (seconds). Those two layers are decided by the limiter and do not expose remaining capacity, so **only the back-off hint is added** — no `X-RateLimit-*` (the quota layer keeps `X-Quota-*`, the end-user layer uses `X-RateLimit-*`; the three prefixes are deliberately distinct).

### The service-level bucket is shared (global) (#824)

The service-level limiter keys its bucket by **service type**: `rate-limit.capacity` / `rate` is the **global** ceiling for that service, so every client and every model under it shares one token bucket. With the default `client-ip-enable: false`, once one client saturates the bucket every other caller also receives `429` (with `Retry-After: 1`).

- **Fair share per caller**: set `rate-limit.client-ip-enable: true` for that service (one bucket per caller), or — in cluster deployments behind no proxy — point `rate-limit.key-dimension` at API key / tenant (see [Client IP Rate Limiting](#client-ip-rate-limiting)).
- **Startup visibility**: if any service has service-level limiting enabled without the client dimension, the startup log prints one `WARN` naming them, so "global protection" is not mistaken for "a quota per caller".

### Concurrency ceiling: one caller cannot monopolize the outbound pool (#1246)

A per-minute quota caps *how many* requests you send; it does not cap *how many are in flight*. A single
caller can open hundreds of long-lived streaming requests at a very low target QPS and exhaust the
platform-wide outbound connection pool (`jairouter.webclient.max-connections`, default `500`). Other
tenants then wait in the pool queue past `pending-acquire-timeout` and see widespread `504` / `502`.

This version caps the number of in-flight requests per **caller** (API Key ID or `jwt:<username>`):

```yaml
# In-flight requests allowed per caller; <= 0 disables the cap
jairouter.ratelimit.max-concurrent-per-key: 100
```

These keys are not part of the service-level `model.ratelimit.*` group managed through
`/api/config/ratelimit/**`: the former bounds how many requests are in flight at once, the latter bounds
how many requests a service may receive per minute.

- **Over the cap returns `429`** with a body such as
  `Too many concurrent requests for this caller: at most 100 may be in flight at once`, plus
  `Retry-After: 1`. It shares the `429` status with the per-minute quota; the difference is that it keeps
  rejecting until an in-flight request finishes.
- **The slot is returned when the response terminates** — normal stream completion, upstream error, or
  the client disconnecting. The last one is the easiest to forget and is exactly how a hung streaming
  request holds a pool connection.
- **Observability**: each rejection logs one `WARN` per caller (at most one per 60 seconds) naming the
  caller, the current in-flight count, the ceiling, and how to raise it or disable it with `0`.

- **Counting scope** (`jairouter.ratelimit.concurrent-scope`, default `local`): by default each replica keeps
  its own count, which protects that replica's outbound pool; with several replicas the cluster-wide
  concurrency can reach "replicas × ceiling". Set it to `cluster` to count in Redis instead, so the whole
  cluster shares one ceiling:

  ```yaml
  jairouter.ratelimit.concurrent-scope: cluster   # local (default) | cluster
  jairouter.ratelimit.concurrent-key-ttl-seconds: 700
  jairouter.security.cache.redis.enabled: true    # prerequisite for cluster mode
  ```

- **Global ceiling** (`jairouter.ratelimit.max-concurrent-streams`, default `200`): a per-caller cap cannot
  stop "many tenants each behaving, together filling the pool". This is the last gate for every in-flight
  request on this replica; when no slot is free the request gets a `429` (same status as the per-caller cap).
  `<= 0` disables it:

  ```yaml
  jairouter.ratelimit.max-concurrent-streams: 200   # total in-flight requests per replica
  ```

  `cluster` needs Redis: when the container has no `ReactiveRedisTemplate` (that is,
  `jairouter.security.cache.redis.enabled` is off) startup logs an `ERROR` and falls back to local counting;
  a Redis outage at runtime degrades the same way with a `WARN`. Slot keys expire after 700 seconds so a
  crashed replica cannot leak a slot forever. The Redis acquire has an explicit wait limit (reusing
  `jairouter.ratelimit.distributed.timeout-ms`, default 50 ms; non-positive values fall back to 50 ms):
  a timeout takes the same fallback path as an error and logs a `WARN`, instead of waiting out
  `spring.data.redis.timeout` (default 5 seconds).

> Choosing a value: `100` is the compromise between "far below pool capacity" and "does not block normal
> batch traffic". If you raise `jairouter.webclient.max-connections`, re-evaluate this together with it —
> the pool is shared platform-wide, so ceiling × caller count should not exceed pool capacity by much,
> otherwise the limiter just moves the queue elsewhere.

## Service-Level Dynamic Rate Limiting Configuration (v2.8.8)

Service-level limits can be configured **dynamically and hot-applied** from the Web console (no restart):

- **API**: `PUT /api/services/{serviceType}/ratelimit` (persists + applies immediately), `GET /api/services/{serviceType}/ratelimit` (reads current config)
- **Config format (canonical)**:

```json
{
  "enabled": true,
  "algorithm": "token-bucket",
  "capacity": 100,
  "rate": 10,
  "scope": "service",
  "key": ""
}
```

- `enabled=false` removes the service limiter; when enabled, `capacity`/`rate` must be > 0 or `400` is returned
- Config is persisted to the config store (`model-router-config`) and **re-applied automatically on restart** (loaded from the merged config at boot); services without a YAML rate-limit config are untouched
- The service management edit dialog is wired to this endpoint (saving the rate-limit form hot-applies it)

## Global Rate Limiting Configuration

`model.rate-limit` is the fallback rate-limiting layer outside L1 and L2. **In local mode it creates buckets by the configured `scope`**: with the default `scope: service`, each service type (`chat`, `embedding`, and so on) has its own capacity and refill rate instead of sharing one total. `scope: model` buckets by service type and model, `scope: client-ip` by client IP, and `scope: instance` by service type and instance. The hot-update API accepts only these four values (not `global`). When distributed rate limiting is enabled, replicas share one Redis key and the local scope bucketing above no longer applies.

### Basic Configuration

Configure global rate limiting in the `config/router/services.yml` file:

```yaml
# config/router/services.yml
model:
  # Global rate-limiting layer (local mode buckets by scope)
  rate-limit:
    enabled: true
    algorithm: "token-bucket"
    capacity: 1000
    rate: 100
    scope: "service"
    client-ip-enable: true  # Enable client IP rate limiting

  services:
    # Chat service configuration
    chat:
      load-balance:
        type: least-connections
      adapter: gpustack # Use GPUStack adapter
      # Service-level rate limiting configuration
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 100
        rate: 10
        scope: "service"
        client-ip-enable: true
```

### Advanced Configuration

```yaml
model:
  rate-limit:
    enabled: true
    algorithm: "token-bucket"
    capacity: 1000
    rate: 100
    scope: "service"
    client-ip-enable: true  # Enable client IP rate limiting
```

## Detailed Rate Limiting Algorithms

### 1. Token Bucket Algorithm

#### Algorithm Principle

The token bucket algorithm maintains a fixed-capacity bucket and adds tokens at a fixed rate. Requests consume tokens when they arrive, and are rejected if no tokens are available.

```mermaid
graph LR
    A[Token Generator] -->|Fixed Rate| B[Token Bucket]
    C[Request] --> D{Tokens in Bucket?}
    D -->|Yes| E[Consume Token, Allow Request]
    D -->|No| F[Reject Request]
    B --> D
```

#### Configuration Example

Configure the token bucket algorithm in the `config/router/services.yml` file:

```yaml
model:
  services:
    chat:
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 100            # Bucket capacity (maximum tokens)
        rate: 10                # Token refill rate (per second)
        scope: "service"        # Rate limiting scope
        client-ip-enable: true  # Enable client IP rate limiting
```

#### JSON Configuration

JAiRouter also supports updating rate limiting configurations via the dynamic configuration API:

```json
{
  "services": {
    "chat": {
      "rateLimit": {
        "algorithm": "token-bucket",
        "capacity": 100,
        "rate": 10,
        "clientIpEnable": true
      }
    }
  }
}
```

#### Parameter Description

| Parameter | Type | Description | Default Value |
|-----------|------|-------------|---------------|
| `capacity` | Integer | Bucket capacity, maximum number of tokens | 100 |
| `rate` | Integer | Token refill rate (per second) | 10 |
| `clientIpEnable` | Boolean | Whether to enable client IP rate limiting | false |

#### Use Cases

- **Steady Traffic + Occasional Bursts**: Daily traffic is steady with occasional burst requests
- **API Gateway**: Need to allow short-term bursts but control long-term average rate
- **User Request Limiting**: Allow users to send multiple requests in a short time

#### Configuration Recommendations

```yaml
# High concurrency scenario
rate-limit:
  algorithm: "token-bucket"
  capacity: 1000              # Large capacity to support bursts
  rate: 100                  # Moderate refill rate

# Backend protection scenario
rate-limit:
  algorithm: "token-bucket"
  capacity: 50               # Small capacity to limit bursts
  rate: 5                    # Low rate to protect backend
```

### 2. Leaky Bucket Algorithm

#### Algorithm Principle

The leaky bucket algorithm maintains a fixed-capacity bucket. Requests enter the bucket to queue, and are processed at a fixed rate from the bottom of the bucket.

```mermaid
graph TB
    A[Request Inflow] --> B{Is Bucket Full?}
    B -->|No| C[Request Enters Bucket]
    B -->|Yes| D[Reject Request]
    C --> E[Queue in Bucket]
    E -->|Fixed Rate| F[Process Request]
```

#### Configuration Example

Configure the leaky bucket algorithm in the `config/router/services.yml` file:

```yaml
model:
  services:
    embedding:
      rate-limit:
        enabled: true
        algorithm: "leaky-bucket"
        capacity: 50            # Bucket capacity
        rate: 5                # Leak rate (per second)
        scope: "service"
        client-ip-enable: true
```

#### JSON Configuration

JAiRouter also supports updating rate limiting configurations via the dynamic configuration API:

```json
{
  "services": {
    "embedding": {
      "rateLimit": {
        "algorithm": "leaky-bucket",
        "capacity": 50,
        "rate": 5,
        "clientIpEnable": true
      }
    }
  }
}
```

#### Parameter Description

| Parameter | Type | Description | Default Value |
|-----------|------|-------------|---------------|
| `capacity` | Integer | Bucket capacity, maximum queued requests | 50 |
| `rate` | Integer | Leak rate (per second) | 5 |

#### Use Cases

- **Steady Output Required**: Backend needs to receive requests at a steady rate
- **Message Queue**: Need to control message processing rate
- **Database Protection**: Protect database from burst traffic impact

### 3. Sliding Window Algorithm

#### Algorithm Principle

The sliding window algorithm counts requests within a fixed time window and rejects requests when the threshold is exceeded.

```mermaid
graph LR
    A[Time Window] --> B[Count Requests]
    C[New Request] --> D{Requests in Window < Threshold?}
    D -->|Yes| E[Allow Request]
    D -->|No| F[Reject Request]
    B --> D
```

#### Configuration Example

Configure the sliding window algorithm in the `config/router/services.yml` file:

```yaml
model:
  services:
    tts:
      rate-limit:
        enabled: true
        algorithm: "sliding-window"
        capacity: 100          # Bucket capacity
        rate: 100              # Maximum requests per 1-second window
        scope: "service"
        client-ip-enable: true
```

#### JSON Configuration

JAiRouter also supports updating rate limiting configurations via the dynamic configuration API:

```json
{
  "services": {
    "tts": {
      "rateLimit": {
        "algorithm": "sliding-window",
        "capacity": 100,
        "rate": 100,
        "clientIpEnable": true
      }
    }
  }
}
```

#### Parameter Description

| Parameter | Type | Description | Default Value |
|-----------|------|-------------|---------------|
| `capacity` | Integer | Bucket capacity | 100 |
| `rate` | Integer | Maximum requests per 1-second window | 10 |

> **Note**: The sliding window uses a fixed 1-second window. `rate` controls the maximum number of requests allowed within that window.

#### Use Cases

- **Precise Traffic Control**: Need precise control of requests within time window
- **API Quota Management**: Allocate API call quotas by time period
- **Interface Protection**: Prevent large number of duplicate requests in short time

### 4. Warm Up Algorithm

#### Algorithm Principle

The warm-up algorithm gradually increases the allowed request rate during service startup to avoid performance issues during cold start.

```mermaid
graph LR
    A[Service Startup] --> B[Low Rate]
    B --> C[Gradually Increase]
    C --> D[Reach Target Rate]
    
    E[Warm-up Time] --> F[Current Allowed Rate]
    F --> G[= Target Rate * (Current Time / Warm-up Time)]
```

#### Configuration Example

Configure the warm-up algorithm in the `config/router/services.yml` file:

```yaml
model:
  services:
    chat:
      rate-limit:
        enabled: true
        algorithm: "warm-up"
        capacity: 100           # Final capacity
        rate: 10               # Final rate
        warm-up-period: 300    # Warm-up time (seconds)
        scope: "service"
```

#### JSON Configuration

JAiRouter also supports updating rate limiting configurations via the dynamic configuration API:

```json
{
  "services": {
    "chat": {
      "rateLimit": {
        "algorithm": "warm-up",
        "capacity": 100,
        "rate": 10,
        "warmUpPeriod": 300,
        "clientIpEnable": true
      }
    }
  }
}
```

#### Parameter Description

| Parameter | Type | Description | Default Value |
|-----------|------|-------------|---------------|
| `capacity` | Integer | Final capacity | 100 |
| `rate` | Integer | Final rate (per second) | 10 |
| `warmUpPeriod` | Integer | Warm-up time (seconds) | 600 |

#### Use Cases

- **Service Cold Start**: Service needs warm-up when starting
- **Cache Warm-up**: Time needed to build cache
- **Connection Pool Warm-up**: Database connection pool needs time to establish

## Client IP Rate Limiting

### Basic Configuration

Enable client IP rate limiting via `client-ip-enable` in `config/base/model-services-base.yml`:

```yaml
model:
  rate-limit:
    enabled: true
    algorithm: "token-bucket"
    capacity: 1000
    rate: 100
    scope: "service"
    client-ip-enable: true      # opt-in; bundled configurations default to false
```

> **Implementation status (wired since v3.5.2, #623)**: `client-ip-enable` / `key-dimension` used to be
> "configurable, echoed back, but never called from the request path"; the client-dimension limiter is now
> invoked by the main path (after authentication, before the service-level pre-deduct and the cache read).
> **Every bundled configuration sets it to `false`** — behind a cluster without an L7 proxy all clients share
> one egress IP, so counting per IP merges them into a single bucket; such deployments should use
> `key-dimension: api-key` instead. Note that the `tenant` dimension currently equals `api-key` (there is no
> tenant identity yet), see the [roadmap](../reference/roadmap.md).
> To limit downstream users that share one API key, keep using "End-User Rate Limiting" below (counted per
> (API key × end user)).

### Service-Level IP Rate Limiting

```yaml
model:
  services:
    chat:
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 1000          # Service-level total capacity
        rate: 100              # Service-level total rate
        client-ip-enable: true  # Enable IP rate limiting
```

### Instance-Level IP Rate Limiting

```yaml
model:
  services:
    chat:
      instances:
        - name: "model-1"
          base-url: "http://server-1:8080"
          rate-limit:
            enabled: true
            algorithm: "token-bucket"
            capacity: 100
            rate: 10
            scope: "instance"
            client-ip-enable: true
```

### IP Rate Limiting Monitoring

```bash
# View rate limiter status (includes per-IP limiters)
curl "http://localhost:8080/api/rate-limiter/status"

# View rate limiter metrics (remaining capacity, usage ratio)
curl "http://localhost:8080/api/rate-limiter/metrics"
```

## End-User Rate Limiting (v3.5.2, disabled by default)

For the case where one API key is shared by many end users: counts per `(API key, end user)` so that each
user gets an independent per-minute quota. Disabled by default; it is an **availability guard, not a
security boundary** (see the end of this section).

### Identity resolution order

1. the `X-End-User-Id` request header (honoured when `header-enabled: true`, which is the default);
2. the `user` field in the request body (Chat Completions, Embeddings, image generation, image edit);
3. `metadata.user_id` on Anthropic Messages.

The value is normalized first: only `[A-Za-z0-9._:@/-]`, at most 64 characters; anything else is replaced
by the first 16 hex characters of its SHA-256. **The raw value never enters a Redis key, a log line or an
error response.**

### Configuration

Add the block below under `jairouter:` in `config/router/ratelimit.yml` (full prefix
`jairouter.ratelimit.end-user`):

```yaml
ratelimit:
  end-user:
    enabled: true                # master switch, default false
    requests-per-minute: 60      # per (API key x end user), per minute
    header-enabled: true         # honour X-End-User-Id
    missing-identity: skip       # skip = pass through uncounted; reject = 429
    local-cache-size: 50000      # bounded local counter entries
    fingerprint-length: 16       # digest length used for rejected identities
```

### Where it runs and how a rejection looks

The check runs after authentication and **before** the service-level pre-acquire and the response-cache
read, so a cache hit cannot bypass it. Over-limit requests get `429` with `Retry-After` (time until the next
full minute), `X-RateLimit-Limit`, `X-RateLimit-Remaining` and `X-RateLimit-Reset`.

### Multiple replicas

Each replica counts on its own by default, so the effective allowance is roughly the configured value times
the replica count. Set `jairouter.ratelimit.distributed.enabled=true` to count in Redis with an atomic
single-script check — see [Multi-replica deployment](../deployment/multi-replica.md).

### Client IP limiter cache (#1267)

When counting per client IP, every IP ever seen gets a limiter created in-process. Both the cache capacity and the idle expiry are configurable; the defaults are `10000` entries and a `30` minute idle timeout:

```yaml
jairouter.ratelimit.client-ip-cache:
  max-size: 10000        # how many per-IP limiters to keep; least-recently-used are evicted first
  expire-minutes: 30     # drop an IP after it has been idle this long
```

Both values are wired when the replica starts, so changing them needs a restart. Eviction does not relax throttling: the next request from that IP simply builds a fresh full bucket. Setting `max-size` far below the real client population means throttling only covers the most recently seen IPs, which is not recommended.

### Boundaries and non-goals

- **Not a security boundary**: `X-End-User-Id` is self-reported, so the holder of an API key can switch
  identifiers to bypass the quota. Real per-user isolation still requires one key per user.
- **Who is exempt**: console JWT sessions (Playground and friends) are always skipped, and so are requests
  without an API key.
- **Difference from quotas**: quota limits (`jairouter.quota.*`) meter **volume** (requests / tokens) per
  window and answer with `X-Quota-*`; this layer meters **rate** per minute and answers with `X-RateLimit-*`.
- **No per-key overrides in v1**: there is one global allowance; per-key tuning is deferred until there is a
  real need.

## Per-API-Key per-minute limit (v3.8.6, on by default)

The **global** per-minute ceiling for one API Key, and the only place `rateLimitPerMinute` is evaluated. Before v3.8.6 the same value was judged twice (the in-process sliding window in the auth chain and the quota ledger's minute window), and the two disagreed across replicas; it is now a single path.

### Configuration

```yaml
ratelimit:
  api-key:
    enabled: true                # master switch, defaults to true
    local-cache-size: 50000      # local counter bound without Redis (requires restart)
```

### Where it runs and what a rejection looks like

It runs **after authentication and before the end-user limit** (whole-key ceiling first, then per-user ceiling), earlier than the service-level reservation and the response-cache read — cache hits are rate limited too. Exceeding it returns `429` with error code `RATE_LIMITED_API_KEY` plus `Retry-After` (until the next whole minute), `X-RateLimit-Limit`, `X-RateLimit-Remaining` and `X-RateLimit-Reset`.

### Multiple replicas

With `jairouter.ratelimit.distributed.enabled=true` all replicas share one Redis fixed-minute window and `rateLimitPerMinute` is the **true global ceiling**; without it each replica keeps its own, so the effective allowance is roughly the configured value × replica count. See [multi-replica deployment](../deployment/multi-replica.md).

### Division of labour with the quota ledger

The quota ledger uses **hour / day / month** windows and only counts volume; per-minute rate is **no longer recorded there** (since v3.8.6). Listing `minute` in `jairouter.quota.windows` does not make the ledger judge it.

## Runtime configuration page (v3.8.6)

The console page "Traffic Governance → Rate Limiting → Rate Limit Config" (`/rate-limiters/config`, permission codes `config:ratelimit:read` / `config:ratelimit:write`) reads and updates the switches and thresholds of both layers above without editing files or restarting.

- **Hot-editable**: `api-key.enabled`, `end-user.enabled`, `end-user.requests-per-minute`, `end-user.header-enabled`, `end-user.missing-identity`.
- **Restart required**: `distributed.enabled`, `distributed.timeout-ms`, both `local-cache-size` values and `fingerprint-length` — these are fixed when the bean is wired or the counter is built. The page marks them, and a request carrying any of them is rejected as a whole (`RESTART_REQUIRED`, no partial write).
- The page changes runtime properties only; it does **not** write back to the YAML under `config/`, so a restart reverts to the files. Update the configuration file too if the change should persist.

## Multi-Layer Rate Limiting Configuration

### Layered Rate Limiting Strategy

Configure multi-layer rate limiting in the `config/router/services.yml` file:

```yaml
model:
  # Global rate-limiting layer: fallback; local default scope=service gives each service type its own limit
  rate-limit:
    enabled: true
    algorithm: "token-bucket"
    capacity: 10000
    rate: 1000
    client-ip-enable: true
  
  services:
    chat:
      # Service-level rate limiting: Protect specific service
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 1000
        rate: 100
        client-ip-enable: true
      
      instances:
        - name: "high-perf-model"
          base-url: "http://gpu-server:8080"
          # Instance-level rate limiting: Protect specific instance
          rate-limit:
            enabled: true
            algorithm: "token-bucket"
            capacity: 500
            rate: 50
            scope: "instance"
```

### Rate Limiting Priority

1. **Instance-Level Rate Limiting**: Highest priority, directly protects instances
2. **Service-Level Rate Limiting**: Medium priority, protects service types
3. **Global Rate Limiting**: Lowest priority fallback outside L1 and L2; in local mode it buckets by `scope` (by service type by default; see "Global Rate Limiting Configuration" above)

## Dynamic Rate Limiting Configuration

### Dynamic Adjustment via Configuration Files

JAiRouter also supports updating rate limiting configurations via the dynamic configuration API:

```json
{
  "services": {
    "chat": {
      "rateLimit": {
        "algorithm": "token-bucket",
        "capacity": 200,
        "rate": 20,
        "clientIpEnable": true
      },
      "instances": [
        {
          "name": "model-1",
          "baseUrl": "http://server-1:8080",
          "rateLimit": {
            "algorithm": "token-bucket",
            "capacity": 100,
            "rate": 10
          }
        }
      ]
    }
  }
}
```

### Rate Limiting Parameter Tuning

```bash
# Monitor current rate limiting effectiveness
curl "http://localhost:8080/api/rate-limiter/summary"

# Adjust configuration based on monitoring results
# If rejection rate is too high, increase capacity or rate
# If backend pressure is high, reduce capacity or rate
```

## Rate Limiting Monitoring and Alerting

### Monitoring Metrics

🔑 **Admin credentials are required****: the `/actuator/**` calls below go through the **normal authentication chain** — only
> `/actuator/health` (including the `liveness` / `readiness` sub-paths), `/actuator/info` and
> `/actuator/prometheus` are anonymous (for k8s probes and Prometheus scraping); everything else needs the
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
# Rate limiting events (allowed / denied)
curl "http://localhost:8080/actuator/metrics/jairouter_rate_limit_events_total"

# Remaining capacity per limiter
curl "http://localhost:8080/actuator/metrics/jairouter_rate_limit_remaining"

# Usage ratio per limiter
curl "http://localhost:8080/actuator/metrics/jairouter_rate_limit_usage_ratio"
```

### Prometheus Metrics

```prometheus
# Rate limiting request rate
rate(jairouter_rate_limit_events_total[5m])

# Rate limiting rejection rate
rate(jairouter_rate_limit_events_total{result="denied"}[5m]) / rate(jairouter_rate_limit_events_total[5m])

# Remaining capacity per limiter
jairouter_rate_limit_remaining

# Usage ratio per limiter
jairouter_rate_limit_usage_ratio
```

### Alert Rules

```yaml
# Prometheus alert rules
groups:
  - name: jairouter_ratelimit
    rules:
      - alert: HighRateLimitRejection
        expr: rate(jairouter_rate_limit_events_total{result="denied"}[5m]) / rate(jairouter_rate_limit_events_total[5m]) > 0.1
        for: 2m
        labels:
          severity: warning
        annotations:
          summary: "High rate limiting rejection rate"
          description: "Service {{ $labels.service }} rejection rate exceeds 10%"
```

## Performance Optimization

### 1. Memory Optimization

The client IP rate limiter cache uses Caffeine with automatic cleanup:

- Maximum 10,000 entries
- 30-minute idle expiry (access-based)
- Automatic eviction with statistics tracking

### 2. Algorithm Selection Optimization

```yaml
# High concurrency scenario: Choose the best performing algorithm
model:
  services:
    high-traffic:
      rate-limit:
        algorithm: "token-bucket"  # Best performance
        
# Precise control scenario: Choose the most accurate algorithm
model:
  services:
    precise-control:
      rate-limit:
        algorithm: "sliding-window"  # Highest accuracy
```

## Practical Use Cases

### Case 1: API Gateway Rate Limiting

```yaml
# Multi-layer rate limiting protection
model:
  # Global rate-limiting layer: fallback; local default scope=service gives each service type its own limit
  rate-limit:
    enabled: true
    algorithm: "token-bucket"
    capacity: 10000
    rate: 1000
    client-ip-enable: true
  
  services:
    # Chat service: High frequency usage
    chat:
      rate-limit:
        algorithm: "token-bucket"
        capacity: 5000
        rate: 500
        client-ip-enable: true
    
    # Image generation: Resource intensive
    image-generation:
      rate-limit:
        algorithm: "leaky-bucket"
        capacity: 100
        rate: 10
        client-ip-enable: true
```

### Case 2: Anti-Scraping Protection

```yaml
# Prevent malicious interface scraping
model:
  services:
    sensitive-api:
      rate-limit:
        enabled: true
        algorithm: "sliding-window"
        capacity: 50           # Bucket capacity
        rate: 50               # Maximum 50 requests per second
        client-ip-enable: true
```

### Case 3: Service Warm-up

```yaml
# New service online warm-up
model:
  services:
    new-service:
      rate-limit:
        enabled: true
        algorithm: "warm-up"
        capacity: 1000
        rate: 100
        warm-up-period: 600     # 10-minute warm-up
```

## Troubleshooting

### Common Issues

1. **Rate Limiting Too Strict**
   ```bash
   # Check rejection rate
   curl "http://localhost:8080/api/rate-limiter/summary"
   
   # Solution: Increase capacity or rate
   ```

2. **High Memory Usage**
   ```bash
   # Check limiter count
   curl "http://localhost:8080/api/rate-limiter/status"
   
   # Solution: Adjust cleanup strategy
   ```

3. **Rate Limiting Not Working**
   ```bash
   # Check if configuration is loaded correctly
   curl -H "X-Jairouter-Token: $TOKEN" "http://localhost:8080/api/config/instance/chat"
   
   # Check if rate limiting is enabled
   ```

### Debugging Commands

```bash
# View rate limiting configuration
curl "http://localhost:8080/actuator/configprops" | jq '.model.rate-limit'

# View rate limiting metrics
curl "http://localhost:8080/actuator/metrics" | grep ratelimit

# Test rate limiting effect
for i in {1..20}; do
  curl -w "%{http_code}\n" "http://localhost:8080/v1/chat/completions" \
    -H "Content-Type: application/json" \
    -d '{"model": "test", "messages": [{"role": "user", "content": "test"}]}'
done
```

## Next Steps

After completing rate limiting configuration, you can continue to learn about:

- **[Circuit Breaker Configuration](circuit-breaker.md)** - Configure fault protection mechanisms
- **[Monitoring Guide](../monitoring/index.md)** - Set up rate limiting monitoring and alerts
- **[Troubleshooting](../troubleshooting/index.md)** - Diagnose and resolve rate limiting issues
- **[Performance Tuning](../troubleshooting/performance.md)** - Optimize rate limiting performance
