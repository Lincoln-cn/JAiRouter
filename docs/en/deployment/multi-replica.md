# Multi-Replica Deployment: Required Shared-State Configuration

Single-replica deployments (the repository default) do not need this page. It targets deployments
that serve traffic from **two or more JAiRouter replicas**, and covers which configuration items
**must** be enabled, what changes when they are not, and how the startup self-check surfaces gaps.

## Why this matters

Authentication, quota, and state persistence all ship with "local-first" default implementations.
With a single replica that is a feature — no external dependency required. With multiple replicas it
degrades each replica into an **isolated single-node instance**:

| Symptom | Root cause |
|---|---|
| A token revoked on replica A is still accepted on replica B | JWT blacklist is maintained per replica |
| A newly created or revoked API key reaches other replicas within one refresh interval (60 seconds by default) | The API key cache reloads wholesale on the refresh interval and does not invalidate across replicas |
| Effective allowed volume is roughly `configured value × replica count` | Quota counters live entirely in the JVM |
| State diverges across replicas after a rolling restart | State persistence falls back to local H2/file |

These are not performance issues but **correctness** issues: a stale revocation is a security gap, and
inflated quota is a billing and rate-limiting distortion.

## Prerequisite: one shared `JWT_SECRET`

Beyond the six switches below, multi-replica deployments have one hard prerequisite that is **not**
a switch: `JWT_SECRET` must be **the same value on every replica**.

The default of `jairouter.security.jwt.secret` in `config/auth/jwt.yml` is `${JWT_SECRET:${random.uuid}}`:
when the environment variable is unset, **every replica generates its own random UUID**. A token signed on
replica A then fails verification on replica B, which shows up as **intermittent 401s** (roughly `(n-1)/n`
of requests, with a log line that only says the token is invalid).

The production profile enforces `JWT_SECRET` at startup and is not affected; **dev / staging multi-replica
deployments have no such gate**, so the startup self-check emits a WARN when it sees multi-replica without
`JWT_SECRET`.

## Required configuration

A multi-replica deployment must enable all six items below and point them at a shared Redis:

| Configuration key | Default | Set to | Consequence if left off |
|---|---|---|---|
| `jairouter.security.jwt.blacklist.redis.enabled` | `false` | `true` | Revoked tokens are still accepted on other replicas |
| `jairouter.security.jwt.persistence.redis.enabled` | `false` | `true` | Token state is per replica; restart may lose issued state |
| `jairouter.quota.distributed.enabled` | `false` | `true` | Quota is counted per replica; allowed volume ≈ configured value × replicas |
| `jairouter.persistence.redis.enabled` | `false` | `true` | State persistence falls back to local H2/file, never shared |
| `jairouter.ratelimit.distributed.enabled` | `false` | `true` | End-user rate-limit counting stays per replica; allowed volume ≈ configured value × replicas |
| `jairouter.semantic-cache.redis.enabled` | `false` | `true` | Semantic-cache entries stay per replica; hit rate is diluted to about 1/N of a single replica |

