# Single-Node Deployment: Local State, Persistence, and Backup

> Applies to deployments where **exactly one JAiRouter application process serves all traffic**,
> whether it runs as a jar, a Docker container, a virtual machine, or a single-replica Kubernetes
> workload. If two or more JAiRouter processes serve traffic at the same time, read
> [Multi-Replica Deployment](multi-replica.md) instead.

Single-node is the repository default and the starting point for local development, testing, and
small deployments: it starts without external state services, and authentication, rate limiting,
and caches use local implementations. It is **not** automatically highly available just because a
database is configured, and it will not become multi-replica simply by increasing a replica count.
This page describes what a single node actually depends on, what survives a restart, and when you
must move to multiple replicas.

## Choose the deployment shape first

The deciding factor is "how many JAiRouter processes serve requests simultaneously and own their
own runtime state", not the number of users, models, or Compose files in the repository.

| Your situation | Choice | Baseline |
|---|---|---|
| Local development, automated tests, demos | Single node + `dev` | Set the `dev` profile explicitly; it includes test API keys, the H2 console, and relaxed rate limits, so do not copy it into production |
| One production process on one machine; maintenance windows and host-loss recovery are acceptable | Single node + `prod` | All mutable data must be on durable disk; use external PostgreSQL if the disk is not reliable |
| One node, but business data must not disappear with the host | Single node + `prod` + external PostgreSQL | Still one application process; H2 is no longer the database, and database backup handles recovery |
| Two or more processes serve traffic, load balancing, zero-downtime rolling updates | [Multi-Replica Deployment](multi-replica.md) | Shared PostgreSQL and Redis, the same `JWT_SECRET`, and each shared-state switch enabled explicitly |

A few boundaries are easy to miss:

- **`dev` and `prod` are startup profiles, not deployment topologies.** Use `prod` for a
  single-node production process. The application configuration does not enable `prod` by default,
  so set `SPRING_PROFILES_ACTIVE=prod` explicitly (the official image already starts with `prod`).
- **Compose `--scale`, Kubernetes `replicas: 2`, HPA, and blue-green overlap can all create
  multiple replicas.** Once a second process receives production traffic, it needs shared state.
- **A single node with external PostgreSQL is still a single node.** It improves data durability,
  not application-level availability; only externalizing the database does not require Redis
  shared-state switches.
- **A single-node production deployment must supply its secrets.** The `prod` startup gate requires
  `JWT_SECRET` and `INITIAL_ADMIN_PASSWORD`. Do not use the built-in test keys or development
  default password from `dev`. `INITIAL_ADMIN_PASSWORD` only seeds accounts in an empty database;
  changing the environment variable later does not reset an existing account, so use the console
  to change its password.

A minimal production environment for a single node looks like this. Values in angle brackets come
from your secret manager or deployment platform and must not be committed to the repository:

```bash
SPRING_PROFILES_ACTIVE=prod
JWT_SECRET=<at-least-32-random-characters>
INITIAL_ADMIN_PASSWORD=<strong-first-login-password>
# Optional but recommended: external PostgreSQL. Without it, H2 uses the local file described below.
DATABASE_URL=jdbc:postgresql://<host>:5432/<database>
DATABASE_USERNAME=<database-user>
DATABASE_PASSWORD=<database-password>
```

See [Database Deployment](database.md) for PostgreSQL connectivity, credentials, the connection
pool, and migrations, and [Production Environment](production.md) for the production startup gate
and reduced exposure.

## What a single node depends on by default

The table describes behavior **without enabling extra switches**. It also explains why a single
node does not need the cross-replica settings.

