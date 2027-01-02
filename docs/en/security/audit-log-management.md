# Audit Log Management

<!-- 版本信息 -->
> **Document Version**: 1.8.0
> **Last Updated**: 2026-12-02
> **Git Commit**: fe9aa575
> **Author**: Lincoln
<!-- /版本信息 -->

## Overview

JAiRouter keeps auditing data in two independent places:

- **Security audit events** are written to the `security_audit` table. Event types are defined by the `org.unreal.modelrouter.common.dto.AuditEventType` enum (36 types today) and cover JWT tokens, API keys, security events, data protection and system events. The query endpoints live under `/api/security/audit/extended/**`.
- **Console operation auditing** is written to the `config_audit_log` table. It records who performed which write operation on which path, and how it ended. Records can be correlated with trace data through `traceId`.

> Both tables are written by JPA entities (`SecurityAuditEventEntity` and `ConfigAuditLogEntity`). No API updates audit rows; the cleanup task only deletes rows past their retention period.

## Features

### Core capabilities

- **Key event capture**: JWT issuance, refresh, revocation and validation; API key creation, rotation and revocation; authentication and authorization failures; data sanitization; configuration changes
- **Structured storage**: uniform columns, queryable by user, event type, client IP, risk level and time range
- **Risk-based retention**: the cleanup task applies separate retention windows for `LOW`, `MEDIUM`, `HIGH` and `CRITICAL`
- **Observability**: the write funnel publishes Prometheus metrics (see "Monitoring and Alerting")

### Audit log types

Event types follow `AuditEventType`; grouped by category:

| Category | Event types |
|----------|-------------|
| **Authentication and JWT** | `JWT_TOKEN_ISSUED`, `JWT_TOKEN_REFRESHED`, `JWT_TOKEN_REVOKED`, `JWT_TOKEN_VALIDATED`, `JWT_TOKEN_EXPIRED` |
| **API key** | `API_KEY_CREATED`, `API_KEY_USED`, `API_KEY_UPDATED`, `API_KEY_ROTATED`, `API_KEY_REVOKED`, `API_KEY_EXPIRED`, `API_KEY_BATCH_IMPORT`, `API_KEY_MISSING`, `API_KEY_INVALID`, `API_KEY_VALIDATION_FAILED` |
| **Security events** | `SECURITY_ALERT`, `SUSPICIOUS_ACTIVITY`, `AUTHENTICATION_FAILED`, `AUTHORIZATION_FAILED`, `BRUTE_FORCE_ATTEMPT` |
| **Data protection** | `DATA_SANITIZATION`, `RESPONSE_SANITIZATION`, `FULL_CONTENT_ACCESS`, `RECORD_LEVEL_CHANGE` |
| **Access accounts (SLA)** | `SLA_BOOTSTRAP_ISSUED`, `SLA_BOOTSTRAP_CONSUMED`, `SLA_REFRESH`, `SLA_CREDENTIAL_REVOKED`, `SLA_ACCOUNT_CREATED`, `SLA_ACCOUNT_DISABLED`, `SLA_ACCOUNT_ENABLED` |
| **System and configuration** | `SYSTEM_CLEANUP`, `MONITORING_CONFIG_CHANGED`, `LOGIN_GUARD_CONFIG_CHANGED`, `LOGIN_GUARD_UNLOCKED`, `ADAPTER_TEST_EXECUTED`, `ALERT_RULE_CREATED`, `ALERT_RULE_UPDATED`, `ALERT_RULE_DELETED`, `ALERT_RULE_STATUS_CHANGED` |

## Audit Log Structure

### Log fields

Columns of the `security_audit` table (entity `SecurityAuditEventEntity`):

