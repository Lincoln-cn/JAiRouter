# Load Balancing Configuration

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->

JAiRouter provides four load balancing strategies, supporting configuration at global, service, and instance levels. This document details the configuration methods and use cases for various load balancing strategies.

## Modular Configuration Overview

Starting from v1.0.0, JAiRouter adopts a modular configuration structure with load balancing related configurations moved to separate configuration files:

- Main configuration file: `application.yml`
- Global load-balancing policy: `config/base/model-services-base.yml`
- Per-service load balancing and instance lists: `config/router/services.yml` (since v3.5.3 `model.services` is defined exactly once, in `config/router/services.yml`, see #643)

Global policy lives in `config/base/model-services-base.yml`; each service keeps its load-balancing type and its `instances` list together in `config/router/services.yml`.

## Load Balancing Overview

### Supported Strategies

| Strategy | Algorithm | Features | Use Cases |
|----------|-----------|----------|-----------|
| **Random** | Random selection | Simple and efficient, uniform over time | Instances with similar performance |
| **Round Robin** | Round-robin allocation | Ensures each instance is used | Instances with similar performance |
| **Least Connections** | Minimum connections | Automatically balances load | Large differences in request processing time |
| **IP Hash** | Client IP hash | Session persistence | Client stickiness required |
| **Latency** (v2.9.3+) | EWMA latency-aware | Weights instances by historical latency; lower latency = higher probability | Cross-region / mixed hardware, significant latency variance |
| **Cost-aware** (v3.10.0+) | Compares model unit prices | Prefers the cheapest per-million-token instances, then spreads ties by least connections | Multi-provider deployments with visible price gaps, cost-sensitive tenants |

> Candidate instances can first be narrowed by **instance tags** (tag routing, v2.9.7+); the load balancing strategy then picks from the narrowed set. See [Routing Rules Configuration](routing-rules.md).

### Configuration Hierarchy

```mermaid
graph TB
    A[Global Load Balancing Configuration] --> B[Service-Level Load Balancing Configuration]
    B --> C[Instance Weight Configuration]
    
    A --> D[Default Strategy: random]
    B --> E[Service-Specific Strategy]
    C --> F[Instance Weight: 1-10]
    
    style A fill:#e1f5fe
    style B fill:#f3e5f5
    style C fill:#e8f5e8
```

## Global Load Balancing Configuration

### Basic Configuration

Configure global load balancing strategies in the `config/base/model-services-base.yml` file:

```yaml
# config/base/model-services-base.yml
model:
  # Global configuration
  load-balance:
    type: round-robin           # Global default strategy
    hash-algorithm: "md5"       # Hash algorithm for IP Hash strategy

  # Global adapter configuration - used if service doesn't specify adapter
  adapter: gpustack # Supports: normal, gpustack, ollama, vllm, xinference, localai, nvidia, lmstudio, llamacpp, strata

  # Global rate limiting configuration
  rate-limit:
    enabled: true
    algorithm: "token-bucket"
    capacity: 1000
    rate: 100
    scope: "service"
    client-ip-enable: true  # Enable client IP rate limiting

  # Global circuit breaker configuration
  circuit-breaker:
    enabled: true
    failureThreshold: 5
    timeout: 60000
    successThreshold: 2

  # Global fallback configuration
  fallback:
    enabled: true
    strategy: default
```

### Advanced Configuration

```yaml
model:
  load-balance:
    type: consistent-hash
    hash-algorithm: "md5"       # Hash algorithm for ip-hash / consistent-hash
    virtual-nodes: 150          # Consistent-hash virtual nodes
    ewma-alpha: 0.2             # EWMA smoothing factor (latency strategy)
```

## Service-Level Load Balancing Configuration

### YAML Configuration Method

Configure load balancing strategies for each service type in the `config/router/services.yml` file:

```yaml
model:
  services:
    chat:
      load-balance:
        type: least-connections
        hash-algorithm: "sha256"  # Required only for IP Hash strategy
      adapter: gpustack # Use GPUStack adapter
      # Service-level rate limiting configuration
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 100
        rate: 10
        scope: "service"
        client-ip-enable: true
      instances:
        - name: "high-perf-model"
          base-url: "http://gpu-server:8080"
          path: "/v1-openai/chat/completions"
          weight: 3               # High-weight instance
        - name: "standard-model"
          base-url: "http://cpu-server:8080"
          path: "/v1/chat/completions"
          weight: 1               # Standard-weight instance
    
    embedding:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 200
        rate: 20
        scope: "service"
        client-ip-enable: true
      instances:
        - name: "embedding-model-1"
          base-url: "http://embed-server-1:8080"
          path: "/v1/embeddings"
          weight: 2
        - name: "embedding-model-2"
          base-url: "http://embed-server-2:8080"
          path: "/v1/embeddings"
          weight: 2
```

### JSON Configuration Method

JAiRouter also supports updating instance configurations via the dynamic configuration API:

```json
{
  "services": {
    "chat": {
      "loadBalance": {
        "type": "round-robin",
        "healthCheck": {
          "enabled": true,
          "interval": 30000,
          "timeout": 5000
        }
      },
      "instances": [
        {
          "name": "qwen2:7b",
          "baseUrl": "http://gpu-cluster:8080",
          "path": "/v1/chat/completions",
          "weight": 3
        },
        {
          "name": "llama3.2:3b",
          "baseUrl": "http://cpu-cluster:8080",
          "path": "/v1/chat/completions",
          "weight": 1
        }
      ]
    }
  }
}
```

## Detailed Load Balancing Strategies

### 1. Random Strategy

#### Configuration Example

```yaml
model:
  services:
    chat:
      load-balance:
        type: random
      instances:
        - name: "model-1"
          base-url: "http://server-1:8080"
          weight: 1
        - name: "model-2"
          base-url: "http://server-2:8080"
          weight: 2
        - name: "model-3"
          base-url: "http://server-3:8080"
          weight: 1
```

#### Features and Use Cases

**Features**:
- Simple algorithm with minimal performance overhead
- Supports weight configuration
- Uniform request distribution over time
- Stateless, easy to scale

**Use Cases**:
- Instances with similar performance
- Relatively stable request processing time
- High-concurrency scenarios
- Stateless services

**Weight Calculation**:
```
Instance selection probability = Instance weight / Total weight
```

Example selection probabilities:
- model-1: 1/4 = 25%
- model-2: 2/4 = 50%
- model-3: 1/4 = 25%

### 2. Round Robin Strategy

#### Configuration Example

```yaml
model:
  services:
    embedding:
      load-balance:
        type: round-robin
      instances:
        - name: "embed-1"
          base-url: "http://embed-server-1:8080"
          weight: 2
        - name: "embed-2"
          base-url: "http://embed-server-2:8080"
          weight: 1
        - name: "embed-3"
          base-url: "http://embed-server-3:8080"
          weight: 3
```

#### Features and Use Cases

**Features**:
- Ensures each instance receives requests
- Supports weighted round-robin
- Predictable request distribution
- Suitable for batch processing scenarios

**Use Cases**:
- Instances with similar performance
- Need for uniform request distribution
- Batch data processing
- Testing and debugging scenarios

**Weighted Round Robin Algorithm**:
Generates a scheduling sequence based on weights; an instance with weight 2 will be selected consecutively twice.

Example scheduling sequence: embed-1, embed-1, embed-2, embed-3, embed-3, embed-3

### 3. Least Connections Strategy

#### Configuration Example

```yaml
model:
  services:
    chat:
      load-balance:
        type: least-connections
      instances:
        - name: "fast-model"
          base-url: "http://fast-server:8080"
          weight: 2
        - name: "slow-model"
          base-url: "http://slow-server:8080"
          weight: 1
```

#### Features and Use Cases

**Features**:
- Automatically balances load
- Adapts to instance performance differences
- Requires maintaining connection state
- Dynamically adjusts request allocation

**Use Cases**:
- Large performance differences between instances
- Variable request processing time
- Long-connection services
- Need for precise load balancing

**Selection Algorithm**:
```
Selected instance = min(current connections / weight)
```

### 4. IP Hash Strategy

#### Configuration Example

```yaml
model:
  services:
    chat:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"    # Supported: md5, sha1, sha256
      instances:
        - name: "session-model-1"
          base-url: "http://session-server-1:8080"
          weight: 1
        - name: "session-model-2"
          base-url: "http://session-server-2:8080"
          weight: 1
        - name: "session-model-3"
          base-url: "http://session-server-3:8080"
          weight: 2
```

#### Features and Use Cases

**Features**:
- Same client always routed to the same instance
- Supports session persistence
- Instance changes affect routing
- May cause load imbalance

**Use Cases**:
- Session persistence required
- Stateful services
- Localized caching
- Personalized user services

**Hash Algorithm Selection**:

| Algorithm | Features | Performance | Uniformity |
|-----------|----------|-------------|------------|
| MD5 | Fast, uniform distribution | High | Good |
| SHA1 | Better security | Medium | Good |
| SHA256 | Best security | Low | Best |

#### Consistent Hash Configuration

```yaml
model:
  services:
    chat:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"
        consistent-hash:
          enabled: true          # Enable consistent hashing
          virtual-nodes: 150     # Number of virtual nodes
          hash-function: "md5"   # Hash function
```

## Dynamic Load Balancing Configuration

### Updating Load Balancing Strategy via API

```bash
# Update service load balancing strategy (requires configuration file or restart)
# Note: Current version does not support direct API updates to load balancing strategy
# Requires updating the configuration file and restarting the service

# But instance weights can be adjusted to influence load distribution
# $ID = the instance's instanceId (UUID; canonical since v3.8.0), taken from GET /api/config/instance/{serviceType}
curl -X PUT "http://localhost:8080/api/config/instance/chat/$ID" \
  -H "X-Jairouter-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "instanceId": "high-perf-model@http://gpu-server:8080",
    "instance": {
      "name": "high-perf-model",
      "baseUrl": "http://gpu-server:8080",
      "path": "/v1/chat/completions",
      "weight": 5
    }
  }'
```

### Dynamic Instance Weight Adjustment

```bash
# Scenario: GPU server performance improved, increase weight
# $ID = the instance's instanceId (UUID; canonical since v3.8.0), taken from GET /api/config/instance/{serviceType}
curl -X PUT "http://localhost:8080/api/config/instance/chat/$ID" \
  -H "X-Jairouter-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "instanceId": "gpu-model@http://gpu-server:8080",
    "instance": {
      "weight": 4
    }
  }'

# Scenario: CPU server overloaded, decrease weight
# $ID = the instance's instanceId (UUID; canonical since v3.8.0), taken from GET /api/config/instance/{serviceType}
curl -X PUT "http://localhost:8080/api/config/instance/chat/$ID" \
  -H "X-Jairouter-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "instanceId": "cpu-model@http://cpu-server:8080",
    "instance": {
      "weight": 1
    }
  }'
```

## Load Balancing Monitoring

### Monitoring Metrics

JAiRouter provides the following load balancing related metrics:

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
# View load balancing metrics
curl "http://localhost:8080/actuator/metrics/jairouter_loadbalancer_selections_total"

# View instance request distribution
curl "http://localhost:8080/actuator/metrics/jairouter_requests_total"

# View connection count statistics (Least Connections strategy only)
curl "http://localhost:8080/actuator/metrics/jairouter_rate_limit_remaining"
```

### Prometheus Metrics

```prometheus
# Total load balancing requests
jairouter_loadbalancer_selections_total{service="chat",strategy="round-robin"}

# Instance request distribution
jairouter_requests_total{service="chat",instance="model-1",status="success"}

# Active connections
jairouter_rate_limit_remaining{service="chat",instance="model-1"}

# Instance response time
jairouter_request_duration_seconds{service="chat",instance="model-1"}
```

### Monitoring Dashboard Configuration

```yaml
# Grafana dashboard query examples
queries:
  - name: "Request Distribution"
    query: 'rate(jairouter_requests_total[5m])'
    
  - name: "Load Balancing Effectiveness"
    query: 'jairouter_requests_total / ignoring(instance) group_left sum(jairouter_requests_total) by (service)'
    
  - name: "Instance Health Status"
    query: 'jairouter_backend_health'
```

### 5. Latency Strategy (v2.9.3+)

Latency-aware load balancing based on EWMA (Exponentially Weighted Moving Average). Selection probability adapts to each instance's historical call latency: lower latency instances are picked more often.

#### How it works

- Each successful call updates the instance's EWMA with its actual duration: `ewma = alpha × sample + (1 - alpha) × ewma`
- Failed calls update with a penalty (equivalent to a 30s timeout), punishing high-failure instances
- Selection weights by `1 / (1 + ewma)` using weighted random
- Cold start: instances with no samples get weight 1.0 (zero-latency equivalent) for fair exploration
- `alpha` (default 0.2) controls smoothing: higher values react faster to new samples

#### Configuration example

```yaml
# Global configuration
model:
  load-balance:
    type: latency        # latency-aware strategy
    ewma-alpha: 0.2      # EWMA smoothing factor (optional, default 0.2)

# Service-level configuration (overrides global)
model:
  services:
    chat:
      load-balance:
        type: latency
        ewma-alpha: 0.3
```

#### Features and use cases

- **Features**: automatically senses instance latency changes and adjusts traffic; fair exploration for unsampled instances; converges smoothly on latency shifts
- **Use cases**: cross-region deployments, mixed hardware, time-varying instance load
- **Note**: latency data comes from call history (not active probing); convergence takes about one request cycle at high concurrency. Duration passthrough works with Sticky routing.

### 6. Cost-aware Strategy (v3.10.0+)

Compares instances by model price and prefers those in the **cheapest per-million-token tier**; instances within 5% of the lowest price count as the same tier, and the tier is handed to the active strategy, so cost priority and load distribution are both preserved.

#### How it works

- Cost comes from the instance's `tags` entries `provider` and `model` (case insensitive) and uses the price **currently in effect** in the `jairouter.cost.pricing` table: cost = input price + output price (per million tokens, equally weighted)
- Only instances in the **same currency** are compared: if candidates span several currencies, no cross-currency conversion is attempted and the active strategy decides instead
- The lowest price and anything up to "lowest × 1.05" count as the same tier; a tier with several instances is handed to the active strategy (default `least-connections`)
- If the cheapest tier holds a single instance while unpriced instances exist, the unpriced ones join the fallback pool, so a missing price never starves them
- Instances without those tags, or without a matching price row, are treated as "cost unknown": they stay in the candidate set, so a missing price never turns into a 404
- When every candidate has unknown cost (no price table, or no tags), the strategy falls back to the active strategy entirely
- Price lookup failures are treated as "cost unknown" with a debug log; the request is never blocked

#### Configuration example

```yaml
# Global configuration
model:
  load-balance:
    type: cost-aware      # cost-aware strategy

# Service-level configuration (overrides global)
model:
  services:
    chat:
      load-balance:
        type: cost-aware
      instances:
        # Only instances declaring provider / model take part in price comparison
        - name: gpt-4o-mini
          base-url: https://api.openai.com
          tags:
            provider: openai
            model: gpt-4o-mini
        - name: deepseek-chat
          base-url: https://api.deepseek.com
          tags:
            provider: deepseek
            model: deepseek-chat
```

The price table itself lives in `config/router/pricing.yml`; see [Application Configuration](application-config.md) for the fields.

#### Features and use cases

- **Features**: picks up new prices automatically (prices are cached for 60 seconds); still spreads load within the 5% tier; never drops unpriced instances
- **Use cases**: one capability served by several providers with clearly different prices; cost-sensitive multi-tenant deployments
- **Note**: the cost dimension only honours `provider`/`model` tags declared by operators in `services.yml`; those two keys are internal dimensions, so even a prefixed key in the `X-JAiRouter-Tags` header (e.g. `x-provider`) is not honoured after the prefix is stripped


## Performance Tuning

### 1. Strategy Selection Guide

```mermaid
flowchart TD
    A[Start Selecting Load Balancing Strategy] --> B{Are instance performances similar?}
    B -->|Yes| C{Is session persistence needed?}
    B -->|No| D[Least Connections]
    
    C -->|Yes| E[IP Hash]
    C -->|No| F{Is request volume very high?}
    
    F -->|Yes| G[Random]
    F -->|No| H[Round Robin]
    
    D --> I[Configure Connection Tracking]
    E --> J[Choose Appropriate Hash Algorithm]
    G --> K[Optimize Weight Configuration]
    H --> L[Configure Round Robin Weights]
```

### 2. Weight Configuration Best Practices

```yaml
# Weight configuration based on instance performance
model:
  services:
    chat:
      instances:
        # High-performance GPU server
        - name: "gpu-model"
          base-url: "http://gpu-server:8080"
          weight: 5              # High weight
          
        # Medium-performance server
        - name: "cpu-model"
          base-url: "http://cpu-server:8080"
          weight: 2              # Medium weight
          
        # Backup server
        - name: "backup-model"
          base-url: "http://backup-server:8080"
          weight: 1              # Low weight
```

### 3. Connection Pool Optimization

```yaml
# Optimization for Least Connections strategy
webclient:
  connection-pool:
    max-connections: 500        # Increase connection pool size
    max-idle-time: 30s         # Appropriate idle time
    pending-acquire-timeout: 60s # Connection acquisition timeout

```

## Session Stickiness and Load Balancing (v3.8.6+)

Session stickiness (`sticky`) and service-level load balancing are **mutually exclusive** paths. Once stickiness is enabled for a service, requests carrying the same client identity are pinned to one instance and the load balancing strategy no longer takes part in selection for that service.

| Aspect | Description |
| --- | --- |
| Where to configure | Console → Configuration → Services → Edit → "Session Stickiness"; or `sticky.enabled` via `PUT /api/config/type/services/<type>` |
| Scope | `affinityKeyScope`: `tenant_model` (same credential + same model) or `tenant` (same tenant across models). Selectable in the console since v3.8.6 |
| Default | **Off** since v3.8.6; on by default before that |
| How to tell it is active | The routing monitor reports `strategy` as `StickyLoadBalancer` for that service instead of `LeastConnectionsLoadBalancer` and friends |

### What changes when upgrading

The stickiness switch only reached the console in v3.8.6. A deployment still serving an older frontend will show **no such field** under service configuration — you see "the setting does not exist", not "it is off", so the UI cannot tell you whether stickiness is enabled in the running gateway.

Two opposite surprises can appear during an upgrade:

- Services with **no explicit** `sticky` in their configuration: the older default was on, the new default is off, so behavior shifts from "pinned instance" to "spread by strategy".
- Services with an **explicit** `sticky.enabled=true`: they stay pinned after the upgrade (the code trusts the configured value), yet the console now shows a switch you had never seen before, and load balancing still does not apply.

Confirm the intended value for every service after upgrading. Three places surface this:

1. **Service list**: services with stickiness on and more than one instance show a "Sticky · no spread" warning tag in the Sticky column (v3.8.6+).
2. **Startup log**: `STICKY_INEFFECTIVE` means at least one service has stickiness on with multiple instances; the log line includes the command to turn it off.
3. **sla tooling**: both `sla doctor` and `sla audit` report it; `audit` also prints the instance count and the current strategy.

Turn it off (takes effect immediately, no restart):

```bash
curl -X PUT http://<gateway>/api/config/type/services/chat \
  -H "X-Jairouter-Token: <JWT>" -H "Content-Type: application/json" \
  -d '{"sticky": {"enabled": false}}'
```

## Fault Handling

### 1. Automatic Instance Fault Handling

`ServerChecker` runs health checks periodically; an instance judged unhealthy is dropped from the
candidate set and comes back automatically once it recovers. Since v3.5.4 both the probe mode and
the cadence are configurable (defaults live in `config/router/health-check.yml`):

```yaml
jairouter:
  health-check:
    mode: tcp          # tcp = port reachability only; http = also checks the status code (<500 is healthy)
    interval-ms: 30000 # fixed delay between rounds; a tick is skipped while the previous round is still running
    timeout-ms: 5000   # per-instance probe timeout
    parallelism: 4     # how many service types are checked concurrently (1-16)
    http-path: ""      # probe path for mode=http; empty means the instance's own path
```

- `mode: tcp` only proves the port is reachable and **does not check the status code**: a live process
  returning 5xx or rejecting auth is still reported healthy. Use `mode: http` when the response matters.
- A missing or malformed `base-url` is now treated as unhealthy (before v3.5.4 it only logged and kept the
  previous state).
- The batch runs on its own executors instead of the shared single-threaded Spring scheduler, and the
  interval is measured from the end of the previous round.

### 2. Failover Configuration

```yaml
model:
  services:
    chat:
      load-balance:
        type: round-robin
        failover:
          enabled: true          # Enable failover
          retry-attempts: 3      # Retry attempts
          retry-delay: 1s       # Retry delay
          circuit-breaker: true  # Enable circuit breaker
      instances:
        - name: "primary-model"
          base-url: "http://primary:8080"
          weight: 3
          priority: 1           # Primary instance
        - name: "secondary-model"
          base-url: "http://secondary:8080"
          weight: 2
          priority: 2           # Secondary instance
        - name: "backup-model"
          base-url: "http://backup:8080"
          weight: 1
          priority: 3           # Backup instance
```

#### Request-level failover (v2.9.6+)

Since v2.9.6, when a call fails with a retryable error (connection error / 5xx / timeout), the gateway **reselects a different instance** to retry, instead of hammering the same instance:

- **Instance switching**: on retryable failure, the current instance joins the per-request failed-blacklist; a new instance is selected through the normal selection chain (health/circuit-breaker filter + LB strategy), excluding already-failed ones
- **Blacklist isolation**: failed instances are not reselected within the same request
- **All-failed fallback**: if all instances failed or only one exists, fall back to retrying the same instance (existing behavior); retry count remains bounded by `RetryPolicy`
- **Non-retryable errors** (e.g. 4xx) do not switch instance or retry
- Enabled by default, no extra config; retry limit follows the per-service-type retry configuration
- **Non-idempotent services retry only when the request never reached the upstream** (#827): `tts` / `stt` / `imgGen` / `imgEdit` may already have produced and billed a result, so retries are limited to connection-level failures (connection refused / DNS failure / no route). 5xx and read timeouts are returned as-is.
- **`chat` / `embedding` read timeouts are not retried either** (#1277): a read timeout means the request was fully written and the upstream may have already generated and billed it, so switching instance and resending would double-charge. Connection-level failures still retry. Set `jairouter.router.retry.non-idempotent-timeout: true` to restore the old retry-on-timeout behavior (each retry may be billed). `rerank` is unaffected.
- **Instance removal for malformed upstream responses** (#1436): when an upstream returns 200 with a body that is not valid JSON (for example a WAF interception page), the instance no longer counts as a circuit-breaker failure; a dedicated detector keeps a per-window counter (default 20 errors in 60 seconds) and only removes an instance from the selection pool for 300 seconds when its count is **significantly higher than the other instances** (`>= 2 * second-highest + 3`). It never removes the only instance reporting such errors, nor when all instances report similar counts (typically a global misconfiguration; removing them one by one would escalate it to a site-wide 503) - it only logs a warning. Config: `jairouter.router.upstream-format-detection.{enabled,threshold,window-seconds,isolation-seconds,ratio,min-excess}`.

### 3. Load Balancing Issue Diagnosis

```bash
# Check instance status
curl -H "X-Jairouter-Token: $TOKEN" "http://localhost:8080/api/config/instance/chat"

# View load distribution
curl "http://localhost:8080/actuator/metrics/jairouter_requests_total"

# Check connection status (Least Connections)
curl "http://localhost:8080/actuator/metrics/jairouter_rate_limit_remaining"

# View health check status
curl "http://localhost:8080/actuator/health"
```

## Real-World Use Cases

### Case 1: E-commerce Recommendation System

```yaml
# Recommendation service requiring session persistence
model:
  services:
    recommendation:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"
      instances:
        - name: "rec-server-1"
          base-url: "http://rec-1:8080"
          weight: 1
        - name: "rec-server-2"
          base-url: "http://rec-2:8080"
          weight: 1
        - name: "rec-server-3"
          base-url: "http://rec-3:8080"
          weight: 1
```

### Case 2: Multi-Model AI Service

```yaml
# Model instances with different performance characteristics
model:
  services:
    chat:
      load-balance:
        type: least-connections
      instances:
        - name: "gpt-4"
          base-url: "http://openai-proxy:8080"
          weight: 1              # Slow but high quality
        - name: "llama3.2:70b"
          base-url: "http://gpu-cluster:8080"
          weight: 3              # Fast and good quality
        - name: "qwen2:7b"
          base-url: "http://cpu-cluster:8080"
          weight: 2              # Medium performance
```

### Case 3: High-Concurrency Scenario

```yaml
# High-concurrency chat service
model:
  services:
    chat:
      load-balance:
        type: random             # Lowest latency
      instances:
        - name: "chat-1"
          base-url: "http://chat-server-1:8080"
          weight: 1
        - name: "chat-2"
          base-url: "http://chat-server-2:8080"
          weight: 1
        - name: "chat-3"
          base-url: "http://chat-server-3:8080"
          weight: 1
```

## Next Steps

After completing load balancing configuration, you can continue to learn about:

- **[Rate Limiting Configuration](rate-limiting.md)** - Setting up traffic control and protection
- **[Circuit Breaker Configuration](circuit-breaker.md)** - Configuring fault protection mechanisms
- **[Monitoring Guide](../monitoring/index.md)** - Setting up load balancing monitoring
- **[Troubleshooting](../troubleshooting/index.md)** - Load balancing issue diagnosis