> **API key convergence across replicas does not go through this table**:
> `ApiKeyService` reloads its validation cache wholesale from the shared database every
> `jairouter.security.api-key.cache-refresh-interval-seconds` (60 seconds by default), which bounds
> convergence for both creates and revocations. It is unrelated to
> `jairouter.security.cache.redis.enabled`, which only supplies the `ReactiveRedisTemplate` used by
> concurrent-stream rate limiting. See the "Cross-replica cache convergence" section for details.
>
> **Where these two JWT switches live under the production profile (#1502 / #1503)**:
> `application-prod.yml` declares `jairouter.security.jwt.persistence.enabled` and
> `...persistence.redis.enabled` as placeholders `${JWT_PERSISTENCE_ENABLED:false}` /
> `${JWT_PERSISTENCE_REDIS_ENABLED:false}`. The Kubernetes manifests flip them with environment
> variables of the same names (`jairouter-config` in `deploy/k8s/base/configmap.yaml`). Do not put them
> only in the mounted `application.yml`: that file is pulled in through `spring.config.import`, so it ranks
> below the profile-specific document and gets overridden by `application-prod.yml` — it looks configured
> but does nothing. Note also that `persistence.enabled` is the master switch: with it off, setting
> `redis.enabled=true` still assembles no persistence service.

Enabling distributed quota also requires `jairouter.quota.enabled=true` (the feature's master switch).
End-user rate limiting has its own switch, `jairouter.ratelimit.end-user.enabled` (off by default); the
row above only decides whether **its** counting is shared across replicas. Per-API-key minute limiting has
its own switch too, `jairouter.ratelimit.api-key.enabled` (**on by default**; since v3.8.6 it replaces the
removed in-process limiter that used to live in the auth chain), and whether *its* counting is shared is
likewise governed by the `jairouter.ratelimit.distributed.enabled` row above.

Connection details come from the `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` (and `REDIS_DATABASE`)
environment variables, or from Spring's `spring.data.redis.*`. The switches above only decide
*whether* Redis is used; they no longer read their own `host` / `port` — keys such as
`jairouter.security.jwt.persistence.redis.host` are **no longer read** after the JWT-specific Redis was
removed (the corresponding keys in `config/auth/jwt.yml` and `config/security/persistence-base.yml` were
deleted with them).

## Startup self-check

Once the application is ready it automatically assesses "am I multi-replica, and are the shared-state
switches complete?" No extra configuration is needed for the check to run:

```yaml
jairouter:
  cluster:
    # 0 = unknown, probe the runtime; 1 = explicitly single replica; >1 = multi-replica
    replicas: 3
    shared-state-check:
      enabled: true
      # OFF = skip; WARN = log a warning (default); FAIL = abort startup
      mode: WARN
      # In WARN mode, also report /actuator/health as DOWN
      fail-health: false
      # When a Redis-backed shared-state switch is on, probe Redis at startup (staging/prod only)
      # FAIL (default) = abort startup when unreachable; WARN = log only; OFF = skip
      redis-reachability: FAIL
      redis-timeout-ms: 2000
```

**How multi-replica is determined**: an explicit `replicas > 1` wins; when it is not declared, the
presence of `KUBERNETES_SERVICE_HOST` (injected by Kubernetes) or `POD_NAME` (downward API) marks the
deployment as multi-replica.

`HOSTNAME` is deliberately **not** used as evidence: plain Docker containers set it too, which would
misclassify a single-node deployment. This is also why single-replica deployments are never disturbed
by the check — shared-state switches being off is the normal state there.

**That kindness has a cost you must know before deploying**: if you run several replicas under Docker
Compose (`--scale`), behind a load balancer on multiple hosts, or any orchestrator that does **not**
inject Kubernetes environment variables, and you never set `JAIROUTER_REPLICAS`, the self-check treats
you as single-replica and **skips entirely** — real multi-replica, zero warnings.

The rule is simple: **if you are not single-replica, declare it**:

```bash
# Set the same value on every replica (not 1, not 0)
JAIROUTER_REPLICAS=3
```

When it is undeclared the application logs an `info` line saying it fell back to single-replica, which
is how you confirm whether you hit this:

```text
未声明副本数（jairouter.cluster.replicas 为空或 <=0），按单副本处理、跳过共享态自检；
多副本部署请显式设置 JAIROUTER_REPLICAS>1，或由 Downward API 注入 POD_NAME
```

Behavior of the three modes:

- `OFF`: no check, no health details.
- `WARN` (default): one warning at startup listing each disabled switch and its consequence. The
  `/actuator/health` status is **not** changed.
- `FAIL`: startup aborts with an `IllegalStateException`; the application never serves traffic while
  misconfigured.

`WARN` is the default because neither a single replica nor a correctly configured multi-replica
deployment should be disturbed by it — but it is **invisible to the orchestrator**: the container stays
healthy. Once you have confirmed you run multiple replicas, promote the warning to a hard constraint:

```bash
JAIROUTER_SHARED_STATE_MODE=FAIL          # abort startup when a shared-state switch is missing
JAIROUTER_SHARED_STATE_FAIL_HEALTH=true   # or make /actuator/health report DOWN
```

With `FAIL` the instance refuses to start; with `fail-health=true` the container turns unhealthy. Both
are visible to the orchestrator — and a **restart only amplifies the problem**, so fix the
configuration before restarting. The Kubernetes `liveness` / `readiness` groups are unaffected by
`fail-health` (see the next section).

### Dependency reachability (staging / prod only, v3.5.7+)

The check above only looks at *whether switches are on*, not *whether the Redis behind them exists*.
`staging` enables `jairouter.security.jwt.persistence.redis.enabled` by default; with no Redis deployed
the application still starts, and only fails on the first token-state write — by which time users are
already logging in.

So under `staging` / `prod` there is one more startup check: **if any Redis-backed shared-state switch
is enabled, probe `spring.data.redis.host:port`**, and abort startup when it is unreachable
(`jairouter.cluster.shared-state-check.redis-reachability: FAIL` by default).

- The probe is a plain TCP connect with a 2-second default timeout (`redis-timeout-ms`, clamped to
  200 ms–30 s);
- `dev` / `test` **skip** this check (locally it is normal to have switches on without Redis);
- It is skipped when no Redis-backed switch is enabled (`prod` defaults);
- Escape hatches: `WARN` (log only) and `OFF` (skip entirely).

### About the health endpoint

The `sharedState` component of `/actuator/health` continuously exposes the self-check details
(`multiReplica`, `disabledSwitches`). **It stays `UP` by default**, matching the convention set by
`RbacEndpointCoverageHealthIndicator`: a configuration gap is a visibility problem, not an
availability failure.

This matters more than usual here: every Dockerfile and compose file in the repository health-checks
`/actuator/health`, so reporting `DOWN` would mark containers unhealthy and, on Kubernetes, could
trigger a restart loop — while **restarting does not fix a configuration gap**. Set
`fail-health: true` if you do want the orchestrator to see it.

Kubernetes probes use `/actuator/health/liveness` and `/actuator/health/readiness`. Custom health
indicators are not part of those groups, so neither value of `fail-health` affects Kubernetes probes
or restart policy.

## Redis outage behavior is not uniform

Once these switches are on, the consequence of Redis being unavailable **differs per component**.
Know which one you are deploying:

| Component | When Redis is unavailable | Location |
|---|---|---|
| JWT cache / persistence / blacklist | **fail-fast**: bean initialization fails, the application does not start | `RedisJwtCacheConfiguration` |
| Distributed quota counting | **fail-open**: degrades to local counting with a warning | `QuotaProperties.degradeToLocal` (default `true`) |

In other words, **losing Redis can prevent startup entirely** (JWT side), while quota silently
degrades back to per-replica local counting. This is existing behavior, not something introduced
here. Configure Redis persistence and high availability for production, and alert on Redis
unavailability.

## Scheduled tasks under multiple replicas

`@Scheduled` tasks run on every replica, but the correct semantics differ by task category — it is
**not** universally true that they should run only once:

- **Tasks writing files to a shared directory** (security log archiving, metric dumping) name their
  artifacts per replica, removing the race outright rather than locking — so artifacts cannot
  overwrite each other even when Redis is unavailable.
- **Tasks merging this replica's delta into shared storage** (quota snapshot flush, rate limiter state
  sync) **must run on every replica**. Locking them would make the lock holder the only writer and
  silently drop every other replica's delta.
- Tasks whose side effects are externally observable (emitting alerts, daily reports, key rotation)
  take a cross-replica exclusive lock, controlled by
  `jairouter.scheduling.distributed-lock.enabled` (default `true`; degrades to single-instance
  semantics when Redis is not configured).
- **Per-replica cache refresh** (the API key cache) is likewise work every replica must run — see the
  next section.

## Cross-replica cache convergence

API key validation reads each replica's own in-memory mirror, updated only within that process. So
that revocations and creations take effect across replicas, `ApiKeyService` refreshes its cache from
shared storage every `jairouter.security.api-key.cache-refresh-interval-seconds` (default 60 seconds):

- **Convergence bound = the refresh interval.** A key revoked on replica A stops being accepted on
  replica B within one interval.
- The refresh is a **replacement**: it adds keys created on other replicas and removes deleted ones.
- It **does not write back** to storage, avoiding overwriting sibling replicas' changes with this
  replica's stale view (`loadLatestApiKeyConfig` only adds and writes the whole set back at the end,
  so it cannot be used as a refresh).
