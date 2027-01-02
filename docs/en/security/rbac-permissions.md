# RBAC Permission Management

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-09-02
> **Git Commit**: -
> **Author**: Lincoln
<!-- /版本信息 -->

## Overview

Since **v2.9.8**, JAiRouter provides a **data-driven RBAC (role-based access control)** system built around the `module:resource:action` permission code as the single permission atom. It chains **permission code → role → JWT → URL permission matrix → menu** into one complete pipeline:

1. **Permission code**: 88 `module:resource:action` codes (`action` ∈ `read` / `write` / `manage` / `full-content`) drive both backend URL access decisions and frontend menu/route visibility.
2. **Role template**: On startup the system seeds 6 built-in role templates (ADMIN / OPERATOR / USER / VIEWER / SLA_READONLY / SLA_OPERATOR) into the `role_permissions` table — full seeding when the table is empty, and insert-only additive reconcile when it is not (see "Role Templates").
3. **JWT embedding**: After a successful login, the backend resolves permission codes per role from `role_permissions` and writes them into the JWT `permissions` claim (roles stay in the `roles` claim; permission codes carry no `ROLE_` prefix).
4. **URL permission matrix**: `PermissionRuleRegistry` holds 102 `{HTTP method, URL pattern} → permission code` rules, and `PermissionAuthorizationManager` evaluates every `/api/**` request at the gateway layer.
5. **Menu and routing**: the frontend renders menus from `menu.ts` in a data-driven way (currently 7 groups / 35 items / 49 tabs; v2.9.8 had 8 groups / 34 items); `usePermission` filters the menu and the route guard `meta.permissions` blocks unauthorized access.

Core design principles:

- **Data-driven, no method-level annotations**: permission checks for synchronous controllers always go through URL rules; method-level `@PreAuthorize` is forbidden (the RBAC 500 rule — synchronous method annotations do not take effect under the reactive security stack and cause 500 errors).
- **ADMIN bypass**: when a URL rule matches, `ROLE_ADMIN` passes through directly without per-code checks; when a deny decision is required, `ROLE_ADMIN` still short-circuits through.
- **Unmatched endpoints are denied by default (fail-closed)**: `/api/**` endpoints not present in the rule table are governed by the `RbacUnmatchedPolicy` posture, and **the default is `DENY_ALL` (GETs and writes alike are denied; only ADMIN passes)**. The old behavior can be rolled back via configuration — see "Authorization Decision".
- **Explicit exemption list**: endpoints that intentionally carry no URL rule and only require a login are concentrated in `RbacExemptEndpoints`; every exemption must state a written reason, and the coverage self-check reports EXEMPT and MISSING separately.
- **`/v1/**` is independent of this system**: OpenAI-compatible inference endpoints only require authentication and are not part of the permission matrix; service-level access control is handled by **API Key service-type permissions** at the adapter layer. This RBAC system does not affect existing API Key calls.

## Permission Code System

### Format and Semantics

A permission code has the format `module:resource:action`:

| Part | Description | Values |
|------|-------------|--------|
| `module` | Module | `overview` / `config` / `lb` / `cb` / `rl` / `callhistory` / `monitoring` / `tracing` / `security` / `system` / `ai` / `actuator` |
| `resource` | Resource within the module | See the full list below |
| `action` | Operation type | `read` / `write` / `manage` / `view` / `full-content` |

`action` semantics:

| Value | Semantics | Description |
|-------|-----------|-------------|
| `read` | Read-only | View/query operations without any write side effects |
| `write` | Write | Create, update, delete, enable/disable operations; usually paired with the `read` code of the same resource |
| `manage` | Manage | Management operations for sensitive modules (e.g. `security:*:manage`, `system:*:manage`) |
| `view` | View | Historical action suffix; `callhistory:view` has been split into `callhistory:read` + `callhistory:full-content`, so no permission code uses this action today |
| `full-content` | Open content | Permission to decrypt/open sensitive bodies (`callhistory:full-content`); it sits alongside the resource's `:read` code — `read` covers metadata and summaries, `full-content` opens the body itself |

### Full Permission Code List (88)

