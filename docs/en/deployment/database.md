# Database Deployment

JAiRouter uses an **embedded H2 database** by default, which is suitable for single-instance deployments and development. As soon as you need **multiple replicas (`replicas > 1`)**, you must switch to an **external shared database** — this page explains how to connect to PostgreSQL.

## Why multiple replicas require an external database

An H2 single-file database can be **opened by only one process at a time**. Measured (H2 2.3.232, URL parameters identical to the default configuration, two JVM processes opening the same file concurrently):

```
[B] 失败: org.h2.jdbc.JdbcSQLNonTransientConnectionException:
    Database may be already in use: ".../data/jairouter.mv.db".
    Possible solutions: close all other connection(s); use the server mode [90020-232]
```

As a result, both mounting strategies are broken with multiple replicas:

| Mounting strategy | Actual behavior |
|---|---|
| Multiple pods share one volume (`ReadWriteMany`) | The 2nd and 3rd pods **cannot open the database** ⇒ start-up fails, crash loop |
| Each pod has its own volume | Each pod holds its own copy ⇒ users / accounts / API keys / role permissions diverge ⇒ **random 401s as requests round-robin** |

> If the shared volume sits on NFS, the risk **may** escalate from a clean failure to concurrent-write corruption (NFS locking semantics are unreliable). This point was not measured.

**Conclusion**: without an external shared database, `replicas` must stay at `1`. See issue #160.

## Prerequisites

| Item | Requirement |
|---|---|
| PostgreSQL | 12 or newer (the automated tests run against `postgres:16-alpine`) |
| JDBC driver | `org.postgresql:postgresql` is bundled with the distribution — nothing extra to install |
| Database account privileges | `CONNECT`, plus `USAGE` and `CREATE` on the target schema (Flyway needs them to create tables and indexes and to maintain `flyway_schema_history`) |
| Character set | UTF-8 (default) |

## Configuration

The data source is externalized through three environment variables, and the **defaults still point at H2**, so behavior is unchanged when they are not set:

```yaml
# config/config-service/core.yml
spring:
  datasource:
    url: ${DATABASE_URL:jdbc:h2:file:./data/jairouter;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE}
    username: ${DATABASE_USERNAME:sa}
    password: ${DATABASE_PASSWORD:}
```

To connect to PostgreSQL:

```bash
export DATABASE_URL="jdbc:postgresql://pg.internal:5432/jairouter"
export DATABASE_USERNAME="jairouter"
export DATABASE_PASSWORD="<strong-password>"
```

Notes:

- **Do not set `spring.jpa.properties.hibernate.dialect`.** The dialect is auto-detected by Hibernate from the connection; hardcoding it is silently carried over when you switch databases, producing wrong DDL with hard-to-diagnose errors.
- The driver needs no explicit declaration (`driver-class-name` was removed); Spring infers it from the URL prefix.
- The database must be **created beforehand** (`CREATE DATABASE jairouter;`). The application only creates tables.

### Connection pool

The pool size is now stated explicitly in `src/main/resources/config/config-service/core.yml` (10, the same as the HikariCP default). Stating it matters twice: it shows up in the configuration surface, and `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` can override it, instead of it being an invisible implicit default.

```yaml
spring:
  datasource:
    hikari:
      maximum-pool-size: 10       # with replicas: replicas x this value < PostgreSQL max_connections
      minimum-idle: 2
      connection-timeout: 30000
      max-lifetime: 1800000
```

**What was measured (2026-11-01, H2 file database plus a mock upstream; method in the performance troubleshooting page)**: raising the pool from 10 to 32 did not raise throughput (384.7 to 368.6 RPS) and made p99 worse (1.2 s to 2.6 s). At pool size 10, `hikaricp_connections_pending` peaked at 72, so write concurrency is genuinely high, but **a bigger pool is not the same as more speed**: the queue comes from the per-request fixed cost (three database writes plus serialization plus metric recording), not from the connection count.

=> Recommendation: budget against PostgreSQL's `max_connections` first (with replicas, `replicas x maximum-pool-size` must leave headroom for operational connections), then re-measure against a real database. **These numbers have not been re-measured on PostgreSQL**; the repository baseline runs on H2.
## Cross-database caveats

