# Custom Alert Rules

Custom alert rules evaluate threshold conditions over the persisted call history and token usage: each evaluation round aggregates one allowlisted metric over a time window, runs it through a state machine, and records firing history; it also emits Prometheus metrics and structured business event logs. This page covers rule creation, enable/disable, history queries and the console page. The Prometheus alert rules in `alert_rules_guide.md` and the existing alert components are a separate path; custom alert rules do not replace them.

## Scope

- Five allowlisted metrics: `REQUEST_COUNT`, `ERROR_RATE`, `LATENCY_AVG_MS`, `TOKEN_TOTAL`, `COST_AMOUNT`.
- Threshold and windows: `operator` (`GT`/`GTE`/`LT`/`LTE`), `threshold`, `window_seconds`, `for_seconds`, `cooldown_seconds`.
- Scopes: `GLOBAL`, `API_KEY`, `MODEL`, `PROVIDER`, `SERVICE_TYPE` (with one scope value).
- Evaluation and state machine: `OK`/`PENDING`/`FIRING`/`RESOLVED`, persisted with optimistic locking.
- History and outputs: paginated history queries, Prometheus metrics, structured business event logs, retention cleanup.
- Console page `/monitoring/alert-rules`; write actions require `monitoring:alertrules:write`.
- Not included: notification delivery (`webhook`/email and so on), percentile/QPS/cache-hit metrics, history backfill, rule templates and import/export, expressions or scripts.

> Data comes from persisted sample rows. Call history is written asynchronously in batches (samples are dropped when the buffer is full), and token usage is settled after a request ends. Therefore window aggregates do not match the real-time Micrometer metrics (`/actuator/prometheus`) value by value.

## Metric definitions

| Rule `metric` | Unit | Source | Definition | Threshold check |
| --- | --- | --- | --- | --- |
| `REQUEST_COUNT` | `requests` | `api_call_history` | `COUNT(*)` of persisted request rows in the window; excludes rate-limit/quota rejections | No extra limit |
| `ERROR_RATE` | `percent` | `api_call_history` | `SUM(CASE WHEN NOT is_success THEN 1 ELSE 0 END) / COUNT(*) * 100`; a 0–100 percentage, `null` when the denominator is 0 | Threshold must be in `[0, 100]` |
| `LATENCY_AVG_MS` | `ms` | `api_call_history` | `AVG(response_time_ms)` over rows with a non-null latency; `null` when there are no samples or all values are null; percentiles are not provided | No extra limit |
| `TOKEN_TOTAL` | `tokens` | `token_usage` | `SUM(total_tokens)`, including rows with `estimated = true` | No extra limit |
| `COST_AMOUNT` | `currency` | `token_usage` | `SUM(cost_amount) WHERE cost_currency = :currency`; unpriced rows (`cost_amount` is null) are excluded; no currency conversion | Threshold cannot be negative; `currency` is required |

- Comparison is `value <operator> threshold`; when the sample is `null` (no samples or a zero denominator) it counts as "no sample" and satisfies no condition.
- The time window for each metric is `[now - window_seconds, now)`, aggregated in the server time zone. Source retention is 30 days for `api_call_history` and 90 days for `token_usage` (see Configuration). A query timeout or error makes that rule's evaluation fail for the round and increments the failure counter; a failed sample is never replaced by 0.
- When `scope_type` is not `GLOBAL`, evaluation only aggregates samples whose dimension equals `scope_value`: `API_KEY` maps to `apiKeyId`, `MODEL` to `model`, `PROVIDER` to `provider`, and `SERVICE_TYPE` to `serviceType`.

## Rule model

Request body fields (shared by `POST` and `PUT`):