| Module | Permission code | Description |
|--------|-----------------|-------------|
| overview | `overview:dashboard:read` | Overview dashboard |
| config | `config:services:read` / `config:services:write` | Model service configuration read/write |
| config | `config:instances:read` / `config:instances:write` | Instance configuration read/write |
| config | `config:versions:read` / `config:versions:write` | Configuration version read/write |
| config | `config:persistence:read` / `config:persistence:write` | State persistence read/write |
| config | `config:adapters:read` / `config:adapters:write` | Adapter configuration read/write |
| config | `config:rules:read` / `config:rules:write` | Routing rule configuration read/write |
| config | `config:pools:read` / `config:pools:write` | Resource pool configuration read/write |
| config | `config:circuitbreaker:read` / `config:circuitbreaker:write` | Circuit breaker configuration read/write |
| config | `config:callhistory:read` / `config:callhistory:write` | Call history configuration read/write |
| config | `config:cache:read` / `config:cache:write` | Response cache status query / invalidation (read v2.10.2; write v2.9.10) |
| config | `config:routing:read` / `config:routing:write` | Caller tag header admission config query / update (v3.10.0) |
| config | `config:pricing:read` / `config:pricing:write` | Model price table query / create and delete (v3.10.0) |
| config | `config:quota:read` / `config:quota:write` | Quota ledger configuration read/write |
| config | `config:ratelimit:read` / `config:ratelimit:write` | Rate-limit runtime configuration read/write (API Key level and end-user level switches and thresholds; added in v3.8.6) |
| config | `config:cluster:read` / `config:cluster:write` | Cluster settings read/write (mode, members, sync, health quorum) |
| config | `config:health:read` / `config:health:write` | Health probe settings read/write (endpoints, readiness, JWT/Redis dependencies) |
| config | `config:validation:read` / `config:validation:write` | Configuration validation read/write |
| lb | `lb:monitoring:read` | Load balancer monitoring |
| lb | `lb:config:read` | Load balancer strategy configuration (read; added by `#567`) |
| lb | `lb:config:write` | Load balancer strategy configuration (write) |
| cb | `cb:monitoring:read` | Circuit breaker monitoring |
| cb | `cb:history:read` | Circuit breaker history |
| rl | `rl:monitoring:read` | Rate limiter monitoring |
| callhistory | `callhistory:read` | Call history view (list / statistics / traces / errors / slow calls; no body decryption) |
| callhistory | `callhistory:full-content` | Call history body decryption (FULL-level records only; each decryption is audited as `FULL_CONTENT_ACCESS`) |
| callhistory | `callhistory:self:read` | Own call records only (no body decryption; guaranteed by owner filtering) |
| monitoring | `monitoring:metrics:read` | Metrics monitoring (read) |
| monitoring | `monitoring:metrics:write` | Register/update/delete metrics (write; added by `#455`) |
| monitoring | `monitoring:slowquery:read` | Slow query analysis |
| monitoring | `monitoring:slowquery:write` | Reset slow-query statistics (write; added by `#468`; this prefix previously had only a GET rule) |
| monitoring | `monitoring:tokenusage:read` | Token usage statistics |
| monitoring | `monitoring:tokenusage:self:read` | Own token usage only |
| monitoring | `monitoring:modelstats:read` | Model statistics |
| monitoring | `monitoring:routing:read` | Routing monitor |
| monitoring | `monitoring:quota:read` | Quota monitoring |
| monitoring | `monitoring:exceptions:read` | Exception events view |
| monitoring | `monitoring:exceptions:self:read` | Own exception events only |
| monitoring | `monitoring:exceptions:write` | Exception events handling |
| monitoring | `monitoring:console:read` | Console operation records view |
| monitoring | `monitoring:config:read` | Monitoring config page and emergency-action impact preview (read) |
| monitoring | `monitoring:config:write` | Monitoring/operations configuration write (incl. emergency actions) |
| monitoring | `monitoring:businessmetrics:read` | Business metrics unified query (global: all users/keys; v3.13 B1, `#2159`) |
| monitoring | `monitoring:businessmetrics:self:read` | Business metrics unified query (own data and own API keys only; v3.13 B1, `#2159`) |
| monitoring | `monitoring:alertrules:read` | Alert rules read-only (list/detail/metric catalog; v3.13 A1, `#2163`) |
| monitoring | `monitoring:alertrules:write` | Alert rules management (create/update/delete/enable/disable; v3.13 A1, `#2163`) |
| monitoring | `monitoring:rejectionstats:read` | Limit rejection statistics query (global: all users/keys; v3.13.1 R, `#2180`) |
| monitoring | `monitoring:rejectionstats:self:read` | Limit rejection statistics query (own data and own API keys only; v3.13.1 R, `#2180`) |
| tracing | `tracing:dashboard:read` | Tracing dashboard |
| tracing | `tracing:search:read` | Tracing search |
| tracing | `tracing:config:read` | Tracing security configuration (read-only; added by `#567`) |
| tracing | `tracing:config:manage` | Tracing security configuration management |
| security | `security:apikeys:read` | API Key list/detail/quota (read-only; added by `#567`) |
| security | `security:apikeys:manage` | API Key management |
| security | `security:jwttokens:read` | JWT token stats/detail (read-only; added by `#567`) |
| security | `security:jwttokens:manage` | JWT token management |
| security | `security:blacklist:read` | Blacklist list/stats/check (read-only; added by `#567`) |
| security | `security:blacklist:manage` | Blacklist management |
| security | `security:audit:read` | Security audit log (read-only) |
| security | `security:audit:write` | Security audit log (write) |
| security | `security:sanitization:read` | PII / data sanitization configuration (read-only; added by `#567`) |
| security | `security:sanitization:manage` | PII / data sanitization configuration management |
| system | `system:accounts:read` | Accounts (read-only; added by `#567`) |
| system | `system:accounts:manage` | Account management |
| system | `system:permissions:read` | Permission catalogue / role permissions (read-only; added by `#567`) |
| system | `system:permissions:manage` | Permission management |
| system | `system:sla:read` | SLA access accounts and credentials (read-only; added by `#1174`) |
| security | `security:loginguard:read` | View login brute-force thresholds and currently locked principals (added by `#1176`) |
| security | `security:loginguard:manage` | Change thresholds (persisted + hot-applied) and release login locks (added by `#1176`) |
| system | `system:sla:manage` | SLA access management (create accounts, issue one-time tokens, revoke credentials) |
| ai | `ai:playground:use` | AI playground usage |

Notes:

- 88 codes in total: the config module contributes 17 resources × read/write = 34 codes, plus 5 `self:read` codes (own call records / own token usage / own exception events / own business metrics / own limit-rejection statistics) that only expose the caller's own rows; callhistory is split into `read` + `full-content`, the monitoring `config` resource gains `read` (#1173, the read code for the monitoring config page and emergency impact preview, paired with `config:write`), the monitoring `businessmetrics` resource has a global read code and a self-read code (v3.13 B1, `#2159`), the monitoring `alertrules` resource has read + write codes (v3.13 A1, `#2163`), the monitoring `rejectionstats` resource has a global read code and a self-read code (v3.13.1 R, `#2180`), and the remaining modules are shown above.
- The order above is the order used by the full list (`GET /api/security/permissions`) and the permission tree in the permission management UI.
- Since `#567`, the 8 resources that previously had only a write/manage code also carry a `:read` code (`lb:config:read`, `tracing:config:read`, `security:apikeys:read`, `security:jwttokens:read`, `security:blacklist:read`, `security:sanitization:read`, `system:accounts:read`, `system:permissions:read`), each bound to a GET rule. Apart from codes defined by resource semantics rather than a method split (such as `callhistory:full-content` and `ai:playground:use`), the catalogue now splits by method: `:read` for read surfaces, `:write` / `:manage` for write and management surfaces.
- `callhistory:read` and `callhistory:full-content` are enforced in two layers: the URL rule on `/api/call-history/**` requires `callhistory:read`, while `ApiCallHistoryController` decides per caller whether bodies are decrypted — without `callhistory:full-content`, both list and detail responses keep only the summary columns (the encrypted fields are stripped), so the detail page opens but shows no body.
- Some codes exist only for menu/route visibility (e.g. `overview:dashboard:read`, `ai:playground:use`); `ai:playground:use` is currently referenced by no URL rule, and the playground is in fact reached through the exempt `/api/v1/**` path (see "Caller Comparison Matrix").
- `/api/**` endpoints without a registered URL rule are **no longer** allowed through by default; they follow the posture described under "Authorization Decision" (deny by default).

## Role Templates

The system ships 6 built-in role templates (seeded automatically at startup by `RolePermissionSeeder`):

| Role | Permission count | Permission scope | Notes |
|------|:----------------:|------------------|-------|
| ADMIN | 88 | All permission codes | Superset; bypasses URL rules, and full codes are embedded at JWT issuance |
| OPERATOR | 62 | All `:read` + `:write` codes | Excludes `system:*`, `security:*:manage`, `actuator:*`, `security:audit:write` and the `:self:` own-data read codes; the 11 read codes paired with write/manage surfaces follow the pairing rule (kept only when the role also holds the paired write/manage code); **holds `callhistory:read`** (metadata and summaries) and `monitoring:businessmetrics:read`, but **not `callhistory:full-content`** or `monitoring:businessmetrics:self:read` (v3.13 B1, `#2159`); holds `monitoring:alertrules:read` + `monitoring:alertrules:write` (v3.13 A1, `#2163`); holds `monitoring:rejectionstats:read` (v3.13.1 R, `#2180`), not `monitoring:rejectionstats:self:read` |
| USER | 11 | Own-data read codes + read-only observability + AI playground | Keeps only the codes used by actual console entries: `callhistory:self:read`, `monitoring:tokenusage:self:read`, `monitoring:exceptions:self:read`, `monitoring:businessmetrics:self:read`, `monitoring:rejectionstats:self:read`, `monitoring:slowquery:read`, `tracing:search:read`, `lb:monitoring:read`, `rl:monitoring:read`, `cb:monitoring:read`, `ai:playground:use`; no `config:*` code and no global read code |
| VIEWER | 37 | All `:read` codes except the 11 codes paired with write/manage surfaces and the `:self:` own-data read codes | Pure read-only role; holds `callhistory:read`, `monitoring:businessmetrics:read` `monitoring:alertrules:read` (v3.13 A1, `#2163`) and `monitoring:rejectionstats:read` (v3.13.1 R, `#2180`); no `callhistory:full-content`, no `ai:playground:use` or other non-`:read` codes, and none of the paired management read codes (`#567` / `#1174` grant a read code only to roles that already hold its write/manage counterpart, so read-only roles are never widened) |
| SLA_READONLY | 37 | Read-only inspection surface | Read-only role for SLA tooling (`#1174`): dashboard, the 17 config read codes, lb/cb/rl monitoring, `callhistory:read` (summaries only), monitoring read, tracing dashboard/search/config read, `security:audit:read`; **no** `callhistory:full-content`, no `security:*:manage`, no `system:*:manage` |
| SLA_OPERATOR | 57 | Read-only inspection plus configuration writes | Everything in SLA_READONLY plus the 17 `config:*:write` codes, `lb:config:write`, `tracing:config:manage` and `monitoring:config:write`; **no** account/permission management, no audit writes, no `security:*:manage`, no `callhistory:full-content`, no `system:sla:manage` |

### Role Differences

