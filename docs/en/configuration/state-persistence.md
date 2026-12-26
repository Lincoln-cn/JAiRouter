# State Persistence Configuration

<!-- 版本信息 -->
> **Doc Version**: 2.0.0
> **Last Updated**: 2026-12-26
> **Git Commit**: -
> **Author**: Lincoln
<!-- /版本信息 -->

> Applicable version: v3.11.x

---

## Overview

JAiRouter state persistence uses a **three-tier fallback strategy** for circuit-breaker and load-balancer state:

```
Redis (Tier 1) → H2 (Tier 2) → File (Tier 3)
```

- **Tier 1 (Redis)**: Optional distributed shared state tier, enabled when multiple replicas need shared state.
- **Tier 2 (H2)**: Always enabled through `StoreManager` and the default fallback tier.
- **Tier 3 (File)**: Optional last-resort tier that writes state as uncompressed JSON files.

---

## Configuration Keys

Configuration file: `src/main/resources/config/persistence/state-persistence-base.yml`.

**Only the following four keys in this configuration tree are read at runtime**:

| Key | Default | Description |
|-----|---------|-------------|
| `jairouter.persistence.redis.enabled` | `false` | Whether to register the Redis state tier (Tier 1); also requires a working Redis connection |
| `jairouter.persistence.file.enabled` | `true` | Whether to register the file tier (Tier 3) |
| `jairouter.persistence.file.path` | `./data/state` | File storage directory |
| `jairouter.persistence.recovery.enabled` | `true` | Whether to enable the recovery service: automatic recovery after the application is ready, plus manual recovery APIs |

```yaml
jairouter:
  persistence:
    redis:
      enabled: false      # Tier 1: enable for shared state across replicas
    file:
      enabled: true       # Tier 3: file fallback
      path: ./data/state  # File storage path
    recovery:
      enabled: true       # Enable startup recovery and recovery APIs
```

> The H2 tier is always enabled. This configuration tree has no separate H2 switch, path or database name. The
> legacy keys `jairouter.persistence.enabled`, `h2.*`, `redis.{host,port,database,password,timeout,ttl-days}`,
> `file.compress`, `recovery.{auto-on-startup,timeout,parallel}` and `fallback.*` do not exist in the current
> implementation and have no effect.

### Redis Connection and TTL

`jairouter.persistence.redis.enabled` only controls whether the Redis state tier is registered. The address,
credentials and connection pool come from the shared Spring Boot Redis configuration `spring.data.redis.*`
(see `config/security/persistence-base.yml`, which supports the `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`
and `REDIS_DATABASE` environment variables).

The state tier writes to Redis with a fixed TTL of **7 days**. There is no separate state TTL key, and the
connection timeout is not specific to state persistence.

### File Tier

The file tier writes uncompressed JSON into the directory configured by `jairouter.persistence.file.path`.
There is no compression switch.

---

## Runtime Semantics

### Tier Selection

- After startup, enabled tiers are probed in Redis → H2 → File priority order and the first healthy tier is selected.
- If Redis or the file tier is disabled or unhealthy, selection falls back to H2, which is always present. Tier
  selection runs in the background and does not block startup.
- Operators can manually refresh the health cache or switch the active tier through the management API.

### Fallback

- When a read, write or similar operation fails at runtime, the service immediately moves to a lower enabled tier.
- After falling back, it does not retry higher tiers in the background, switch back to Redis automatically, or
  resynchronize data after Redis recovers. Use the management API to refresh or switch manually; background
  switch-back and synchronization would first require a separate design and implementation.

### State Recovery

- With `jairouter.persistence.recovery.enabled=true`, state is recovered from the active persistence tier after
  the application becomes ready.
- Recovery processes tiers sequentially with fixed blocking timeouts and execution settings. There are no keys
  for a startup switch, timeout or parallelism.
- Disabling the key removes the recovery service; manual recovery APIs report that the service is disabled.

---

## API Endpoints

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/api/state-persistence/status` | GET | Get the active tier and persistence status |
| `/api/state-persistence/details` | GET | Get the state details list |
| `/api/state-persistence/tiers` | GET | Get tier health status |
| `/api/state-persistence/tiers/refresh` | POST | Refresh the tier health cache |
| `/api/state-persistence/tiers/switch/{tier}` | POST | Switch to a tier (`redis` / `h2` / `file`) |
| `/api/state-persistence/recovery/all` | POST | Recover all state |
| `/api/state-persistence/recovery/circuit-breaker/{instanceId}` | POST | Recover one circuit breaker |
| `/api/state-persistence/recovery/load-balancer/{serviceType}` | POST | Recover one load balancer |

### Example Requests

```bash
curl -X GET http://localhost:8080/api/state-persistence/status \
  -H "X-Jairouter-Token: {token}"

curl -X POST http://localhost:8080/api/state-persistence/recovery/circuit-breaker/ollama-1
```

---

## Best Practices

### Production

- To share state across replicas, set `jairouter.persistence.redis.enabled` to `true` and point `spring.data.redis.*` at a working Redis instance.
- Keep `file.enabled=true` as the last-resort tier or set it to `false` to disable file storage. H2 is always present.
- Changing the Redis connection or switching back to a higher tier is an operational action: use `spring.data.redis.*`, `/tiers/refresh` and `/tiers/switch/{tier}`.

### Development

```yaml
jairouter:
  persistence:
    redis:
      enabled: false
    file:
      enabled: false
    recovery:
      enabled: true
```

This uses only the built-in H2 tier with startup recovery enabled. No legacy fields are needed.

---

## Related Documentation

- [Circuit Breaker Configuration](circuit-breaker.md)
- [Rate Limiting Configuration](rate-limiting.md)
- [Store Configuration](store-config.md)

---

## Change Log

| Version | Date | Changes |
|---------|------|---------|
| 2.0.0 | 2026-12-26 | Rewrote the configuration reference around keys actually read at runtime; removed no-op Redis/H2/file/recovery/fallback fields; described real tier selection, fallback and recovery behavior (#2080) |
| 1.0.0 | 2026-04-26 | Initial state persistence configuration document |