| Area | Single-node default | Operational meaning |
|---|---|---|
| Relational data | Spring Data JPA uses the datasource; the default is the H2 file `./data/jairouter`, and `DATABASE_URL` can point to PostgreSQL | Business data lives in the database. Relative paths resolve from the **process working directory**, so containers must mount a persistent volume rather than rely on their writable layer |
| Database connection pool | HikariCP defaults: maximum 10, minimum idle 2, 30-second acquisition timeout, 30-minute maximum lifetime | One process has one pool. Size it together with concurrent management requests, scheduled tasks, and the database's `max_connections` |
| API key validation cache | One in-memory image per process; a refresh from the database every 60 seconds is enabled by default (`jairouter.security.api-key.cache-refresh-interval-seconds: 60`) | The cache can be rebuilt from the database; after a configuration change or restart it recovers the database contents. Do not treat the 60-second refresh as cross-replica invalidation |
| Rate-limit counting | Bounded local counters; `jairouter.ratelimit.distributed.enabled` defaults to `false` | Limits apply to this single instance and are not multiplied by replicas. Sliding-window counters are not preserved across restarts; a restart starts from the initial window |
| Quota ledger | `jairouter.quota.enabled` is off by default. When enabled without distributed counting it uses local counters and periodic database snapshots (60 seconds by default), plus a flush on graceful shutdown | One instance has a consistent view without Redis. Abnormal termination may lose increments not yet flushed; local memory must not be the only ledger |
| JWT | JWT persistence defaults to off, as does the Redis blacklist; a single node can use its local implementation | You do not need to enable `*.redis.enabled` for a single node. Keep the `JWT_SECRET` that signs and verifies tokens stable; changing it invalidates existing tokens |
| Semantic cache | The master switch is off by default. When enabled with `jairouter.semantic-cache.redis.enabled=false`, entries stay in process memory | Restart clears them. A single node does not need Redis; the cache only affects hit rate, not model results |
| Scheduled tasks | Each process runs each scheduled task once. The cross-replica lock is enabled by default, but without a Redis client it is equivalent to immediate execution on a single instance | While only one process exists, cleanup, inspection, and budget checks run once; do not rely on this default to run multiple processes in parallel |
| Cluster events and membership | Routing and circuit-breaker event broadcast defaults to off; a single node starts no member heartbeat; health sharing defaults to off | The console sees only this process or shared database data. No Redis pub/sub or membership table is needed |
| Usage and cost records | `token_usage` and call history are stored in the database; cost reports and budgets are calculated from durable usage | A single node does not treat cost reporting as "one counter per replica", but still needs database backups and attention to report truncation limits |

Default datasource and HikariCP values live in
`src/main/resources/config/config-service/core.yml`; API key cache settings live in
`src/main/resources/config/auth/api-key.yml`; cluster switches and self-check defaults live in
`src/main/resources/config/common/cluster.yml`.

### Limits of the local implementations

- **An H2 file is a single-process database.** Two processes or Pods must not treat one H2 file as
  a shared database. The same directory may fail to start because of file locking; separate
  directories produce separate copies of the data, which shows up as random 401 responses, missing
  configuration, or mismatched statistics.
- **Adding processes does not make local state shared automatically.** From two local processes
  onward, JWT blacklisting, quotas, rate limiting, semantic caching, state persistence, and
  scheduled-task locks no longer satisfy the single-node assumption. Follow
  [Multi-Replica Deployment](multi-replica.md) instead of raising the replica count alone.
- **API keys are authoritative in the database.** Refreshing the cache lets each process catch up
  with the database; it is independent of the Redis switch. Keep the default refresh enabled on a
  single node too.
- **Declare a single-node deployment explicitly.** `jairouter.cluster.replicas=0` means unknown by
  default. Kubernetes-injected `KUBERNETES_SERVICE_HOST` or `POD_NAME` makes it report multiple
  replicas. For one Pod, set `JAIROUTER_REPLICAS=1` so the self-check recognizes single-node mode
  and skips shared-state warnings.

## Restart, backup, and recovery

Starting, upgrading, and recovering a single node is a **single-writer** operation by default:
stop the old process, work with the data, then start the new process. Single-replica zero-downtime
upgrades are not provided. If the old and new processes serve traffic at the same time, they are
multiple replicas and must satisfy the shared-state prerequisites first.

### Default H2 file

1. **Stop the application gracefully** so it finishes database writes. Do not copy a live
   `*.mv.db` file as if it were an ordinary file. For a hot backup, use H2's native online backup
   or a consistent storage snapshot, and verify that it restores.
2. Back up the **entire data directory** (the `./data` directory by default, with the database file
   prefix `./data/jairouter`; not just the main file), together with external configuration, the log directory (`prod` defaults
   to `logs/jairouter-prod.log`), and deployment secrets.