| Field | Type | Description |
|-------|------|-------------|
| `id` | bigint | Generated primary key |
| `event_id` | varchar(255) | Unique event identifier |
| `event_type` | varchar(100) | Event type, see the table above |
| `event_category` | varchar(50) | Category (authentication / API key / security / data protection / system) |
| `user_id` | varchar(255) | Related user |
| `resource_id` | varchar(255) | Resource identifier (token ID, API key ID, ...) |
| `client_ip` | varchar(50) | Client IP |
| `user_agent` | varchar(500) | Client user agent |
| `timestamp` | timestamp | When the event happened |
| `resource` | varchar(500) | Resource description |
| `action` | varchar(100) | Action |
| `details` | varchar(1000) | Event details |
| `success` | boolean | Whether the operation succeeded |
| `failure_reason` | varchar(1000) | Failure reason |
| `metadata` | text | Extra metadata (JSON) |
| `request_id` | varchar(255) | Request identifier |
| `session_id` | varchar(255) | Session identifier |
| `geo_location` | varchar(100) | Geographic location (supplied by the writer, may be empty) |
| `device_info` | varchar(500) | Device information (supplied by the writer, may be empty) |
| `risk_level` | varchar(20) | Risk level (`LOW`, `MEDIUM`, `HIGH`, `CRITICAL`) |
| `created_at` | timestamp | When the row was persisted |

Indexes exist on `timestamp`, `user_id`, `event_type`, `client_ip`, `event_category`, `resource_id` and `risk_level`.

### Log example

```json
{
  "id": "7a1f0c2e-2b7f-4d4c-9a51-0f2a5c31d9e4",
  "type": "API_KEY_REVOKED",
  "eventCategory": "API_KEY",
  "riskLevel": "MEDIUM",
  "userId": "admin",
  "resourceId": "key_01HXYZ",
  "action": "REVOKE",
  "details": "API key revoked",
  "ipAddress": "192.168.1.100",
  "userAgent": "Mozilla/5.0",
  "success": true,
  "timestamp": "2026-12-02T10:30:00",
  "metadata": {
    "keyPrefix": "sk-abc"
  }
}
```

## Querying Audit Logs

### Through the admin console

The "Audit Logs" page is routed at `/audit-logs` and requires the `security:audit:read` permission. The tracing page (`/tracing`) uses the same permission and also shows the related configuration audit records.

### Through the API

All endpoints live under `/api/security/audit/extended` and are served by `ExtendedSecurityAuditController`. Queries default to the **last 7 days**; `size` is capped at **100** (anything larger is treated as 100) and `page` defaults to 0. Time parameters use ISO local date-time, for example `2026-11-25T00:00:00`.

#### Query JWT token events

```http
GET /api/security/audit/extended/jwt-tokens?startTime={start}&endTime={end}&userId={user}&tokenId={id}&ipAddress={ip}&success={bool}&page=0&size=20
X-Jairouter-Token: {token}
```

Event types are fixed to `JWT_TOKEN_ISSUED`, `JWT_TOKEN_REFRESHED`, `JWT_TOKEN_REVOKED`, `JWT_TOKEN_VALIDATED` and `JWT_TOKEN_EXPIRED`.

#### Query API key events

```http
GET /api/security/audit/extended/api-keys?startTime={start}&endTime={end}&keyId={keyId}&operatorId={user}&ipAddress={ip}&success={bool}&page=0&size=20
X-Jairouter-Token: {token}
```

Event types are fixed to `API_KEY_CREATED`, `API_KEY_USED`, `API_KEY_REVOKED`, `API_KEY_EXPIRED` and `API_KEY_UPDATED`.

#### Query security events

```http
GET /api/security/audit/extended/security-events?startTime={start}&endTime={end}&userId={user}&ipAddress={ip}&page=0&size=20
X-Jairouter-Token: {token}
```

Event types are fixed to `SECURITY_ALERT`, `SUSPICIOUS_ACTIVITY`, `AUTHENTICATION_FAILED` and `AUTHORIZATION_FAILED`.

#### Query with combined conditions

```http
POST /api/security/audit/extended/query
X-Jairouter-Token: {token}
Content-Type: application/json
```

The request body maps to `AuditEventQuery`:

```json
{
  "startTime": "2026-11-25T00:00:00",
  "endTime": "2026-12-02T00:00:00",
  "eventTypes": ["API_KEY_REVOKED", "SUSPICIOUS_ACTIVITY"],
  "userId": "admin",
  "resourceId": "key_01HXYZ",
  "action": "REVOKE",
  "ipAddress": "192.168.1.100",
  "success": true,
  "page": 0,
  "size": 20,
  "sortBy": "timestamp",
  "sortDirection": "DESC"
}
```

Responses are wrapped in `RouterResponse<ExtendedAuditQueryResponse>`:

```json
{
  "success": true,
  "message": "Operation succeeded",
  "data": {
    "events": [
      {
        "id": "7a1f0c2e-2b7f-4d4c-9a51-0f2a5c31d9e4",
        "type": "API_KEY_REVOKED",
        "eventCategory": "API_KEY",
        "riskLevel": "MEDIUM",
        "userId": "admin",
        "resourceId": "key_01HXYZ",
        "action": "REVOKE",
        "ipAddress": "192.168.1.100",
        "success": true,
        "timestamp": "2026-12-02T10:30:00"
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 150,
    "totalPages": 8,
    "startTime": "2026-11-25T00:00:00",
    "endTime": "2026-12-02T00:00:00",
    "eventCategory": "ALL",
    "generatedAt": "2026-12-02T10:30:05"
  },
  "timestamp": "2026-12-02 10:30:05"
}
```

#### Statistics and reports

```http
GET /api/security/audit/extended/statistics/extended?startTime={start}&endTime={end}
GET /api/security/audit/extended/reports/security?startTime={start}&endTime={end}
X-Jairouter-Token: {token}
```

Both return `RouterResponse<Map<String, Object>>`: the statistics endpoint returns grouped counts by type, user and IP; the report endpoint returns `reportPeriod`, `jwtOperations`, `apiKeyOperations`, `securityEvents`, `operationsByType`, `operationsByUser` and `topIpAddresses`.

#### Look up by user or IP

```http
GET /api/security/audit/extended/users/{userId}/events?page=0&size=20
GET /api/security/audit/extended/ip-addresses/{ipAddress}/events?page=0&size=20
X-Jairouter-Token: {token}
```

#### Batch writes and test data

```http
POST /api/security/audit/extended/events/batch
POST /api/security/audit/extended/test-data/generate
```

The first accepts a list of events for batch persistence; the second generates test audit events. Both are operational and test endpoints and should be restricted in production.

## Configuration Change Auditing

### Automatic recording

Since `3.8.8`, `ConsoleAuditWebFilter` publishes audit events for **write operations** issued by the admin console (issue `#1160`):

- Paths: `/admin/api/**` and `/api/**`
- Only write methods such as `POST`, `PUT`, `PATCH` and `DELETE`
- The operation name must be registered in the `ConsoleOperationNames` table; unregistered paths (for example login endpoints under `/api/auth/**`) produce no record
- The filter publishes an `AuditLogEvent`; `ConfigAuditEventListener` persists it asynchronously after the transaction commits. Audit failures only emit a debug log and never affect the business response
- The `traceId` from the event is also stored in `config_audit_log.trace_id` so operations can be correlated with traces

### What is recorded

Each record contains:

1. **Operation name**: resolved by `ConsoleOperationNames` from the HTTP method and path
2. **Entity information**: entity type and entity identifier (`entity_type` / `entity_id`)
3. **Request metadata**: HTTP method, path, response status and duration
4. **Operator and trace**: `user_id` and `traceId`
5. **Timestamp**: when the event happened

> **Request bodies are not recorded**: console write bodies may carry credentials or secrets, so only "who did what to which resource and how it ended" is stored.
>
> **Before and after values are not stored yet**: `ConfigChangeAuditService` (backed by `config_change_audit_log`, which has `old_value` and `new_value`) is implemented but currently has no caller, so that table receives no rows. Auditing shows which path changed, but not the new value.

### Config audit table structure

`config_audit_log` (`ConfigAuditLogEntity`, see `V1__baseline.sql` and `V14__config_audit_trace_id.sql`):

```sql
create table config_audit_log (
    id bigint generated by default as identity,
    timestamp timestamp(6) with time zone not null,
    change_type varchar(50) not null,
    entity_type varchar(50),
    entity_id varchar(100),
    service_type varchar(100),
    user_id varchar(100),
    description varchar(500),
    new_config text,
    old_config text,
    trace_id varchar(64),
    primary key (id)
);
```

## Log Management

### Log cleanup

`AuditLogCleanupTask` runs daily at 02:00 by default. Its settings live under `jairouter.security.audit` (`config/auth/audit.yml`):

