# Security Blacklist Management

<!-- 版本信息 -->
> **Document Version**: 1.9.0
> **Last Updated**: 2026-12-02
> **Git Commit**: fe9aa575
> **Author**: Lincoln
<!-- /版本信息 -->

## Overview

JAiRouter's **security blacklist** is a unified ledger of targets you want to manage: IP addresses and device identifiers (plus historical token rows that remain listable) are recorded in the `security_blacklist` table, together with management endpoints for create, list, detail, remove, statistics and expiry cleanup.

It solves "**record the blocked targets in one auditable place**". It does not itself perform enforcement on the request path — read the next section before relying on it.

## Scope and limits (important)

| Item | Current state |
|------|---------------|
| Blacklist ledger (create/list/detail/remove, stats, expiry marking) | ✅ Implemented — the API on this page |
| Console page | ✅ Implemented at `/security/blacklist` (permissions `security:blacklist:read` / `security:blacklist:manage`) |
| **Automatic IP enforcement** | ⚠️ Implemented but off by default: `IpBlacklistEnforcementFilter` calls `isIpInBlacklist(...)` on the request path, controlled by `jairouter.security.blacklist.ip-enforcement-enabled` (default `false`, only records, does not block) |
| **Automatic device enforcement** | ⚠️ `isDeviceInBlacklist(...)` has no automatic caller |
| **JWT token enforcement** | ✅ Effective, but through a **different** implementation (see below) |
| Dedicated metrics | ⚠️ No Micrometer metric is exported today |

### Two different token blacklists — do not mix them