- When storage has no configuration version, no entries, or entries that all lack a `keyHash`, the
  **existing cache is preserved**: better to let a deleted key survive one more round than to drop
  every valid key and take the service down.
- Set `cache-refresh-enabled: false` to return to the "load at startup only" behavior.

**Measured behavior (2026-10-31, three replicas + shared PostgreSQL 16 + Redis 7)**: a key created on
replica A became visible on replica B after about **28.5 seconds** (inside the refresh window). Revocation
is bounded by the refresh interval in theory, but we observed cases that took **longer than one interval**
(one key was still accepted after 80 seconds; another had not converged within a 300-second window and only
started returning `INVALID_API_KEY` minutes later). When debugging, first confirm the refresh task is running
on every replica (log keyword: "刷新 API Key 缓存") before suspecting configuration.

## Rate-limit key dimension and multi-replica semantics

Rate-limit state lives **in the JVM by default**. Every Redis-backed counting path is controlled by
`jairouter.ratelimit.distributed.enabled`:

- **end-user rate limiting (v3.5.2)** — per-`(API key, end user)` counters shared across replicas.
- **per-API-key minute limiting (v3.8.6)** — prefix `jairouter:ratelimit:api-key:`.
- **client-dimension limiting (wired since v3.5.2, off by default, #623)** — `RedisSlidingWindowRateLimiter`
  is called from the request path, but **every bundled configuration sets `client-ip-enable` to `false`**.
- **global / service / instance / rule level limiters (v3.8.6, #1114)** — prefix
  `jairouter:ratelimit:scoped:`.

**The per-API-key `rateLimitPerMinute` cap has been enforced by `ApiKeyMinuteRateLimitService` on the main
request path since v3.8.6**, toggled by `jairouter.ratelimit.api-key.enabled` (default `true`). With
`jairouter.ratelimit.distributed.enabled=true` all replicas share one Redis fixed-minute window, so
`rateLimitPerMinute=10` is a **global** cap; with it off each replica keeps a local counter and the effective
volume is roughly `configured value × replica count`.

> Before v3.8.6 this cap was judged twice — once by an in-process sliding window in the auth chain and once by
> the quota ledger's MINUTE window — and both were per replica. Measured with `rateLimitPerMinute=10` on three
> replicas, 18 concurrent requests (6 per replica) were **all accepted (18/18, zero 429)** and no
> `jairouter:ratelimit:*` keys appeared in Redis; on a single replica the same key returned `[200×9, 429×5]`.
> Neither the auth chain nor the ledger judges the minute rate any more; the ledger only covers hour/day/month.

**Since v3.8.6 the global / service / instance / rule level limiters follow the same switch** (#1114):
with it on they also write to Redis, so the allowed volume equals the configured value instead of
`configured value × replicas`; with it off each pod keeps its own. What is still not wired is persisting the
**local limiter state** (`RateLimiterStatePersistenceAdapter` only knows the local implementation) — that is a
restart-recovery capability, unrelated to the counting semantics.

So, for a multi-replica deployment with the switch off:

> the effective allowed volume for one client is roughly `configured value × replica count`, window
> resets are per replica, and burst shape depends on which pod a request lands on (equivalent to
> handing each pod its own full bucket).

**Current decision for the client dimension: fix the key dimension before relying on counting.** With a
meaningless key, distributed counting would be correct arithmetic over garbage: in a cluster with no
L7 ingress, `remoteAddress` is the **node IP**, not the real client IP — counting by IP means counting
by noise, either merging a whole node into one client or, behind a proxy, merging everything into the
gateway.

**Status of that decision (v3.5.2, #623)**: the call site is wired now, but the key-dimension problem is not
solved — which is why every bundled configuration keeps `client-ip-enable` at `false` and operators must opt in
deliberately once the topology provides real client IPs.

### Configuration

```yaml
model:
  rate-limit:
    client-ip-enable: false         # off by default; enable only when real client IPs reach the pod
    key-dimension: "client-ip"      # client-ip (default) / api-key / tenant
```

How each dimension resolves, and what happens when its value is missing:

| Dimension | Key value | When the value is missing |
|---|---|---|
| `client-ip` | client IP | treated as unavailable → that level is skipped, with a warning |
| `api-key` | caller API key ID | **falls back to the client IP, with a warning** (config does not match traffic) |
| `tenant` | API key ID, falling back to client IP | the fallback is by design, no warning |

**Fallback is explicit, not a silent pass**: limiting still applies after a fallback, just at IP
granularity; only when both the dimension value and the fallback are missing is that level skipped,
and then with a WARN log. Cache keys carry the dimension prefix, so switching dimensions does not
reuse the previous dimension's limiter state.

The `ip-hash` load balancer still falls back to random selection when no client IP is available (there
is no instance to pick otherwise), but that fallback now emits both a WARN log and a
`recordLoadBalancer(..., "random-fallback-no-client-ip")` metric — previously it was only a log, so
operators could not see "affinity is nominal" from metrics.

### Cross-replica counting (optional)

With `jairouter.ratelimit.distributed.enabled=true`, rate-limit counters live in Redis and every replica
shares one counter — allowed volume equals the configured value instead of `configured value × replicas`.

**The switch covers every rate-limit path**: end-user rate limiting (gated by
`jairouter.ratelimit.end-user.enabled`, off by default), per-API-key minute limiting (gated by
`jairouter.ratelimit.api-key.enabled`, on by default since v3.8.6), client-dimension limiting (wired
since v3.5.2, disabled in every bundled configuration), and the global / service / instance / rule level
limiters (v3.8.6, see #1114). With the switch off, all of them fall back to a bounded local counter, so each
replica counts on its own.

- **Atomic Lua**: `INCR` → set the TTL on first write → on overflow `DECR` the counter back and return a
  rejection from the same script, so concurrent replicas cannot over-issue.
- **fail-open**: when Redis is unavailable (connection failure/timeout) requests are allowed with a
  warning — rejecting everything is worse than relaxing the limit, matching the quota side's
  `degradeToLocal`. Set
  `jairouter.ratelimit.distributed.fail-closed-on-store-error: true` if you would rather reject
  than let traffic through during a store outage (default `false`, keeping the behavior above).
- **Bounded blocking**: the timeout defaults to 50ms and does not stall the Netty event loop.
- Counters carry a TTL and expire on their own, so no cleanup job is needed.
- With the switch off, a bounded local counter is used (Caffeine; entry cap comes from `local-cache-size`),
  so each replica counts on its own.

### Two semantic differences once distributed counting is on

- **`capacity` no longer applies**: the local implementation is a token bucket and allows a `capacity`-sized
  initial burst; the Redis path is a one-second sliding window and only honours `rate`. Turning distributed
  counting on flattens bursts and makes the cap accurate — a deliberate trade-off so that multi-replica
  deployments get a predictable global limit.
- **Local limiter state persistence does not cover the Redis path**: `RateLimiterStatePersistenceAdapter`
  only reads and writes the local bucket state, so restart recovery applies to deployments **without**
  distributed counting; Redis-side counters expire via their own TTL and need no cleanup job.

## Cross-replica real-time event broadcast

The routing-monitor and circuit-breaker-monitor WebSockets take their events from **in-process runtime
callbacks** (routing decisions, breaker state changes). With multiple replicas, a client only ever sees
the events of the replica it is connected to — the monitoring panel then **silently misses events**:
not an error, just incomplete data that looks normal.

With `jairouter.cluster.events.enabled` on, an event produced on one replica is broadcast to the whole
cluster over Redis pub/sub, and every replica merges what it receives into its own WebSocket stream:

- **Loopback filtering**: messages carry the source replica id, and a replica does not re-distribute its
  own events — the local sink already delivered them, and without this filter clients would see
  duplicates.
- **Degradation**: when the Redis connection is unavailable the bus warns once and degrades to
  "this replica only", without blocking startup — an observability feature must not stop the service.
- **Self-healing**: on subscription failure (Redis restart, network blip) it retries with backoff and
  re-subscribes automatically, no application restart needed.
- Each logical channel shares a single Redis subscription, so it does not multiply with client count.

**The health-status SSE is deliberately not broadcast**: its data comes from the shared database
(`ServiceInstanceRepository`) and a snapshot is generated every 5 seconds, so every replica already
serves the same data; broadcasting would only duplicate pushes. The only multi-replica difference is
that a proactive change notification may lag by up to one snapshot period (5 seconds).

Configuration:

```yaml
jairouter:
  cluster:
    events:
      enabled: true      # default false: single-replica deployments need no cross-replica broadcast
```

## Cluster member discovery and visibility (v3.8.6+)

In a multi-replica deployment each replica keeps a **member record** in shared storage, so operators can
see at a glance how many replicas exist, which are online, and which are behind on configuration:

```yaml
jairouter:
  cluster:
    mode: auto                 # auto / standalone / cluster
    advertise-url: ""          # optional: this replica's reachable address, defaults to http://<hostname>:<server.port>
    heartbeat-interval-ms: 5000
    ttl-seconds: 15            # no renewal within this window means the member is gone
    member-store: redis        # redis / db
```

- **Zero cost in standalone mode**: under `mode=auto` the decision uses `replicas>1` or
  `KUBERNETES_SERVICE_HOST`/`POD_NAME`; a standalone verdict means the heartbeat thread and the member
  store never start working, so an extra deployment shape costs no background overhead.
- **Where the member table lives**: Redis by default (`SET ... EX ttl` renewed every
  `heartbeat-interval-ms` — lease semantics, no cleanup job). With `member-store: db` it uses a
  PostgreSQL table plus a cleanup job, for deployments that only provide PostgreSQL.
- **`advertise-url` is worth setting explicitly**: under container bridge networking `hostname:port` is
  not reachable from outside, and Kubernetes pod IPs change across restarts. Other replicas and the
  `sla` toolchain reach this replica through it.
- **Status endpoint**: `GET /api/cluster/status` (permission `config:cluster:read`) returns `mode`,
  `modeSource`, `self`, `clusterConfigVersion`, `summary{total,online,suspect,staleReplicas}` and
  `members[]` (each with `displayName` / `advertiseUrl` / `startedAt` / `configVersion` /
  `instanceCount` / `healthyInstances` / `buildVersion` / `lastSeen`). In standalone mode it returns
  `mode: "standalone"` with an empty member list.
- **Console**: the "Platform Settings → Cluster Settings" page shows the member table and config-sync parameters,
  backed by `/api/config/cluster` (permissions `config:cluster:read` / `config:cluster:write`).

The default member TTL is 15 seconds (three heartbeat periods). After a replica is `kill -9`ed it
disappears from the member table within 15 seconds; the page marks a member whose last renewal is older
than two heartbeat periods as suspected offline (yellow) instead of dropping it immediately.

## Shared upstream health across replicas (v3.8.6+)

By default every replica judges upstream instance health **on its own**: replica A may consider an
instance down while replica B still considers it healthy, so the same instance gets opposite routing
decisions at the same moment. With health sharing enabled, each replica publishes its per-instance
verdict to shared storage and routing merges them according to the configured semantics:

```yaml
jairouter:
  cluster:
    health-sharing:
      enabled: false           # default off: a single replica needs no sharing
      mode: quorum             # local / shared / quorum
      tolerance-count: 1       # under quorum, how many replicas must see it healthy
      grace-seconds: 30        # freshness window for the shared view
```

| Mode | Semantics |
|---|---|
| `local` | Only the local verdict (equivalent to disabled) |
| `shared` | Use the shared view while it is fresh; fall back to local otherwise |
| `quorum` | A healthy local verdict wins; otherwise require at least `tolerance-count` healthy replicas in the shared view |

**Failure semantics**: if the shared view cannot be read, routing falls back to the local verdict and
only logs at debug level.

## Configuration change timing contract (v3.8.6+)

When a management API call modifies service instances or routing rules, the configuration is written to
shared storage as a **new version**. v3.8.6 adds **cross-replica sync**:

```yaml
jairouter:
  cluster:
    config-sync:
      enabled: true            # default on
      poll-interval-ms: 5000   # how often each replica polls the shared version
      event-bus-enabled: true  # also notify over Redis pub/sub (requires cluster.events.enabled=true)
```

- **The replica that made the change**: effective immediately (local reload after saving).
- **Every other replica**: picks up the advanced version within one `poll-interval-ms` and reloads;
  with `event-bus-enabled` and `cluster.events.enabled=true` this is usually sub-second.
- **Version source**: the configuration `version` column in shared storage (one `max` read per round,
  so the cost is negligible).
- **Version allocation**: `config_sequences` plus CAS keeps versions unique across replicas (v3.8.6,
  #1135).
- Single-replica deployments are unaffected: the switch is on by default, but a poll that sees an
  unchanged version does nothing.

## Known gaps

The following are **known semantic limits rather than defects** (#1263); multi-replica deployments should be aware:

- **Permission cache invalidation does not actively propagate across pods.** The
  `RolePermissionService` cache (`Caffeine`, 5-minute write expiry) is invalidated only in the local
  process, so role changes take up to 5 minutes to converge — a **bounded** limit, recorded here
  deliberately. The API key cache is now covered by the scheduled refresh above (same bound).
- **Each replica runs DDL itself.** Flyway migrations run on each replica at startup and Flyway takes
  its own lock for concurrent runs; for cross-version upgrades it is still best to let one replica
  finish migrating before rolling the rest.
- **Un-blacklisting a JWT takes up to 1 hour to spread.** Blacklisting is read from Redis on every
  request, so it is immediate on all replicas; but the "not blacklisted" verdict carries an in-process
  negative cache with a hard-coded TTL, and `removeFromBlacklist` only clears the local copy. After
  replica A un-blacklists a token, replica B may keep rejecting it for up to an hour. Restart that
  replica (or wait for the negative cache to expire) if you need it immediately.
- **Blacklist storage failures default to allow.** `jairouter.security.jwt.blacklist-fail-closed-when-unavailable`
  is `false` by default, so when Redis is down every replica accepts tokens that were blacklisted.
  Set it to `true` if you would rather reject everything while the store is unavailable.
- **Circuit breaker state and adaptive thresholds are per replica.** Each replica keeps its own state
  machine, so the effective failure threshold with N replicas is N times the single-replica value.
  Persisted snapshots are for the console only and are not restored at startup.
- **Metric export carries no `instance` label.** With `monitoring.metrics.export.http.enabled` on, N
  replicas pushing the same metric names overwrite each other. Prefer Prometheus scrape mode (labels
  come from the scrape target) over push mode in multi-replica deployments.
