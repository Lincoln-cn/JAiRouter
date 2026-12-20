# Circuit Breaker Configuration

<!-- 版本信息 -->
> **文档版本**: 1.1.0  
> **最后更新**: 2026-12-20
> **Git 提交**: ff426382b  
> **作者**: Lincoln
<!-- /版本信息 -->

---

> ⚠️ This page has been rewritten against the current implementation (issue #2004). The old version listed configuration keys such as `recoveryTimeout`, `statistics.*`, `exceptions.*` and `monitoring.*` that are **not** bound by `CircuitBreakerConfig`; the `jairouter.circuitbreaker.*` metric prefix, Grafana dashboards and Alertmanager rules are not implemented in this repository either. Everything below follows the code of `LockFreeCircuitBreaker`, `CircuitBreakerManager`, `ModelRouterProperties` and `DefaultMetricsCollector`.

## Overview

Circuit breakers in JAiRouter are isolated **per upstream instance**: `CircuitBreakerManager` keeps one `LockFreeCircuitBreaker` per instance (the key is the instance ID, falling back to the instance `baseUrl`, and breakers are created on demand). The three thresholds of every instance breaker mean:

| Parameter | Default | Meaning |
|---|---|---|
| `failureThreshold` | `5` | Number of consecutive failures in `CLOSED` state that trips the breaker (moves it to `OPEN`) |
| `timeout` | `60000` ms | Open duration: once this much time has passed since the most recent failure one probe is allowed; it is also the staleness limit for a half-open probe |
| `successThreshold` | `2` | Number of consecutive successes in `HALF_OPEN` that closes the breaker again (moves it to `CLOSED`) |

## State Machine and Decisions

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN : failure count reaches failureThreshold
    OPEN --> HALF_OPEN : timeout elapsed since lastFailureTime and this request wins the CAS
    HALF_OPEN --> CLOSED : probe succeeded and successCount reaches successThreshold
    HALF_OPEN --> OPEN : probe failed
    HALF_OPEN --> HALF_OPEN : an in-flight probe exceeded timeout, next probe allowed
```

| State | Are requests allowed? | Counting and transitions |
|---|---|---|
| `CLOSED` | All allowed | A success resets `failureCount`; a failure increments `failureCount`, refreshes `lastFailureTime`, and when it reaches `failureThreshold` a CAS moves the breaker to `OPEN` and records `openedAt` |
| `OPEN` | Rejected (`canExecute()` returns `false`) | A failure reported by an in-flight request refreshes `lastFailureTime` to now (postponing the next probe); late successes are ignored; once `timeout` has elapsed since `lastFailureTime`, the first request that wins the CAS moves the breaker to `HALF_OPEN` and becomes the probe |
| `HALF_OPEN` | Only one probe is allowed, other requests fail fast | A successful probe increments `successCount`; when it reaches `successThreshold` the breaker moves back to `CLOSED` and counts are cleared. A failed probe immediately moves the breaker back to `OPEN` and restarts the timer |

Points that are easy to miss:

- **A success clears the failure count in `CLOSED`** — `failureThreshold` counts consecutive failures since the last success, not the lifetime number of failures.
- **Half-open probes expire** — if a probe never reports `onSuccess`/`onFailure` within `timeout` (for example an exception path swallowed them), another probe is allowed after the timeout; that path also uses a CAS so only one probe passes (#1850).
- **Read-only checks do not take a probe slot** — `isAvailable()` only observes (`true` in `CLOSED`; in `OPEN` it checks whether `timeout` has elapsed; in `HALF_OPEN` it reports whether there is no in-flight probe or the probe timed out). `canExecute()` is the call that may claim the half-open probe slot.
- **Success does not clear the last failure detail** — `onSuccess()` only resets the failure count; `getLastFailure()` keeps the latest `FailureDetail` until `reset()` or the next failure overwrites it.

## Configuration and Location

The default configuration lives in `config/router/circuitbreaker.yml` (imported by `application.yml`) under the `model.circuit-breaker` prefix:

```yaml
model:
  circuit-breaker:
    enabled: true              # code default is false; the shipped yml sets it to true
    failureThreshold: 5        # failures in CLOSED state that trip the breaker
    timeout: 60000             # open duration in ms; one probe is allowed after it expires
    successThreshold: 2        # consecutive successes needed to recover from HALF_OPEN
    shared-state:
      enabled: false           # share the open state across replicas; off by default
```

| Key (under `model.circuit-breaker.`) | Type | Default | Notes |
|---|---|---|---|
| `enabled` | `Boolean` | `false` (code); shipped yml is `true` | ⚠️ `CircuitBreakerManager` and other production code **do not read this field**; breaker decisions always apply. Use the instance-level switch to bypass the breaker check for an instance (see below) |
| `failureThreshold` | `Integer` | `5` | Consecutive-failure threshold |
| `timeout` | `Long` | `60000` | Open duration and probe staleness limit (ms) |
| `successThreshold` | `Integer` | `2` | Consecutive successes required to recover from half-open |
| `shared-state.enabled` | `Boolean` | `false` | Whether to share the open state across replicas (see "Cross-Replica Sharing"); off by default, no benefit on a single replica |

The `embedding` service in the shipped `config/router/services.yml` shows a service-level block:

```yaml
circuit-breaker:
  enabled: true
  failureThreshold: 10
  timeout: 30000
  successThreshold: 3
```

Only the instance-level `enabled` flag has a runtime reader; service-level and instance-level threshold fields do not drive `CircuitBreakerManager` (see the next section).

### Instance-level Switch

`ModelRouterProperties.ModelInstance` has a `circuit-breaker` block (`CircuitBreakerConfig`: `enabled`, `failureThreshold`, `timeout`, `successThreshold`, `sharedState`). Current runtime consumers are:

- **Instance-level `enabled=false`**: `InstanceAvailability.isCircuitClosed()` / `tryAcquireCircuit()` return "allowed" when `Boolean.FALSE.equals(cbConfig.getEnabled())`, so the circuit breaker check is skipped (the instance still has to satisfy candidate and health checks). `SelectInstanceOptimizer` also reads the field.
- **Instance-level `failureThreshold`/`timeout`/`successThreshold`**: `CircuitBreakerManager` creates breakers with the **global** thresholds (or adaptive override values) and does not read these three fields from instance configuration.
- **Service-level `circuit-breaker` block**: read by `ServiceConfigBuilder`, persisted with the service configuration and echoed back by the service configuration endpoint, but it has no reader besides that echo and **does not affect breaker decisions**.

> Summary: the only configuration that actually drives breakers is the global `model.circuit-breaker.{failureThreshold,timeout,successThreshold}`; the only effective instance-level field is `enabled: false` (skip the breaker check).

### Hot Reload of Thresholds

`ModelServiceRegistry.refreshFromMergedConfig()` calls `CircuitBreakerManager.applyConfig(...)` on configuration refresh:

1. Only `failureThreshold`, `timeout` and `successThreshold` are compared; if none changed the method returns immediately **without rebuilding**, so a plain refresh never resets accumulated failure counters.
2. When something changed, the global fields are updated and only `CLOSED` breakers **without** an adaptive threshold override are removed from the map; they are recreated with the new thresholds on next use.
3. Breakers in `OPEN` / `HALF_OPEN` **keep their object and counters**; their `timeout`/`successThreshold` remain the values from the last rebuild until they recover naturally (#1463).
4. Breakers with an adaptive failure-threshold override (`adaptiveFailureThresholds`) are not rebuilt; their threshold stays the override value.
5. `shared-state.enabled` is read once at startup by `CircuitBreakerManager.initialize(...)`; changing the switch at runtime requires restarting the replica.

## Cross-Replica Sharing

With `model.circuit-breaker.shared-state.enabled=true`, `CircuitBreakerManager` records open breakers in Redis using the hash `jairouter:circuit-breaker:open` (field = instance key, value = open time). Each replica syncs the open state every 5 seconds (initial delay 15 seconds) and tries to restore existing breakers.

Note that this is a **minimal sync of the open state**, not a full distributed state machine: the `HALF_OPEN` probe slot and success/failure counts stay in each replica's memory, and there is no "write Redis before deciding" atomic quota in this repository. When Redis is unavailable these operations fail open, so breaker decisions fall back to local in-memory state.

## Monitoring and Metrics

### Metrics

`DefaultMetricsCollector` registers only the following breaker metrics (`metricPrefix` defaults to `jairouter`, from `monitoring.prefix`):

| Metric | Type | Tags | Notes |
|---|---|---|---|
| `jairouter_circuit_breaker_events_total` | Counter | `service` (actually the instance key), `event` | Breaker event count; `event` is one of `success`, `state_change`, `reset` |
| `jairouter_circuit_breaker_state` | Gauge | `service` (actually the instance key) | State after the latest event: `0`=`CLOSED`, `1`=`OPEN`, `2`=`HALF_OPEN` |

Notes: failures do not emit a separate `event` (they only update internal counters and emit `state_change` when the threshold is reached); `success` is emitted both in `CLOSED` and in half-open before the recovery threshold is reached. The repository ships no Grafana dashboard or Alertmanager rules; configure alerting yourself from the metrics above.

### Monitoring Endpoints

`CircuitBreakerMonitorController` is mounted at `/api/v1/circuit-breaker-monitor` and exposes instance status, event history, sample-rate/history-size updates, pause/resume, reset and JSON/CSV export. `CircuitBreakerConfigController` at `/api/config/circuit-breaker` exposes the global breaker configuration and history. The service-level endpoint is `/api/services/{serviceType}/circuitbreaker` (see the API documentation).

Fields of the global `CircuitBreakerGlobalConfigDTO` and their current consumers:

| Field | Default | Current consumer |
|---|---|---|
| `adaptiveThresholdEnabled` | `false` | Effective: written to `AdaptiveThresholdManager` immediately on save and synced from the database at startup |
| `historyRetentionDays` | `30` | Effective: only used for history cleanup |
| `cleanupIntervalMinutes` | `30` | Persisted and echoed only, not read at runtime |
| `defaultFailureThreshold` | `5` | Persisted and echoed only, not read at runtime (use `model.circuit-breaker.*` for thresholds) |
| `defaultSuccessThreshold` | `2` | Persisted and echoed only, not read at runtime |
| `defaultTimeoutMs` | `60000` | Persisted and echoed only, not read at runtime |

Monitoring's own sample rate, history size and switches live in `jairouter.circuit-breaker.monitor.*` (`enabled` default `true`, `sampleRate` default `0.1` clamped to `0..1`, `historySize` default `500` clamped to `50..5000`, `websocketEnabled` default `true`).

## Fallback and Troubleshooting

- **Fallback** is independent of circuit breakers and configured in `config/router/fallback.yml` (`model.fallback.enabled`, `model.fallback.strategy`; shipped as `enabled: true` and `strategy: default`). `FallbackManager` selects a strategy from the service or global fallback configuration.
- An instance stuck in `OPEN`: check upstream connectivity, the global `timeout` (how long before a probe is allowed) and `failureThreshold`; reset that instance's breaker through the monitoring endpoint if needed.
- Typical causes of tripping: connection failures, timeouts or upstream errors; the monitoring history and last-failure detail expose `reason` and exception class.
- Confirm the failure is upstream rather than local network before raising thresholds; successful requests automatically clear the failure count in `CLOSED`, so short bursts may not need tuning at all.

## Related Documentation

- [Instance Examples](instance-examples.md)
- [Validation Rules](validation-rules.md)
- [Version Management](version-management.md)