- **OPERATOR vs ADMIN**: OPERATOR targets day-to-day operations and holds every read/write permission, but excludes system management (`system:*`), security management `manage` codes (`security:apikeys:manage` / `security:jwttokens:manage` / `security:blacklist:manage` / `security:sanitization:manage`), infrastructure management (`/actuator/**` is guarded by `ROLE_ADMIN` only, no dedicated permission code, see #1510), the audit write code (`security:audit:write`, see `#1305`) and the `:self:` own-data read codes; `security:audit:read` is kept for OPERATOR.
- **USER vs OPERATOR**: USER targets regular viewers and keeps only the 11 codes used by actual console entries (5 `:self:read` own-data read codes + slow-query / tracing search / lb / cb / rl monitoring read + AI playground); the own-data read codes are filtered at the data layer by the logged-in user and the API keys they created (`monitoring:businessmetrics:self:read` was added in `#2159`; `monitoring:rejectionstats:self:read` in `#2180`); it has no `config:*` code, no global read code and no `manage` code.
- **VIEWER vs USER**: VIEWER is the narrowest pure read-only role of the three and keeps only the `:read` codes (minus the 11 codes paired with write/manage surfaces and the 5 `:self:` own-data read codes); it holds the global `callhistory:read`, `monitoring:businessmetrics:read` and `monitoring:rejectionstats:read`, and has no `ai:playground:use` code.
- Call history is authorized by **two codes** (`callhistory:read` + `callhistory:full-content`): OPERATOR and VIEWER hold `callhistory:read` and can browse records and summaries; USER only holds `callhistory:self:read` (own records); `callhistory:full-content` is **granted to ADMIN only** by default, and a caller holding it gets the body decrypted (plus a `FULL_CONTENT_ACCESS` audit entry) when opening a FULL-level record. Granting the body to another role requires ticking the code in the permission management UI — that is a **plaintext-visible** grant and should go through review.
- **SLA_READONLY / SLA_OPERATOR vs human roles**: these two templates exist for machine principals (`AccountManager` never checks a password for them; they renew through a refresh credential obtained from a one-time token), so they hold no `system:accounts:*`, `system:permissions:*` or `security:*:manage` code. SLA_OPERATOR covers configuration and observation but not accounts or role grants — the inspection tool can tune parameters, never create human accounts or rewire authorization.
- None of the three non-ADMIN roles holds any `security:*:manage` code (only ADMIN does). The 5 `security:*:manage` rules added in phase 2 therefore do not change any non-ADMIN role's access (see "Authorization Decision").

### Additive Reconcile (Insert-Only)

When the `role_permissions` table is **non-empty**, `RolePermissionSeeder` no longer skips it — it performs an **insert-only additive reconcile**:

| Table state | Behavior |
|-------------|-----------|
| Empty | Full seeding of the 6 role templates (fresh-install path) |
| Non-empty | Per role: if the held code set is a subset of the template, insert only the missing codes that some URL rule requires (`template ∩ rule-required − held`); if the role holds a code outside its template, it is treated as hand-customized and **the whole role is skipped**; a role with no permission rows is skipped as well |

Reconcile performs `INSERT` only — it **never deletes or updates existing rows**. After writing, the `RolePermissionService` permission cache is invalidated so that already-issued JWTs cannot keep a stale permission set during the startup window.

Operator impact: on an already-initialized deployment, missing rule-required codes are backfilled at startup. Verified live on a real database (as of phase 2): OPERATOR +9, USER +4, VIEWER +4, ADMIN +10. The `#567` templates add ADMIN +8, OPERATOR +1 (`lb:config:read`), USER +1 (`lb:config:read`), VIEWER +0 on top of that; this delta was not re-measured on a real database. Hand-customized roles are untouched (skipped entirely).

## Workflow

The full flow of a permission-checked request:

1. **Login and JWT issuance**: the client calls `POST /api/auth/jwt/login`. `AccountManager` verifies credentials (v2.9.8: YAML static accounts take priority, falling back to database accounts — accounts created through the web account management API can log in directly). It then resolves permission codes per role via `RolePermissionService` from the `role_permissions` table (Caffeine cache of 5 minutes; ADMIN short-circuits to the full code list) and embeds them into the JWT `permissions` claim before returning the token.
2. **Token parsing**: the request carries `X-Jairouter-Token: {token}` (or a custom JWT header). `DefaultJwtTokenValidator` parses the token: the `roles` claim becomes `ROLE_`-prefixed authorities; the `permissions` claim becomes authorities **without** a prefix (the two are isolated so they never collide with API Key `ROLE_*` permissions).
3. **URL rule matching**: `SecurityConfiguration` routes every `/api/**` request to `PermissionAuthorizationManager`, which looks up the required permission code in `PermissionRuleRegistry` by "HTTP method + URL pattern" (first match wins; 102 rules in total).
4. **Permission decision**: follow the three-step decision in the next section.
5. **Result**: granted requests reach the controller; denied requests get a 403.

## Authorization Decision (Fail-Closed)

`PermissionAuthorizationManager` decides every `/api/**` request in three fixed steps:

1. **A `PermissionRuleRegistry` rule matches** → require `ROLE_ADMIN` **or** the required permission code;
2. **No rule matches, but the request hits the explicit exemption list `RbacExemptEndpoints`** → **authenticated only** (same effective behavior as the old fallback, but now explicit and auditable, with a written reason per entry);
3. **Neither matches (MISSING)** → governed by the unmatched posture; **deny by default** (`ROLE_ADMIN` still short-circuits through).

Decision scenarios:

| Scenario | Decision |
|----------|----------|
| Rule matched + role is ADMIN | Granted (bypass) |
| Rule matched + required permission code present | Granted |
| Rule matched + required permission code missing (and not ADMIN) | Denied (403) |
| No rule matched + exempt list hit | Granted (authenticated only) |
| No rule matched + not exempt (MISSING) | Posture-dependent, denied by default; ADMIN passes |

### Unmatched Posture

Past and present postures:

| Posture | Value | Unmatched writes | Unmatched GETs |
|---------|-------|------------------|----------------|
| legacy fail-open | `AUTHENTICATED` | allow (login only) | allow (login only) |
| phase 2 | `DENY_WRITES` | deny | allow (login only) |
| **current default** | `DENY_ALL` | deny | **deny** |

Configuration:

| Key | Values | Notes |
|-----|--------|-------|
| `jairouter.security.rbac.unmatched-policy` | `AUTHENTICATED` \| `DENY_WRITES` \| `DENY_ALL` | **default `DENY_ALL`** |
| `jairouter.security.rbac.write-fail-closed.enabled` (legacy) | `true` \| `false` | **consulted only when `unmatched-policy` is absent**: `false`→`AUTHENTICATED`, `true`→`DENY_WRITES`; when both are present the new key wins, so they can never contradict |

**Rollback without a code change**: set `jairouter.security.rbac.unmatched-policy=AUTHENTICATED` (full legacy behavior) or `=DENY_WRITES` (phase-2 posture).

### Coverage Self-Check and Observability

- At startup the RBAC endpoint coverage self-check (`RbacEndpointCoverageChecker`) classifies every mapped `/api/**` endpoint as **covered** (rule matched), **EXEMPT** (exemption matched), or **MISSING** (actionable gap). When MISSING > 0, a startup **WARN** lists the uncovered endpoints.
- `/actuator/health` exposes a `rbacEndpointCoverage` detail entry (`RbacEndpointCoverageHealthIndicator`) that reports **EXEMPT vs MISSING separately** (`exemptCount` / `missingCount` / `exemptEndpoints` / `missingEndpoints`). The health status stays **UP** — the entry is informational only and must not trigger probe restarts.

### Explicit Exemption List

Endpoints in `RbacExemptEndpoints` are **intentionally unregistered** "authenticated-only by design" endpoints. They are either self-service endpoints (method-level `@PreAuthorize` already constrains ownership) or a service proxy surface (authorization is the API-Key service-type permission + quota, not the URL permission matrix). Each entry carries a written reason in source and is reviewable:

| Method + path | Reason |
|---------------|--------|
| `write /api/v1/**` (POST/PUT/DELETE/PATCH) | AI service proxy surface (chat / embeddings / rerank / audio / images): authorization is the API-Key service-type permission + quota, **not** the URL matrix. API-Key principals carry only `ROLE_<SERVICE>`; registering a code rule here would 403 every API-Key service call |
| `POST /api/auth/jwt/refresh` | Self-service refresh of one's own token; anonymously reachable and authenticated by the token in the request body (the token is the identity, so there is no ownership-escalation surface); the controller enforces four checks (signature and issuer, refresh window, account status, not revoked) and returns 401 without issuing anything on failure |
| `POST /api/auth/jwt/revoke` | Self-service revoke of one's own token; method-level `@PreAuthorize(hasRole('ADMIN') or authentication.name == #request.userId)` already constrains ownership |
| `GET /api/auth/jwt/tokens` | Self-service token list; method-level `@PreAuthorize` constrains ownership; registering a code rule would break ordinary users managing their own tokens |
| `GET /api/auth/permissions` | The caller's own permission codes; console menu rendering depends on it |
| `GET /api/models` | Model catalogue, public read for UI/clients, no sensitive operation surface |
| `POST /api/token-usage/record` | External token-usage ingest API: in-repo recording goes through the in-process `TokenUsageRecorder`, not this endpoint; callers may be API-Keys, and a code rule would block ingestion |
| `POST /api/token-usage/record/batch` | Batch token-usage ingest: same as above |

### URL Rules Added in Phase 2

The following 5 endpoints gained explicit URL rules in phase 2 (to close coverage gaps):

| Endpoint | Required permission code |
|----------|--------------------------|
| `GET /api/auth/jwt/blacklist/stats` | `security:blacklist:read` (was `security:blacklist:manage` before `#567`) |
| `GET /api/auth/jwt/cleanup/stats` | `security:jwttokens:read` (was `security:jwttokens:manage` before `#567`) |
| `POST /api/auth/jwt/cleanup` | `security:jwttokens:manage` |
| `POST /api/auth/jwt/revoke/batch` | `security:jwttokens:manage` |
| `GET /api/auth/jwt/tokens/{tokenId}` | `security:jwttokens:read` (was `security:jwttokens:manage` before `#567`) |

**This did not reduce anyone's access**: these 5 endpoints already carried method-level `@PreAuthorize('ADMIN')`, none of the four role templates contains a `security:*:manage` code (only ADMIN does), and ADMIN bypasses anyway.

## Caller Comparison Matrix

The table below maps five caller classes against capability groups under the current posture (`DENY_ALL`):

| Capability group | ROLE_ADMIN JWT | non-ADMIN JWT (OPERATOR/USER/VIEWER) | API-Key (`X-API-Key`) | anonymous |
|------------------|:--------------:|:------------------------------------:|:---------------------:|:---------:|
| `/v1/**` native inference surface (`GET /v1/models`, `POST /v1/chat/completions`, `POST /v1/embeddings`, `POST /v1/rerank`, `POST /v1/messages`, `POST /v1/messages/count_tokens`) | ✔ (login only) | ✔ (login only) | ✔ (API-Key service-type permission + quota) | ✘ |
| `/v1/debug/**` (exists only when `jairouter.debug.endpoints.enabled=true`, default off) | ✔ (login only) | ✔ (login only) | ✔ (login only) | ✘ |
| Exemption-list endpoints (`/api/v1/**` writes, JWT self-service, `/api/auth/permissions`, `/api/models`, token-usage ingest) | ✔ | ✔ (login only) | ✔ (login only) | ✘ |
| Rule-matched `/api/**` (config/monitoring/security, etc.) | ✔ (bypass) | ✔ per role permission codes (see role templates) | **✘ always 403** | ✘ |
| Unmatched and non-exempt `/api/**` (MISSING) | ✔ (short-circuit) | **✘ 403 (default DENY_ALL)** | **✘ 403** | ✘ |
| `/api/call-history/**` | ✔ (`callhistory:read` + `callhistory:full-content`: read and open bodies) | ✔ with `callhistory:read` only (OPERATOR): list/statistics/traces/errors/slow calls work, bodies are redacted to summaries; USER/VIEWER lack the code ✘ | ✘ | ✘ |
| `/api/model-stats/**` | ✔ (`hasRole('ADMIN')`) | ✘ | ✘ | ✘ |
| `/actuator/**` (except health/info) | ✔ (`hasRole('ADMIN')`) | ✘ | ✘ | ✘ |
| `/api/health-status/**`, `/ws/**` | ✔ (login only) | ✔ (login only) | ✘ (JWT-shaped) | ✘ |
| `/actuator/health`, `/actuator/info` | ✔ | ✔ | ✔ | ✔ (permitAll) |
| `/actuator/prometheus` (metrics endpoint) | ✔ (`hasRole('ADMIN')`) | ✘ | ✘ | ✘ by default; ✔ (permitAll) only when `jairouter.security.prometheus-public=true` |
| `/admin/**` (static SPA), `/favicon.ico` | ✔ | ✔ | ✔ | ✔ (permitAll) |
| `POST /api/auth/jwt/login`, `POST /api/auth/jwt/validate` | ✔ | ✔ | ✔ | ✔ (permitAll) |
| `/swagger-ui/**`, `/v3/api-docs/**`, `/webjars/**` | ✔ | ✔ | ✔ | login required by default; permitAll only when `jairouter.security.docs-public=true` |

What API-Key callers must know (external integrators):

- API-Key principals carry **ONLY `ROLE_<SERVICE>`** authorities (`ApiKeyAuthentication` converts the permission list to uppercase and prefixes `ROLE_`); `ApiKeyService.validatePermissions` accepts only `ServiceTypeConstants` service types (`chat` / `embedding` / `rerank` / `tts` / `stt` / `imgGen` / `imgEdit`); invalid values are dropped, and legacy `READ` expands to all service types.
- Therefore an API-Key can **never** hold `ROLE_ADMIN` and never holds a permission code ⇒ **every rule-matched `/api/**` path is 403 for API-Keys**, and after phase 3 unmatched `/api/**` paths are 403 too.
- The usable API-Key surface is: **all of `/v1/**`** (`SecurityConfiguration` maps `/v1/**` to `authenticated()` — NOT the permission manager) plus the exemption set above.
- The `/v1/**` native surface (OpenAI + Anthropic, six endpoints) is **unaffected by all three changes** — existing integrations need no modification.
- `/v1/debug/**` exists only when `jairouter.debug.endpoints.enabled=true` (default off) and requires only authentication ⇒ if enabled, any authenticated principal including an API-Key can call it. **Keep it off in production.**

What non-ADMIN roles must know:

- USER has exactly one write code: `lb:config:write`; VIEWER has only `:read` codes.
- No non-ADMIN role holds any `security:*:manage` code; no non-ADMIN role holds `callhistory:full-content` (body decryption stays ADMIN-only).
- `ai:playground:use` is currently referenced by **no** URL rule (it is used by menu/permission plumbing only), so the playground is reachable via the exempt `/api/v1/**` path regardless.

## Management API

Permission management exposes 3 management endpoints plus 1 current-user endpoint (`PermissionManagementController`):

| Method | Path | Description | Required permission |
|--------|------|-------------|---------------------|
| GET | `/api/security/permissions` | All permission codes (88, in catalog order) | `system:permissions:manage` |
| GET | `/api/security/permissions/roles` | All roles with their permission codes (role name → code list) | `system:permissions:manage` |
| PUT | `/api/security/permissions/roles/{roleName}` | Replace the permission code set of a role wholesale | `system:permissions:manage` |
| GET | `/api/auth/permissions` | Permission codes of the current user (ADMIN gets the full 88) | Any authenticated user (exemption list) |

> `/api/security/permissions/**` is protected by a URL rule (`system:permissions:manage`); `GET /api/auth/permissions` sits in the exemption list and only requires a login (console menu rendering depends on it).

### 1. Login to Obtain a Token

```bash
curl -X POST http://localhost:8080/api/auth/jwt/login \
     -H "Content-Type: application/json" \
     -d '{"username": "admin", "password": "admin123"}'
```

`data.token` in the response is the JWT (it embeds the `roles` and `permissions` claims).

### 2. Get All Permission Codes

```bash
curl http://localhost:8080/api/security/permissions \
     -H "X-Jairouter-Token: {token}"
```

The `data` field of the response is an array of the 88 permission codes (same order as the full catalog).

### 3. Get Role Permissions

```bash
curl http://localhost:8080/api/security/permissions/roles \
     -H "X-Jairouter-Token: {token}"
```

The `data` field is an object: `{"ADMIN": [...], "OPERATOR": [...], ...}`.

### 4. Update Role Permissions (Wholesale Replacement)

```bash
curl -X PUT http://localhost:8080/api/security/permissions/roles/OPERATOR \
     -H "X-Jairouter-Token: {token}" \
     -H "Content-Type: application/json" \
     -d '["config:services:read", "config:services:write", "monitoring:metrics:read"]'
```

- `roleName` is case-insensitive (stored in uppercase); the request body is a JSON array of permission codes that replaces the role's permissions wholesale.
- An invalid role name returns 400 (`INVALID_ROLE`); an invalid permission code returns 400 (`INVALID_PERMISSION`).
- After a successful update the server-side permission cache is cleared, but **already-issued JWTs are not updated** — permission changes take effect only after the user logs in again.

### 5. Get Current User Permissions

```bash
curl http://localhost:8080/api/auth/permissions \
     -H "X-Jairouter-Token: {token}"
```

ADMIN receives the full 88 codes; other roles receive the codes from their JWT `permissions` claim.

## Permission Management UI

The "Access & Identity → Permission Management" page (route `/system/permissions`, requires `system:permissions:manage`) provides graphical permission configuration:

1. **Role dropdown**: select ADMIN / OPERATOR / USER / VIEWER; the role's current permission codes are loaded and reflected in the tree.
2. **Permission code tree**: 88 codes grouped by module as a checkable tree (leaf nodes are permission codes; parent nodes toggle automatically).
3. **Save permissions**: clicking "Save" calls `PUT /api/security/permissions/roles/{roleName}` to replace the role's permissions wholesale.
4. **Effect notice**: after saving, the UI reminds you that "permission changes take effect only after re-login" — permissions are embedded in the JWT; the server-side role-permission cache expires in about 5 minutes (it only affects tokens issued by later logins).

> The permission management page lives in the Access & Identity menu group; accounts (YAML static accounts / database accounts created via the web account management API) are maintained under "Access & Identity → Account Management".

## Menu and Route Guarding

The web menu currently has **7 groups / 35 items / 49 tabs** (P0-3 information-architecture rework), driven by `menu.ts` plus permission filtering. The v2.9.8 shape ("11 groups to 8 groups / 34 items") is historical and has been superseded:

| Menu group | Items | Menu items (tabs in parentheses, `｜` separated; permission code) |
|--------|:-------:|---------------------------------------------|
| Overview | 1 | Dashboard (`overview:dashboard:read`) |
| Observability | 6 | Call History (Call Records ｜ Call History Dashboard, `callhistory:read`) / Distributed Tracing (Trace Search `tracing:search:read` ｜ Tracing Dashboard `tracing:dashboard:read`) / Exceptions (Exception List ｜ Statistics, `monitoring:exceptions:read`) / Slow Requests (Slow Calls ｜ Slow SQL, `monitoring:slowquery:read`) / Usage (Token Usage `monitoring:tokenusage:read` ｜ Quota Usage `monitoring:quota:read`) / Audit Logs (`security:audit:read`) |
| Traffic Governance | 5 | Routing Rules (`config:rules:read`) / Load Balancing (Real-time Monitoring `lb:monitoring:read` ｜ Strategy Config `lb:config:read` / `lb:config:write`) / Rate Limiting (Rate Limit Monitoring `rl:monitoring:read` ｜ Rate Limit Config `config:ratelimit:read`) / Circuit Breakers (Circuit Monitoring `cb:monitoring:read` ｜ Circuit History `cb:history:read` ｜ Global Config `config:circuitbreaker:read`) / Resource Pools (`config:pools:read`) |
| Model & Instances | 4 | Adapter Management / Service Management / Instance Management / Version Management (corresponding to `config:adapters|services|instances|versions:read`) |
| Security | 6 | API Key Management (`security:apikeys:read` / `security:apikeys:manage`) / JWT Token Management (`security:jwttokens:read` / `security:jwttokens:manage`) / Blacklist Management (`security:blacklist:read` / `security:blacklist:manage`) / PII Sanitization (`security:sanitization:read` / `security:sanitization:manage`) / Record Governance (`config:callhistory:read` / `config:callhistory:write`) / Login Protection (`security:loginguard:read` / `security:loginguard:manage`) |
| Access & Identity | 3 | Account Management (`system:accounts:read` / `system:accounts:manage`) / Permission Management (`system:permissions:read` / `system:permissions:manage`) / SLA Access (`system:sla:read`; issue/revoke buttons use `system:sla:manage`) |
| Platform Settings | 9 | **Runtime Configuration**: Monitoring Config (Monitoring Config ｜ Runtime & Emergency, `monitoring:config:read`; write buttons use `monitoring:config:write`), Tracing Config (`tracing:config:read` / `tracing:config:manage`), Response Cache Management (`config:cache:read` / `config:cache:write`), Routing Behavior (`config:routing:read` / `config:routing:write`), Quota Runtime Config (`config:quota:read`); **Deployment & Infrastructure**: State Persistence (`config:persistence:read`), Cluster Settings (`config:cluster:read` / `config:cluster:write`), Health Probe Settings (`config:health:read` / `config:health:write`); **Audit**: Operation Log (`monitoring:console:read`) |
| Developer Tools | 2 | AI Playground (Chat / Embeddings / Rerank / Audio / Images, all `ai:playground:use`) / Client Access Guide (no permission code; visible to every signed-in user) |

Visibility control mechanisms:

- **Menu filtering**: each item in `menu.ts` may carry a `permission` field (read-semantics codes). The type is a single code or an array, and **an array means OR** (visible when any code matches). `usePermission` (which delegates to `hasPermission` in the user store) filters items out, and a group disappears entirely when all of its items are filtered. Items without a `permission` field stay visible to every authenticated user.
- **Per-tab gating**: each tab inside a menu item carries its own `permission`. A user who can only see some tabs still sees the item, and the landing tab is the first one the user is allowed to open, so clicking a menu item never navigates to a forbidden page.
- **Deep-link highlighting**: `ROUTE_TO_MENU` is derived from the `tabs` in `menu.ts` (never hand-written) and unmapped routes fall back to their own path. Opening a folded URL such as `/monitoring/quota` therefore still highlights "Usage" in the sidebar.
- **Route guard**: the route `meta.permissions` declares the required permission code array; `router.beforeEach` requires **any one** of them (ADMIN always passes) and redirects to the dashboard otherwise.
  - Menu and routes use the same set of permission codes: if a menu entry is visible, its route's `meta.permissions` passes too (`menuRouteAlignment.spec.ts` checks that inclusion). Only when an entry carries several tabs and the user holds just one tab's code does the entry stay visible while the landing page is a different tab — that is the intended behavior.
- **No role-level gating**: the `/security` and `/system` parent routes used to carry `meta.roles = ['ADMIN']`. A live smoke test showed OPERATOR / VIEWER hold `security:audit:read`, the audit API returns 200 for them, yet the console refused the page (backend allows, frontend hides) ⇒ that restriction is gone and the authorization boundary is expressed by permission codes alone. Pages such as `/system/accounts` and `/system/permissions` still admit ADMIN only, because only ADMIN holds `system:*` codes — not because a role name is checked.
- **Empty-permission compatibility**: when a token was issued by an older version (no `permissions` claim) or the roles are not registered in `role_permissions`, the frontend permission list is empty and imposes **no restriction** on menus/routes, so the menu does not vanish. Note this is a **frontend** compatibility behavior (the frontend cannot evaluate URL rules); the backend now fail-closes unmatched `/api/**` paths — the two are independent.

## Upgrade and Migration Notes

### What a non-ADMIN console user loses

**Almost nothing on today's endpoint set.** The one exception is `GET /api/loadbalancer/config/**`: `#567` moved it from `lb:monitoring:read` to `lb:config:read`, so VIEWER — which holds only `lb:monitoring:read` — can no longer read that endpoint (it only serves the "Strategy Config" page, which itself requires `lb:config:write`). The coverage self-check currently reports **MISSING = 0** (every mapped `/api/**` endpoint either matches a URL rule or sits in the explicit exemption list), so anything a non-ADMIN user can reach today stays reachable under `DENY_ALL`. Confirm via the startup self-check log and the `rbacEndpointCoverage` entry on `/actuator/health`.

### API-Key integrator checklist

1. Any integration hitting **unregistered `/api/**` paths** (as opposed to `/v1/**`) will now receive 403 (under the `DENY_ALL` default).
2. Remediation: move to the `/v1/**` native surface, or get the path added to the `RbacExemptEndpoints` exemption list (a written reason is required and enters code review).
3. The `/v1/**` native inference surface (OpenAI + Anthropic, six endpoints) is **unaffected** — no changes needed.

### How to verify after upgrade

1. Watch the startup WARN: when MISSING > 0, the log lists the uncovered endpoints (EXEMPT is INFO-only and needs no action).
2. Hit `/actuator/health` and inspect `rbacEndpointCoverage` — `exemptCount` / `missingCount` / `exemptEndpoints` / `missingEndpoints` (EXEMPT and MISSING reported separately; health stays UP, informational only).

### Rollback knobs (no code change)

| Target | Configuration |
|--------|---------------|
| Full legacy fail-open | `jairouter.security.rbac.unmatched-policy=AUTHENTICATED` |
| Phase-2 posture (writes fail-closed, GETs fail-open) | `jairouter.security.rbac.unmatched-policy=DENY_WRITES` |

The legacy key `jairouter.security.rbac.write-fail-closed.enabled` is consulted only when `unmatched-policy` is absent (`false`→`AUTHENTICATED`, `true`→`DENY_WRITES`); when both are present the new key wins, so they can never contradict.

### Other compatibility notes

1. **Permission changes require re-login**: permission codes are embedded in the JWT; after a role's permissions are changed via UI/API, users must **log in again** to pick up the new permissions. After the first upgrade, it is recommended that all users log in again to obtain tokens that carry the `permissions` claim.
2. **Legacy token compatibility**: old tokens have no `permissions` claim and only carry `ROLE_*` authorities. The frontend imposes no restriction when the permission list is empty (menus do not disappear); on the backend, non-ADMIN legacy tokens get a 403 on URL-rule-protected endpoints — a re-login resolves this.
3. **`role_permissions` additive reconcile (insert-only)**: the 6 role templates are seeded when the table is empty; when non-empty, only missing rule-required codes are inserted (see "Additive Reconcile"), never deleting or updating existing rows; hand-customized roles are skipped entirely. A role with no rows at all (for example a template introduced by a new release) is no longer skipped: it is seeded from its template, otherwise an upgrade would sign in fine and then fail with 403 everywhere (`#1174`, found in a live run).
4. **No method-level `@PreAuthorize` on synchronous controllers**: permission decisions go through URL rules; do not add method-level annotations when adding/modifying synchronous controllers, or you will hit the RBAC 500 rule.
5. **API Key and `/v1/**` are unaffected**: authentication of inference endpoints and API Key service-type permissions stay unchanged and remain independent of the web RBAC system.

## Related Docs

- [JWT Authentication](jwt-authentication.md) - issuance and validation of the `roles` / `permissions` claims
- [API Key Management](api-key-management.md) - service-type permissions (`/v1/**` endpoints)
- [Audit Log Management](audit-log-management.md) - security audit events
- [Security Blacklist](blacklist-management.md) - account and token banning