| Field | Required | Constraints and notes |
| --- | --- | --- |
| `name` | Yes | Unique; at most 128 characters after trimming |
| `description` | No | At most 512 characters |
| `metric` | Yes | `REQUEST_COUNT` / `ERROR_RATE` / `LATENCY_AVG_MS` / `TOKEN_TOTAL` / `COST_AMOUNT`; trimmed and upper-cased |
| `operator` | Yes | `GT` / `GTE` / `LT` / `LTE` |
| `threshold` | Yes | Big decimal literal (database column `DECIMAL(18,8)`); `ERROR_RATE` in `[0, 100]`, `COST_AMOUNT` cannot be negative |
| `windowSeconds` | No | Default 300, range `[60, 86400]` seconds |
| `forSeconds` | No | Default 0, range `[0, 86400]` seconds; how long the condition must hold, with evaluation interval granularity |
| `severity` | Yes | `INFO` / `WARNING` / `CRITICAL` |
| `scopeType` | Yes | `GLOBAL` / `API_KEY` / `MODEL` / `PROVIDER` / `SERVICE_TYPE` |
| `scopeValue` | Conditional | Must be empty for `GLOBAL`; otherwise required and at most 128 characters |
| `cooldownSeconds` | No | Default 0, range `[0, 86400]` seconds; minimum interval between reminders while `FIRING` |
| `currency` | Conditional | Required only for `COST_AMOUNT` and must be one of `USD`/`CNY`/`EUR`/`JPY`/`GBP`; must be empty for other metrics |
| `version` | No | Used by `PUT` only for optimistic locking; pass the `version` from the response, a mismatch returns `409` |

- `enabled` is not in the request body: a new rule is disabled by default; use `POST /{id}/enable` and `POST /{id}/disable` to toggle it.
- Invalid input returns `400 INVALID_PARAM`, with the field name in the error message.
- Duplicate names return `400`; creating beyond `max-rules` returns `400`; a version conflict returns `409 CONFLICT_STATE`.

## States and transitions

Each evaluation round reads all enabled rules and applies the following:

1. **No sample**: the state is unchanged (`last_value` and `last_sample_count` are cleared), only `last_evaluated_at` is updated, and no history row is written.
2. **`OK` or `RESOLVED` and the condition holds**: when `forSeconds <= 0` the rule moves directly to `FIRING` (writing a `FIRING` history row); otherwise it moves to `PENDING` and records `pending_since`.
3. **`PENDING` and the condition holds**: once the current time reaches `pending_since + for_seconds`, it moves to `FIRING`; otherwise it stays `PENDING`.
4. **`PENDING` and the condition does not hold**: back to `OK`.
5. **`FIRING` and the condition does not hold**: moves to `RESOLVED`, writes a `RESOLVED` history row with `reason` = `recovered`, and clears the duration/notification timestamps and `last_value`.
6. **`FIRING` and the condition holds**: stays `FIRING`. Only when `cooldownSeconds > 0` and `lastNotifiedAt` is empty or the cooldown has elapsed does it update `lastNotifiedAt` and emit a repeat reminder (event/log/counter `event=repeat`, no history row). With `cooldownSeconds = 0` no repeat reminder is produced.
7. `RESOLVED` is the snapshot of the just-recovered state; the next evaluation treats it like `OK`, and the state machine can enter `PENDING` or `FIRING` again.

The following write operations explicitly terminate a firing rule:

| Operation | Condition | History `reason` |
| --- | --- | --- |
| `PUT` update | A condition field (`metric`/`operator`/`threshold`/`windowSeconds`/`forSeconds`/`scopeType`/`scopeValue`/`currency`) changed and the current state is `FIRING` | `rule_updated` |
| `POST /{id}/disable` | The current state is `FIRING` | `rule_disabled` |
| `DELETE /{id}` | The current state is `FIRING` | `rule_deleted` |

- Changing only `name`/`description`/`severity`/`cooldownSeconds` does not terminate `FIRING`.
- The current implementation only resets on condition changes while `FIRING`; a `PENDING` rule is not immediately reset to `OK` after a condition change and transitions naturally in later evaluations.
- Deleting a rule removes the rule and state row but **keeps history**; querying history for a deleted rule id still returns rows.
- Each transition is a conditional update (`rule_id + state + version`); if another write wins the race, this round's transition is skipped with no history row and no event.

## Scheduling and concurrency

- The evaluation switch is `jairouter.monitoring.alert-rules.enabled` (default `true`); turning it off stops evaluation only, while rule CRUD and history queries keep working.
- The interval is `evaluation-interval-seconds` (default 30 seconds), clamped to `[10, 300]` seconds; the `@Scheduled` fixed delay and initial delay use the same value.
- Each round obtains a scheduled task lock (`alert-rule-evaluation`) so that only one replica runs at a time; skipping the round when the lock is unavailable. The lease follows the evaluation period.
- A single rule failure (exception, metric query timeout, etc.) only logs a warning and increments `alert_rule_evaluation_failures_total{rule_id}` without affecting other rules in the round; each round's duration goes to the evaluation duration Timer.
- Evaluation is a snapshot at evaluation time with no backfill; the effective granularity of `for_seconds` is the evaluation interval.