3. Restore into a clean directory and give the runtime user read/write access. Confirm that the
   process working directory, volume mount, and deployment match the original; otherwise the
   relative H2 path may point at another empty database.
4. Keep the original `JWT_SECRET`, database credentials, and initial administrator setup. After
   recovery, verify login, API key calls, token usage and cost records, routing rules, and budget
   configuration before returning traffic.

### External PostgreSQL

Use the database's native physical or logical backup and restore tools (for example
`pg_dump` / `pg_restore`, or the consistent backup service of a managed database) and rehearse
restores against your recovery point objective. Flyway runs database migrations when the
application starts; before upgrading, take a restorable backup and prove that it restores into
the same database version. The database is the source of truth, so application containers can be
stateless, but one application process still does not provide process-level high availability.

### Upgrade and rollback checks

- Before: confirm the latest H2 or PostgreSQL backup, configuration revision, secret validity, and
  free disk space.
- During: stop the old process, apply the new image/configuration, start it, and inspect startup
  logs, `/actuator/health`, and database migration results.
- After: verify an administrator login, a model call, usage persistence, and the next execution of
  budget or cleanup tasks.
- Rollback is not just replacing the jar: migrations and configuration may already have moved
  forward. Return to the **matching** application version, database backup, and configuration
  snapshot from before the upgrade. Whether a database migration can be downgraded in place
  depends on the migration; prefer restoring the backup.

## Capacity, single points of failure, and monitoring

A single node is bounded by one process, one local database file or database pool, and one
outbound network path. Scaling is not just a larger replica count: identify whether the bottleneck
is the JVM or event loop, H2 write locking, the database pool, disk, network, or upstream quota.
Default H2 is suitable for light use; when write pressure or reliability requirements grow, move
the database to PostgreSQL and then expand the application to multiple replicas. Do not estimate
multi-replica capacity, quotas, or cache hit rates by multiplying single-node values by the
replica count, and do not divide single-node values by a replica count either.

Monitor at least:

- process liveness and restart count, `/actuator/health`, and JVM memory, threads, and event loops.
  The production profile exposes `health,info,prometheus,threaddump`. `health` (including its
  sub-paths) and `info` allow anonymous access. `prometheus` requires the `ADMIN` role by default
  unless `jairouter.security.prometheus-public=true` explicitly permits anonymous access. The
  other `/actuator/**` endpoints require `ADMIN`;
- request volume, error rate, P50/P95/P99 latency, upstream timeouts, 429/503 responses, and
  circuit-breaker openings;
- HikariCP active and waiting connections versus the database connection limit, and free space
  for H2 data, logs, and backups;
- token usage, cost-budget state, unpriced calls, and the truncation marker on scoped reports;
- backup success, the last restore drill, and the manual takeover steps for host failure.

A single node provides no automatic process failover, cross-host replication, or automatic leader
election, and it includes no built-in Raft or consensus. The current 3.x roadmap describes
multi-replica operation over shared PostgreSQL and Redis; that does not make PostgreSQL or Redis
automatically highly available either. If unattended failover is required, evaluate it as a
separate high-availability design rather than assuming it from single-node deployment.

## Moving from single node to multiple replicas

Migration changes who owns state; it is not just changing a replica count:

1. Move the authoritative database from H2 to PostgreSQL reachable by every replica (the per-table
   steps are in [Database Deployment](database.md#migrating-data-from-h2-to-postgresql)), and
   verify consistency, backup, and restore.
2. Prepare shared Redis and configure common `spring.data.redis.*` settings (or `REDIS_*`
   environment variables).
3. First make every replica use the same `JWT_SECRET`, then follow the required-settings table in
   [Multi-Replica Deployment](multi-replica.md) to enable JWT blacklisting, JWT persistence, quota,
   state persistence, rate limiting, and semantic caching as applicable. Declare the replica count.
4. Review health probes, load balancing, session affinity, and monitoring labels. Make sure no
   replica still points at local H2 or a local cache in place of a shared backend.
5. For rollback, do not simply remove replicas and reuse an old H2 copy: it is behind the shared
   database. Keep the shared backend, or plan an explicit write freeze, database snapshot, and
   recovery window.

When two or more processes must operate as one service, return to
[Multi-Replica Deployment](multi-replica.md) and check every item instead of relying on
single-node defaults.