```yaml
jairouter:
  security:
    audit:
      enabled: true
      retention-days: 90          # default retention
      cleanup-schedule: "0 0 2 * * *"
      retention-by-risk-level:
        LOW: 30
        MEDIUM: 90
        HIGH: 365
        CRITICAL: 730             # 2 years
```

The task runs once per risk level. Setting a level to `0` or a negative value keeps that level forever. There is no additional constraint such as `min-retention-days`; retention is fully determined by the two keys above.

### Log archiving

This version does **not** provide built-in archiving and has no archive/export configuration keys — the related fields and keys were removed (issue #1875), so setting them has no effect, and there is no implementation that writes to S3, OSS or a local archive directory.

For long-term retention, back up at the database level and store copies off-site (see the next section).

### Log backup

Audit data lives in the database, so back it up like the rest of the database. With PostgreSQL:

```bash
pg_dump -h localhost -U postgres -d modelrouter \
  -t security_audit -t config_audit_log \
  -f audit-backup-$(date +%Y%m%d).sql
```

Recommendations:

- Tier backups by retention strategy (frequent for recent data, sparse for older data)
- Encrypt backup files and store them off-site
- Run restore drills regularly to confirm backups are usable

## Monitoring and Alerting

### Metrics

- `jairouter_audit_events_total`: total audit events (Counter)
- `jairouter_audit_events_success_total`: successful events (Counter)
- `jairouter_audit_events_failure_total`: failed events (Counter)
- `jairouter_audit_event_write_duration_seconds`: audit write duration (Timer)
- `jairouter_audit_total_events`: cumulative processed events (Gauge)

> These metrics are published by the write funnel of the **default implementation** `ExtendedSecurityAuditServiceImpl` (issue #396).
> The names previously listed on this page (`jairouter_audit_logs_total`, `_by_operation`, `_by_status`, `_failed`) do **not** exist in code and have been corrected.

### Alert configuration

Security alerts are configured under `jairouter.security.monitoring.alerts` (the `jairouter.security.audit-log.alerts.*` prefix used earlier in this page does not exist in code and has been corrected):

```yaml
jairouter:
  security:
    monitoring:
      alerts:
        enabled: true
        thresholds:
          # Thresholds are counts within a window
          authentication-failure-count: 5
          authentication-failure-window-minutes: 5
          suspicious-ip-count: 10
          suspicious-ip-window-minutes: 10
          sanitization-count: 100
          sanitization-window-minutes: 60
          jwt-failure-count: 20
          jwt-failure-window-minutes: 10
          cooldown-minutes: 15
```

Alerts surface as the Prometheus metric `jairouter.security.violations` and WARN logs (`安全告警触发: type=..., severity=...`).

## Best Practices

### 1. Audit regularly

- Review critical configuration changes weekly
- Generate audit reports monthly
- Run quarterly compliance reviews

### 2. Protect the logs

- Grant read-only access to audit data
- Keep database accounts on least privilege
- Encrypt backups and store them off-site

### 3. Correlate events

- Combine sign-in logs with operation logs
- Look for unusual operation patterns
- Investigate potential security risks

### 4. Compliance

- Meets level-2 of China's classified protection scheme
- Aligns with GDPR data protection
- Supports SOX audit requirements

## Troubleshooting

### Common issues

#### 1. No audit records

**Possible causes**:
- Auditing is disabled
- The write path is not covered by auditing (console auditing only records registered operation names)
- Database connectivity or table space problems

**Solutions**:
1. Check `jairouter.security.audit.enabled`
2. Make sure the operation is a write method under `/admin/api/**` or `/api/**` whose operation name is registered in `ConsoleOperationNames`
3. Look for `Failed to persist audit log` in logs and check database connectivity

#### 2. Slow queries

**Possible causes**:
- Time range too wide
- Data volume larger than expected

**Solutions**:
1. Narrow `startTime` / `endTime`, or filter further by `userId` / `eventType`
2. Confirm the `security_audit` indexes exist (all seven are declared on the entity)
3. Purge old data according to the retention policy

## Related Documentation

- [API Key Management Guide](api-key-management.md)
- [JWT Authentication Configuration](jwt-authentication.md)
- [Security Blacklist Management](blacklist-management.md)
- [Data Sanitization Configuration](data-sanitization.md)