## History and outputs

### History queries

- `GET /api/monitoring/alert-rules/history`: global history page.
- `GET /api/monitoring/alert-rules/{id}/history`: history page for one rule (still works after the rule is deleted).

Query parameters: `from`, `to` (optional, ISO-8601; offsets are converted to the server time zone; `from` inclusive, `to` exclusive; `from` later than `to` returns `400`), `eventType` (optional, only `FIRING`/`RESOLVED`, any other value returns `400`), `page` (default 0), `size` (default 20, max 100). Rows are sorted by `occurredAt` desc, then `id` desc. History fields: `id`, `ruleId`, `ruleName`, `severity`, `metric`, `operator`, `threshold`, `metricValue`, `windowSeconds`, `forSeconds`, `scopeType`, `scopeValue`, `currency`, `windowStart`, `windowEnd`, `occurredAt`, `eventType`, `reason`.

### Cleanup

- Runs daily at `04:00` (`cron = "0 0 4 * * ?"`, blocking scheduler pool) under the lock `alert-rule-history.cleanup` (1-day lease).
- Retention days come from `history-retention-days` (default 90, `[1, 3650]`); rows with `occurredAt < now - retentionDays` are deleted in batches of 1000, up to 200000 rows per run.

### Prometheus metrics

Metric names use the `monitoring.prefix` (default `jairouter`) plus an underscore; the list below uses the default prefix:

| Metric | Type | Labels | Description |
| --- | --- | --- | --- |
| `jairouter_alert_rule_state` | Gauge | `rule_id`, `severity` | 0 = `OK`/`RESOLVED`, 1 = `PENDING`, 2 = `FIRING`; refreshed after evaluation and transitions, unregistered when the rule is deleted; a severity change rebuilds the Gauge with the new label |
| `jairouter_alert_rule_events_total` | Counter | `rule_id`, `severity`, `event` | `event` is `firing`/`resolved`/`repeat` |
| `jairouter_alert_rule_evaluation_duration_seconds` | Timer | none | Total duration of one evaluation round |
| `jairouter_alert_rule_evaluation_failures_total` | Counter | `rule_id` | Number of failed evaluations for a rule |

### Structured logs

Business events are written through `DefaultStructuredLogger.logBusinessEvent` (controlled by `jairouter.tracing.logging.structured-logging`):

- Event names: `alert_rule_fired`, `alert_rule_resolved`, `alert_rule_repeat`.
- Data fields: `ruleId`, `ruleName`, `severity`, `metric`, `value`, `threshold`, `operator`, `windowSeconds`, `forSeconds`, `windowStart`, `windowEnd`, `scopeType`, `scopeValue`.

Firing, recovery and repeat reminders are **not** written to the security audit; the security audit only records rule write operations (see Permissions and audit). The `repeat` event and Counter are produced only when `cooldownSeconds > 0` and the cooldown boundary is reached, and they do not write history.

## HTTP API

Base path `/api/monitoring/alert-rules`; responses use `RouterResponse` (`success`, `message`, `data`, `errorCode`, `timestamp`).

| Method and path | Description | Success status |
| --- | --- | --- |
| `GET /` | Paged list: `page` (default 0), `size` (default 20, max 100), `enabled`, `severity`, `metric`, `keyword` (matches name/description, case-insensitive); sorted by `id` desc | 200 |
| `POST /` | Create a rule with the request body from Rule model; disabled by default | 201 |
| `GET /{id}` | Rule detail; missing → 404 | 200 |
| `PUT /{id}` | Update a rule (`version` recommended) | 200 |
| `DELETE /{id}` | Delete a rule (history kept); returns the deleted rule view | 200 |
| `POST /{id}/enable` | Enable a rule (idempotent) | 200 |
| `POST /{id}/disable` | Disable a rule (idempotent) | 200 |
| `GET /metrics` | Catalog of configurable metrics (5 items with unit, source, retention, note, currency requirement) | 200 |
| `GET /history` | Global history page | 200 |
| `GET /{id}/history` | History page for one rule | 200 |

Create example:

```bash
curl -X POST "http://localhost:8080/api/monitoring/alert-rules" \
  -H "X-Jairouter-Token: $API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Model error rate too high",
    "description": "gpt-4o 5-minute error rate stays above 5% for 1 minute",
    "metric": "ERROR_RATE",
    "operator": "GTE",
    "threshold": 5.5,
    "windowSeconds": 300,
    "forSeconds": 60,
    "severity": "WARNING",
    "scopeType": "MODEL",
    "scopeValue": "gpt-4o",
    "cooldownSeconds": 600
  }'
```

Error codes: invalid parameters `400 INVALID_PARAM`; rule not found `404 NOT_FOUND`; optimistic lock conflict `409 CONFLICT_STATE`.

## Permissions and audit

| Permission code | Description | Default roles |
| --- | --- | --- |
| `monitoring:alertrules:read` | View rules, metric catalog and history | ADMIN, OPERATOR, VIEWER |
| `monitoring:alertrules:write` | Create, update, delete, enable and disable rules | ADMIN, OPERATOR |

- `USER` is not granted either code; rules are system-level configuration, and every account with read permission sees the same rules.
- Write operations are recorded in the security audit as `ALERT_RULE_CREATED`, `ALERT_RULE_UPDATED`, `ALERT_RULE_DELETED`, `ALERT_RULE_STATUS_CHANGED`, with additional data containing the rule `id`/`name` and the action (`CREATE`/`UPDATE`/`DELETE`/`ENABLE`/`DISABLE`); reads are not audited.

## Configuration

The configuration file is `config/monitor/alert-rules.yml` (imported by `application.yml` through `spring.config.import`), bound to `AlertRuleProperties`:

| Key | Default | Description |
| --- | --- | --- |
| `jairouter.monitoring.alert-rules.enabled` | `true` | Evaluation switch; `false` stops evaluation only and does not affect CRUD |
| `jairouter.monitoring.alert-rules.evaluation-interval-seconds` | `30` | Evaluation interval in seconds; values are clamped to `[10, 300]` |
| `jairouter.monitoring.alert-rules.max-rules` | `200` | Maximum number of created rules |
| `jairouter.monitoring.alert-rules.history-retention-days` | `90` | History retention in days, range `[1, 3650]` |

The usable retention for business metric sources comes from `jairouter.call-history.retention-days` (default 30) and `jairouter.monitoring.token-usage.retention-days` (default 90) and is shared with business metrics analysis; the Prometheus metric prefix comes from `monitoring.prefix` (default `jairouter`).

```yaml
jairouter:
  monitoring:
    alert-rules:
      enabled: true
      evaluation-interval-seconds: 30
      max-rules: 200
      history-retention-days: 90
```

## Console page

Route `/monitoring/alert-rules`; the menu entry is "Observability / Alert Rules" (Chinese: 运行观测 / 告警规则) and requires `monitoring:alertrules:read`.

- List: filters by keyword, enabled state, severity and metric; columns show metric/operator/threshold, scope, state (`OK`/`PENDING`/`FIRING`/`RESOLVED`), enabled switch and last evaluation time.
- Viewing rules, the metric catalog and history only requires read permission.
- Creating/editing, delete confirmation and the enable/disable switch are visible and usable only with `monitoring:alertrules:write`; without it the page is read-only.
- The history drawer supports time range and event type filters with paging; an empty state is shown when there is no data.
- Form validation covers the `ERROR_RATE` threshold range, currency required for `COST_AMOUNT`, scope value required for non-`GLOBAL` scopes, duration bounds and required enums; a failed save keeps the drawer open and shows the error message.

## Current limits and acceptance notes

- v1 has no notification delivery channel (`webhook`/email/SMS); outputs are only Prometheus metrics and structured logs.
- v1 has no latency percentiles/distribution, QPS, cache hits or rate-limit rejection metrics; rules cover only the five metrics above.
- No history backfill: a rule starts producing states and history from the next evaluation after it is enabled; when no state row exists before the first evaluation it is created as `OK`.
- Conditional updates do not reset `PENDING`; see States and transitions.
- Whether business event logs are persisted depends on the structured logging switch; Prometheus metrics depend on the `monitoring.prefix` prefix.
- E2E acceptance covers: create rule → enable → seed data → trigger evaluation → assert `FIRING` history with metrics/logs → restore data → `RESOLVED` history → disable; the acceptance record also lists the unimplemented items above.