The following two differences between H2 and PostgreSQL are real and were verified by automated tests against a real PostgreSQL instance.

### Index and constraint names are schema-scoped

In PostgreSQL, tables, indexes, sequences, and views **share one schema-wide namespace**, whereas index names are **table-scoped** in H2 / MySQL. Two different tables therefore **cannot use the same index name**:

```
ERROR: relation "idx_audit_timestamp" already exists
```

When this happens, Hibernate **only logs a WARN and continues**, so the **index is silently dropped** — functionality is unaffected, but the related queries lose their index and get slower. Three historical duplicates (`idx_audit_*`, `idx_instance_id`) have been fixed, and automated tests now guard both name uniqueness and the actual existence of indexes.

When adding `@Index` to a new entity, keep the name **globally unique** and prefer a table prefix (for example `idx_cb_metrics_instance_id`).

### Physical type convention for the JSON columns (`tags` / `headers`)

`tags` / `headers` on `service_instance` use JSON mapping (`@JdbcTypeCode(SqlTypes.JSON)`) and the entity **no longer hard-codes `columnDefinition`**: the physical type is left to the dialect — PostgreSQL creates **`jsonb`** (measured: `information_schema.columns.udt_name = jsonb`), H2 / MySQL use their own `json` type, and read/write works.

Physical-type consistency for those columns is now guaranteed by a **versioned migration**: on PostgreSQL, `db/migration/postgres/V2__legacy_convergence.sql` **converges** columns that earlier migrations had added as `TEXT` / `CLOB` into `jsonb`, so both database origins end up on one physical type (the original divergence is issue #190). H2 never had that divergence — a legacy H2 database already stores `tags` / `headers` as `json`, matching the entity — so there is nothing to converge there.

> Check a database's actual types:
> `SELECT udt_name FROM information_schema.columns WHERE table_name = 'service_instance' AND column_name IN ('tags', 'headers');`

## Versioned schema migrations (Flyway)

Table creation is owned by **Flyway** on **both** the PostgreSQL and the H2 path (issues #191 / #192). **No extra switch is needed**: the application picks the script set from the dialect of the data source URL, see `FlywayDialectEnvironmentPostProcessor`.

| Data source | Flyway | Script location | `ddl-auto` | Who creates tables |
|---|---|---|---|---|
| `jdbc:postgresql://…` | enabled | `classpath:db/migration/postgres` | `validate` | Flyway |
| H2 (default / `DATABASE_URL` unset) | enabled | `classpath:db/migration/h2` | `none` | Flyway |

The decision is keyed on the URL rather than on a profile because which database this project connects to is decided solely by `DATABASE_URL`: the same `prod` profile may point at H2 or at PostgreSQL. Both dialects get `spring.flyway.enabled=true`, `baseline-on-migrate=true` and `baseline-version=<latest script version in that dialect's directory>`; `ddl-auto` is overridden to `validate` for PostgreSQL and `none` for H2 (why H2 cannot use `validate` is explained at the end of this section, "Why H2 uses `none`").

Each dialect has its own script set because the physical types differ (H2 uses `json` / `TEXT` / `enum`, PostgreSQL uses `jsonb` / `TEXT` / `varchar` + check): **an entity change needs a script on both sides**.

### The baseline (`V1__baseline.sql`)

Each dialect's `V1__baseline.sql` is the **complete schema of the entity model at the time the baseline was created**, produced by Hibernate's schema export (not hand-written DDL); later model changes are applied by the versioned scripts from `V2__…` onward (currently 31 versions in total), so the final schema matches the entities — which is the precondition for `validate` to pass on PostgreSQL.

- **Empty database**: Flyway runs all migration scripts from `V1` onward in order (currently `V1`–`V31`, 31 versions; more may follow), recording one history row per script with `type = SQL`, `success = true`.
- **Existing database** (tables present, no `flyway_schema_history`): `baseline-on-migrate=true` records it **as a baseline at the latest script version** (`baseline-version` is the latest version found, currently `31`; history row `type = BASELINE`) and **replays no historical scripts**; the database contents are left untouched. New scripts with a higher version still run normally.

**⚠️ Trade-off (#1046)**: an existing database that has tables and no migration history but is actually behind will also be treated as latest and not repaired automatically; compare the schema and rebuild or add migrations manually.

> The historical `V2` / `V3` scripts were deleted as part of #191. The reason is checkable: nothing referenced them, and `V2` was going to add five columns to `service_instance` that **no longer exist in the current model** (the rate-limit and circuit-breaker fields are now separate `instance_rate_limit` / `instance_circuit_breaker` tables).

### Legacy convergence (`V2__legacy_convergence.sql`, both dialects)

Before this change, compatibility patching for existing databases was done by two **start-up** Java components (adding missing columns, converging the JSON columns, and making `security_blacklist.expires_at` nullable). Both ran **after** Hibernate built the `EntityManagerFactory` — and that is exactly where `validate` runs — so a database with missing columns used to fail at start-up before the patches ever got a chance. **Those two components were deleted in #192**; their semantics moved into the versioned scripts, which run *before* Hibernate — strictly safer.

- **Empty database**: `V1` has already created everything, so every step of `V2` is a no-op.
- **Databases with Flyway history below version 2**: `V2` adds the missing columns and converges the JSON columns to `jsonb` on PostgreSQL; `validate` then passes.
- ⚠️ Since #1046 `baseline-version` is the latest script version: a database **with tables but no `flyway_schema_history`** is recorded as the latest baseline and `V2` (like all historical scripts) does not run. If such a legacy database is actually missing columns or still uses `text`, compare the schema and handle it manually (see the baseline trade-off above).
- Every statement in both scripts is idempotent, so re-running is safe.

> Version-number note: this `V2__legacy_convergence.sql` only shares a number with the deleted historical script `V2__add_rate_limit_circuit_breaker_fields.sql`; the contents are unrelated.
>
> Verify a converged legacy database (PostgreSQL):
> `SELECT column_name, udt_name FROM information_schema.columns WHERE table_name = 'service_instance' AND column_name IN ('tags', 'headers');`
> Both columns should now be `jsonb`.

### Why H2 uses `none` (not `validate`)

Measured on H2 2.3.232 + Hibernate 6.6: the application's default URL carries `DATABASE_TO_UPPER=FALSE`, so objects are created in **lower case** (`PUBLIC.api_call_history`), while Hibernate's schema validation looks the schema name up in the JDBC metadata with the other casing and therefore always reports `Schema-validation: missing table …`. A JDBC-metadata probe confirms it: `getTables(cat, 'PUBLIC', …)` hits, `'public'` misses, and neither `default_schema=PUBLIC` nor `jdbc_metadata_extraction_strategy=grouped` fixes it. The same scripts do work under H2's **default** case mode (measured: migration + validation + start-up, exit code 0), but switching to it would invalidate every existing lower-case H2 database and force a rebuild — a breaking change this step does not take.

`update` is no longer kept either (#1037): table creation is fully owned by Flyway, while `update` re-issues `CREATE TABLE` for every table on the second start of the same database and is rejected by H2 with `already exists`, flooding the log with a dozen WARN stack traces. H2 therefore has `ddl-auto` overridden to `none` while Flyway is enabled; only when Flyway is explicitly disabled (such as the test `application-test.yml` with `create-drop`) does the previous behaviour remain.

> ⚠️ Known limitation (unchanged from before): if a pre-v2.9.7 H2 database had its `tags` column added as `CLOB`, H2 cannot convert it to `json` in place and `V2` will not repair it (the former Java component only logged a WARN on H2 as well). Delete the H2 database file and let it be recreated.

### Writing a new migration

- Published scripts must **never be edited** (Flyway verifies checksums); add the next version number on **both** sides for schema changes (currently the latest is `V31`, so the next is `V32__…`).
- Scripts target their own dialect (PostgreSQL uses `jsonb` / `generated by default as identity`; H2 uses `json` / `TEXT` / `enum`).
- Concurrency: Flyway takes its own lock on `flyway_schema_history`, so when several instances start at once only one performs the migration and the others wait — already safer than every pod running DDL. Even so, having a **Kubernetes Job run the migration first** and letting application pods only `validate` is preferable (see `kubernetes.md`).

## Migrating data from H2 to PostgreSQL

> ⚠️ **These steps have not been verified end-to-end against real production data.** Rehearse against a copy and verify row counts per table.

1. **Create the schema on PostgreSQL first**: start the application once with a `DATABASE_URL` pointing at PostgreSQL — Flyway runs all migration scripts from `V1` and creates the tables — then stop it.

2. **Export each table as CSV from H2** (run on the H2 side):

   ```sql
   CALL CSVWRITE('/tmp/export/api_call_history.csv', 'SELECT * FROM api_call_history');
   ```

3. **Import into PostgreSQL**:

   ```bash
   psql -h pg.internal -U jairouter -d jairouter \
     -c "\copy api_call_history FROM '/tmp/export/api_call_history.csv' CSV HEADER"
   ```

4. **Fix the identity sequences** (critical and easy to miss). The ID columns use `IDENTITY`, and bulk loading does **not** advance the underlying sequence, so later inserts collide with primary keys:

   ```sql
   SELECT setval(pg_get_serial_sequence('api_call_history', 'id'),
                 COALESCE((SELECT MAX(id) FROM api_call_history), 1));
   ```

   Run this for **every** table with an auto-incrementing primary key.

5. **Verify**: compare row counts between H2 and PostgreSQL for each table, and spot-check that key entities (accounts, API keys, role permissions) read back correctly.

## Verifying the connection took effect

1. **Check the start-up log**: the data source URL should be `jdbc:postgresql://…`. If it is still `jdbc:h2:file:…`, `DATABASE_URL` was not picked up.
2. **List the tables**:

   ```sql
   SELECT table_name FROM information_schema.tables
   WHERE table_schema = 'public' ORDER BY table_name;
   ```

   You should see 32 application tables (plus Flyway's own `flyway_schema_history`).
3. **Confirm the migration ran and recorded no failure**:

   ```sql
   SELECT version, description, type, success FROM flyway_schema_history ORDER BY installed_rank;
   ```

   A fresh database should show 31 rows `V1`–`V31` (`type = SQL`, `success = t`); an existing database (tables present, no history) should show one `BASELINE` row whose `version` is the latest script version (currently `31`), with `type = BASELINE` and `success = t`.
4. **Check the indexes are complete** (related to the namespace trap above):

   ```sql
   SELECT indexname FROM pg_indexes WHERE schemaname = 'public' ORDER BY indexname;
   ```

## Automated tests

`PostgresCompatibilityIntegrationTest` verifies cross-database compatibility against a **real PostgreSQL** instance (table creation for every entity, `EXTRACT(HOUR …)`, large TEXT values, JSON columns, IDENTITY keys, `@Modifying` atomic increments, HQL `LIMIT`, index-name uniqueness, and actual index existence).

It is gated by environment variables and the whole class is skipped when they are absent:

```bash
export PG_TEST=true
export PG_TEST_URL="jdbc:postgresql://127.0.0.1:5432/postgres"
export PG_TEST_USERNAME=postgres
export PG_TEST_PASSWORD=postgres
./mvnw test -Dtest=PostgresCompatibilityIntegrationTest
```

CI (`.github/workflows/java-tests.yml`) provides a `postgres:16-alpine` service container, sets the variables above, and includes a "gated tests were not skipped" check — CI fails if that test gets skipped.

> Why not H2's `MODE=PostgreSQL`: the compatibility mode only covers a subset of the syntax and **cannot detect** real differences in dialect functions, column types, or generated DDL — which is exactly where cross-database issues live (for example `FUNCTION('HOUR', …)` works on H2 but there is no such function on PostgreSQL).

## Not covered yet

The following are **out of scope** for the current support and need separate work before scaling horizontally:

- **H2 does not use `ddl-auto: validate`**: see "Why H2 uses `none`" above (with the measured evidence), so schema drift on H2 is not caught at start-up. Enabling it would require accepting a breaking change that invalidates every existing lower-case H2 database.
- **A pre-v2.9.7 H2 database whose `tags` column was added as `CLOB`**: H2 cannot convert it to `json` in place, so the database file must be deleted and recreated (unchanged from before).
- Multi-replica Kubernetes artifacts for production (manifests / Helm, PodDisruptionBudget, migration jobs): see issue #165.