- **This page** (`/api/security/blacklist`, table `security_blacklist`, types `IP`/`DEVICE`, with historical `TOKEN` rows retained in the database): an administrator-facing ledger. Adding the `TOKEN` type is rejected (issue #1863); historical `TOKEN` rows remain listable and removable.
- **The JWT authentication path** (`jairouter.security.jwt.blacklist-enabled`, Redis + JPA implementations): called by `DefaultJwtTokenValidator` on every token validation. **This** is what actually invalidates a token immediately.

To revoke a single JWT token, use `/api/auth/jwt/revoke` and friends as described in [JWT authentication](jwt-authentication.md). This page no longer accepts `TOKEN` type additions (they return `INVALID_PARAM`).

**To block an IP at the gateway entrance**: the request path is wired, but `jairouter.security.blacklist.ip-enforcement-enabled` defaults to `false` (record only) — set it to `true` to have listed IPs rejected with 403; alternatively block them in a reverse proxy or WAF.

## Blacklist types

| Type (`blacklistType`) | Description | Target value | Matching | Enforced automatically |
|------|-------------|--------------|----------|------------------------|
| `TOKEN` | JWT token (historical) | Historical value (a SHA-256 hash is also stored in `target_hash`) | Exact hash match | No (not enforced; new additions rejected) |
| `IP` | Client IP | IPv4 / IPv6 address string | Exact string match | Yes (requires `ip-enforcement-enabled`, default off) |
| `DEVICE` | Device identifier | Device fingerprint / User-Agent digest, etc. | Exact string match | No (no caller today) |

> There is no `USER` type, and no CIDR or IP-range matching: `target_value` is matched as an exact string. The schema enforces `check (blacklist_type in ('TOKEN','IP','DEVICE'))`; `TOKEN` is retained for historical rows only and new additions return `INVALID_PARAM`.

## Data model

Table `security_blacklist` (unique constraint on `(blacklist_type, target_value)`, so the same target cannot be recorded twice under the same type):

| Column | Type | Notes |
|--------|------|-------|
| `id` | bigint identity | Primary key |
| `blacklist_type` | varchar(20) | `IP` / `DEVICE` (historical rows may be `TOKEN`) |
| `target_value` | varchar(255) | Target value (IP, device identifier; historical `TOKEN` rows hold their own value) |
| `target_hash` | varchar(255) | SHA-256 used for fast matching; the raw value is still stored |
| `user_id` | varchar(255) | Related user |
| `reason` | varchar(1000) | Why the entry was added |
| `risk_level` | varchar(20) | `LOW` / `MEDIUM` / `HIGH` / `CRITICAL` |
| `status` | varchar(20) | `ACTIVE` / `EXPIRED` / `REMOVED` |
| `source` | varchar(50) | `MANUAL` / `AUTO` / `SYSTEM` |
| `metadata` | varchar(2000) | Free-form extra data |
| `added_by` | varchar(255) | Who added it (authenticated principal name, or `system`) |
| `added_at` / `created_at` / `updated_at` | timestamp | Timestamps |
| `expires_at` | timestamp, nullable | Expiry; empty means permanent |

Additional semantics:

- **`status` and `expires_at` are separate dimensions.** Expiry only flips `ACTIVE` to `EXPIRED` (the row stays and remains queryable); removal is a real state change (`REMOVED`).
- **`active` / `expired` / `remainingSeconds` / `permanent`** in responses are computed on read from `status`, `expires_at` and the current time — they are not columns.
- **Target values are masked in lists and details.** `targetValueMasked` keeps the first 8 characters and masks the rest; gateway logs behave the same way (`maskValue` logs only the first 8 characters).

## Getting started

### 1. From the console

Sign in and open **Security → Blacklist** (route `/security/blacklist`):

- the list supports filtering by type and status with pagination;
- you can add entries, open details, remove entries and trigger a cleanup run manually;
- summary cards show the active total and the per-type distribution.

### 2. Through the API

All endpoints live under `/api/security/blacklist` and require console credentials (`X-Jairouter-Token`) or an API key holding the matching permission. Responses use the `RouterResponse` shape: `{"success":true,"message":"…","data":…,"timestamp":"…"}`.

```bash
# Add an IP entry
curl -X POST "http://localhost:8080/api/security/blacklist/add" \
  -H "X-Jairouter-Token: <token>" \
  -H "Content-Type: application/json" \
  -d '{
    "blacklistType": "IP",
    "targetValue": "192.168.1.100",
    "reason": "DDoS source",
    "riskLevel": "HIGH",
    "expiresInSeconds": 86400,
    "source": "MANUAL"
  }'
```

## API reference

### Add an entry

```http
POST /api/security/blacklist/add
X-Jairouter-Token: {token}
Content-Type: application/json
```

Request body (`AddBlacklistRequest`):

| Field | Type | Required | Notes |
|-------|------|----------|-------|
| `blacklistType` | string | yes | `IP` / `DEVICE` (`TOKEN` is rejected and returns `INVALID_PARAM`) |
| `targetValue` | string | yes | Target value |
| `userId` | string | no | Related user |
| `reason` | string | no | Why it was added |
| `riskLevel` | string | no | `LOW` / `MEDIUM` / `HIGH` / `CRITICAL` |
| `expiresInSeconds` | number | no | **Relative seconds**, not a timestamp; omit for permanent |
| `source` | string | no | `MANUAL` / `AUTO` / `SYSTEM` |
| `metadata` | string | no | Free-form extra data |

`data` is a `BlacklistEntryDTO`. An invalid type, or `TOKEN`, returns `INVALID_PARAM` (use `/api/auth/jwt/revoke` to revoke tokens); a failed write returns `ADD_FAILED`. Following the repository convention, exception details only go to the log and the response carries a generic message.

### List entries

```http
GET /api/security/blacklist/list?type=IP&status=ACTIVE&page=0&size=20
```

| Parameter | Required | Default | Notes |
|-----------|----------|---------|-------|
| `type` | no | all | `IP` / `DEVICE` (historical `TOKEN` rows remain listable; case-insensitive; an invalid value returns `INVALID_TYPE`) |
| `status` | no | all | `ACTIVE` / `EXPIRED` / `REMOVED` |
| `page` | no | 0 | Zero-based page index |
| `size` | no | 20 | Page size |

`data` is a Spring Data page object (`content` / `totalElements` / `totalPages` / `size` / `number`):

```json
{
  "success": true,
  "message": "黑名单列表获取成功",
  "data": {
    "content": [
      {
        "id": 1,
        "blacklistType": "IP",
        "targetValue": "192.168.1.100",
        "targetValueMasked": "192.168....",
        "reason": "DDoS source",
        "riskLevel": "HIGH",
        "addedBy": "admin",
        "addedAt": "2026-11-20T10:30:00",
        "expiresAt": "2026-11-21T10:30:00",
        "permanent": false,
        "status": "ACTIVE",
        "source": "MANUAL",
        "active": true,
        "expired": false,
        "remainingSeconds": 43200
      }
    ],
    "totalElements": 1,
    "totalPages": 1,
    "size": 20,
    "number": 0
  },
  "timestamp": "2026-12-02 19:00:00"
}
```

### Get one entry

```http
GET /api/security/blacklist/{id}
```

`{id}` is the **numeric primary key** (not a UUID). A missing entry returns `NOT_FOUND`.

### Batch add

```http
POST /api/security/blacklist/batch-add
Content-Type: application/json
```

The body is a **bare array** (not wrapped in `{"entries":[...]}`):

```json
[
  {"blacklistType": "IP", "targetValue": "192.168.1.100", "reason": "attack source"},
  {"blacklistType": "IP", "targetValue": "192.168.1.101", "reason": "attack source"},
  {"blacklistType": "DEVICE", "targetValue": "fp-abc123", "reason": "unusual device"}
]
```

`data` is the **number of entries added** (`Integer`), not a per-row result; failures are only written to the log:

```json
{"success": true, "message": "批量添加完成，成功数量: 2", "data": 2}
```

### Remove an entry

```http
DELETE /api/security/blacklist/{id}
```

`data` is `true`; a missing entry returns `NOT_FOUND`. Removal is a **status change** (`status` becomes `REMOVED`), not a physical delete.

### Check membership

```http
GET /api/security/blacklist/check?type=IP&value=192.168.1.100
```

Both `type` and `value` are required and `data` is a boolean. This is a **read-only lookup** and does not affect enforcement.

### Statistics

```http
GET /api/security/blacklist/stats
```

`data` is a `BlacklistStatsDTO`:

| Field | Notes |
|-------|-------|
| `totalActive` | Total active entries |
| `typeCounts` | Per-type counts (`{"IP":80,"TOKEN":40,"DEVICE":30}`) |
| `tokenCount` / `ipCount` / `deviceCount` | Entry counts per type |
| `highRiskCount` / `criticalRiskCount` | High / critical risk entry counts |
| `lastAddedAt` / `lastExpiredAt` / `lastCleanupAt` | Last add, last expiry marking, last effective cleanup |

### Manual cleanup

```http
POST /api/security/blacklist/cleanup
```

`data` is the number of entries handled by this run (`marked as expired + physically deleted`).

## Expiry and cleanup

### Scheduled task

`SecurityBlacklistServiceImpl.cleanupExpiredEntries()` is annotated `@Scheduled(fixedRate = 300000)`, so it runs **every 5 minutes**, in two steps:

1. **Mark**: every row with `status = ACTIVE` and `expires_at < now` becomes `EXPIRED`;
2. **Delete**: physically delete rows with `status = EXPIRED` whose `expires_at` is older than **7 days** (kept for a week for after-the-fact tracing).

The return value is the sum of both steps.

### Nothing is configurable

The interval and the retention window are **code constants** today. There are **no** `cleanup.*` or `alerts.*` keys under `jairouter.security.blacklist.*` — writing them into YAML does not fail, but it also does not take effect. Likewise, no dedicated metric or alert is exported; observe the data through the `security_blacklist` table or the `/stats` endpoint.

The one configurable key is the request-path lookup cache TTL: `jairouter.security.blacklist.cache-ttl-seconds` (default `60`). Adds and removals invalidate the affected entry **immediately**; the TTL only bounds "another replica changed the list and this replica has not seen it yet" — lower it for faster convergence at the cost of more database reads.

### Multiple replicas

Cleanup is **scheduled independently per replica**, with no cross-replica lock:

- `lastCleanupAt` in the statistics reflects **this replica's** last run that actually marked something, so values may differ between replicas;
- concurrent cleanup is idempotent (both steps are conditional) and will not corrupt data, though it may run redundantly.

## Troubleshooting

| Symptom | Cause | Fix |
|---------|-------|-----|
| A listed IP is still allowed through | IP enforcement is off by default (`jairouter.security.blacklist.ip-enforcement-enabled=false`); DEVICE has no caller | Set `jairouter.security.blacklist.ip-enforcement-enabled` to `true`, or block it in the reverse proxy / WAF |
| Adding `TOKEN` returns `400 INVALID_PARAM` | This ledger no longer accepts `TOKEN` additions (issue #1863) | Use `/api/auth/jwt/revoke`; historical `TOKEN` rows remain listable/removable |
| A revoked token still works | Revocation uses the JWT authentication blacklist, not the `TOKEN` ledger | Use `/api/auth/jwt/revoke`; make sure `jairouter.security.jwt.blacklist-enabled` is `true`, and share the blacklist store (Redis) across replicas |
| `400 INVALID_TYPE` | `type` was set to a type that does not exist, such as `USER` | Use only `IP` / `DEVICE` (`TOKEN` may be used to list historical rows) |
| Adding the same target fails | The unique constraint on `(blacklist_type, target_value)` applies | Remove the original entry or use a different target value |
| `expiresAt` did not expire as expected | The add endpoint accepts `expiresInSeconds` (relative seconds), not an `expiresAt` timestamp | Convert to seconds, or correct it in the console afterwards |
| Only part of a batch was added | The response is just the success count; failure reasons only go to the log | Look for `批量添加黑名单失败: type=…` in the warn log |

## Related documentation

- [API key management](api-key-management.md)
- [JWT authentication](jwt-authentication.md)
- [Security troubleshooting](troubleshooting.md)
- [Audit log management](audit-log-management.md)
