# Cost Budgets

A cost budget is a **soft budget**: it draws a line for recorded cost by scope, period and currency, and
signals when spending crosses it. It **never** intercepts model requests, rejects calls or deducts from a
request quota; the gateway keeps forwarding even when the level is already `EXCEEDED`. To reject traffic
by request count or token limit, keep using the existing request quota
(see [Quota Management](../configuration/quota.md)); a hard cap that rejects calls based on cost amount
is outside the scope of 3.11.

> Budgets depend on `token_usage.cost_amount`, so model prices must be configured first (see
> [Cost Accounting and Reconciliation](cost-accounting.md)). Usage without a price does not enter a budget
> and is not counted as zero.

## Budget dimensions

A budget is uniquely identified by four dimensions: `scopeType`, `scopeId`, `period`, `currency`.

| Field | Values | Meaning |
| --- | --- | --- |
| `scopeType` | `GLOBAL`, `API_KEY` | `GLOBAL` covers all priced cost in the platform; `API_KEY` aggregates only the chosen API key |
| `scopeId` | `*` for `GLOBAL`; the API key ID for `API_KEY` | The API key ID matches `token_usage.api_key_id`; it is **not** the key secret and not the display name |
| `period` | `DAILY`, `MONTHLY` | Rolls over on a local calendar day or month in the server time zone |
| `currency` | `USD`, `CNY`, `EUR`, `JPY`, `GBP` | Trimmed and upper-cased on write; other currencies are rejected and there is no default currency |
| `limitAmount` | Decimal number greater than 0 | At most 8 fractional digits and 10 integer digits; responses use a decimal JSON string, requests accept a string or a number (strings recommended) |
| `enabled` | Boolean, defaults to `true` | When disabled, configuration and status queries remain available, but patrol alerts stop and the Gauge is removed |

**JSON representation of amounts.** Budget responses serialize `limitAmount`, `spentAmount`, `remainingAmount` and `utilizationRatio` as decimal JSON strings, not JSON numbers. This keeps every valid `DECIMAL(18,8)` value exact in browsers instead of rounding it through `Number` or turning tiny amounts into scientific notation. The console keeps the value as a string from pre-filling the form through validation and submission. Requests still accept either JSON strings or JSON numbers so existing clients do not have to migrate immediately, but a number beyond JavaScript's safe integer or precision range may already be rounded before serialization; new clients should send strings. The cost report's `byCurrency[].totalCost` follows the same convention.

Rules:

- **Each budget looks at its own currency only.** There is no exchange-rate conversion and no cross-currency
  total. Several budgets may use the same currency.
- **One charge can count toward several budgets**, for example a `GLOBAL` budget and several `API_KEY`
  budgets. Each budget calculates independently; do not add the "spent" values of multiple budgets to get
  platform total cost.
- `(scopeType, scopeId, period, currency)` is unique. Creating a duplicate or updating a budget into a
  duplicate returns `409`.
- Disabling is not deleting. Disabling stops patrol alerts but leaves real-time status visible; re-enabling
  resumes it. Deleting removes the budget configuration and its alert deduplication state, without touching
  any historical usage rows.

## How usage and levels are calculated

### Windows

- `DAILY`: `00:00` local server time today (inclusive) up to `00:00` tomorrow (exclusive).
- `MONTHLY`: `00:00` on day 1 of the current local month (inclusive) up to `00:00` on day 1 of the next
  month (exclusive).

`windowStart` and `windowEnd` in a status response are the window used for that calculation. The time zone
comes from the JVM default of the deployment; there is currently no per-budget time-zone setting, so check
the server time zone before reconciling across zones.

### Spent, remaining and utilization

`spentAmount` is the sum of costs from `token_usage` rows in the window that satisfy all of:

- `occurred_at >= windowStart` and `occurred_at < windowEnd`;
- `cost_currency` equals the budget currency;
- `cost_amount` and `cost_currency` are both non-null.

A `GLOBAL` budget does not filter by API key; an `API_KEY` budget additionally requires `api_key_id` to equal
`scopeId`. **Usage already recorded earlier in the same window counts, even if it predates budget creation**,
and a later price change does not rewrite historical cost. Unpriced rows (`cost_amount IS NULL` or
`cost_currency IS NULL`) do not enter `spentAmount`; the cost report reports their count and token usage
separately.

Derived fields:

- `remainingAmount = max(limitAmount - spentAmount, 0)`; the remainder does not go negative.
- `utilizationRatio = spentAmount / limitAmount`, rounded `HALF_UP` to 6 decimal places. It is a ratio,
  not a percentage, and **may exceed 1** (for example `1.5` means 150%). The console progress bar clamps
  only its visual fill; the text shows the true ratio.
- `evaluatedAt` is when this read-time calculation ran; the status endpoint calculates on demand and does
  not depend on a patrol run having populated the gauges.

### Level thresholds

The thresholds use exact decimal comparison, not the already-rounded `utilizationRatio`:

| `level` | Meaning | Condition |
| --- | --- | --- |
| `OK` | Normal | `spentAmount < limitAmount × 80%` |
| `WARNING` | Warning | `limitAmount × 80% <= spentAmount < limitAmount` |
| `EXCEEDED` | Over budget | `spentAmount >= limitAmount` |

For a limit of `100.00`: `79.99` spent is `OK`, `80.00` enters `WARNING`, `99.99` is still `WARNING`,
`100.00` enters `EXCEEDED`, and `150.00` gives a ratio of `1.500000` while staying `EXCEEDED`.

Disabled budgets still return a status (with `enabled=false` and a real-time level), but patrol skips them
as described below.

## Patrol, alerts and metrics

A blocking scheduler thread patrols all **enabled** budgets every `fixedDelay` of 60 seconds, one by one.
Each budget is guarded separately: a failed query for one budget does not stop the others. For every
enabled budget it recalculates the status, refreshes the gauges, and emits a signal only when the level
really rises to one that has not yet been alerted in this window.

### Deduplication and when signals fire

- State lives in `cost_budget_state`: one row per budget recording the `alerted_level` for the current
  window (`0` none, `1` `WARNING`, `2` `EXCEEDED`).
- Within one budget and one window, each level is alerted at most once: `OK → WARNING → EXCEEDED` fires each
  level at most once. If one patrol run jumps from `OK` straight to `EXCEEDED`, only `EXCEEDED` fires and
  `WARNING` is not sent later. Staying above a threshold does not repeat the alert; dropping back to `OK`
  and rising again in the same window also does not repeat a level that has already fired.
- A new window resets the alerted level; the first patrol in the new window puts `alerted_level` back to 0
  and starts again.
- Disabling and re-enabling does not clear the deduplication state in the same window. Changing scope
  type, scope ID, period or currency deletes the alert state for that budget; changing only the limit or
  enabled flag does not reset it.
- The update conditionally advances `alerted_level` in the database (compare-and-swap). When several
  replicas share a database and patrol at once, only the replica whose update advances the state records
  the counter, publishes the in-process event and writes the log line. This is deduplication, not reliable
  message delivery: a process exit between committing the state and emitting the signal may lose that one
  signal.
- **There is no recovery notification.** Falling back to `OK` does not send an "all clear" alert.

### Observable signals

When patrol reaches a newly alerted level it:

1. Writes one `WARN` structured log line shaped like
   `Cost budget threshold reached: level=... budgetId=... scopeType=... period=... currency=... limit=... spent=... ratio=... windowStart=... windowEnd=...`. The log **omits** `scopeId`, so an API key ID does not enter the log.
2. Increments `<prefix>budget_threshold_reached_total{level="warning"|"exceeded"}` for that level.
3. Publishes the in-process Spring event `CostBudgetThresholdReachedEvent` carrying the budget ID, scope,
   period, currency, limit, spent, level, window bounds and `reachedAt`. The repository ships no external
   push channels such as email, webhooks or enterprise chat; configure external notifications from the
   metrics or logs if needed.

Each patrol also refreshes three gauges for enabled budgets:

| Metric | Type | Meaning | Labels |
| --- | --- | --- | --- |
| `<prefix>budget_spend_amount` | Gauge | Spent in the current window | `budget_id`, `scope_type`, `period`, `currency` |
| `<prefix>budget_limit_amount` | Gauge | Budget limit | Same |
| `<prefix>budget_utilization_ratio` | Gauge | Spent / limit (a ratio, not a percentage) | Same |

`<prefix>` comes from `monitoring.prefix` (default `jairouter`), producing `jairouter_`; an empty
`monitoring.prefix` leaves the metric names without a prefix. Neither metrics nor logs include `scopeId`.
Only enabled budgets whose API key still exists (for `API_KEY` budgets) appear as gauges; budgets that are
disabled, deleted or tied to a deleted API key disappear after the next patrol. The status endpoint does not
refresh gauges; a new or newly enabled budget appears no later than the next patrol run (normally within 60
seconds, plus execution time).

Creating, updating or deleting through the configuration API immediately removes that budget's gauge; the
next patrol creates it again or keeps it removed according to the latest configuration. The threshold
counter never decreases; after a process restart Micrometer starts it from 0 as usual.

### Known limits and delay

- **A soft budget is not on the request path.** It does not use the quota ledger reservation or settlement
  path and never changes `failOpen`/`failClose`, rate limiting or model selection.
- **Patrols lag.** The interval is `fixedDelay` from the end of one run to the start of the next, so metrics
  and alerts can trail by one cycle (60 seconds) plus execution time. The real-time status endpoint is not
  subject to this delay.
- **Usage recording is asynchronous and best-effort.** `recordTokenUsage` runs outside the request critical
  path and swallows exceptions after logging at `ERROR`; it shares no transaction with the request and has no
  outbox. If a usage row fails to persist, neither budgets nor the cost report can see it, and budget data
  does not backfill the missing row.
- **Budgets after an API key is deleted.** Its `API_KEY` budget row is kept, and the status endpoint still
  calculates it from historical usage in the window; however, patrol skips that budget (no alerts and no
  gauge). An administrator can disable it, change its limit or delete it. Creating an `API_KEY` budget or
  rebinding an existing budget to another API key requires the target key to exist (otherwise `400`); a
  budget whose key was deleted can still update its other fields while keeping the original `scopeId`.
- **Pricing is out of scope.** Excluding unpriced usage does not mean it consumes no provider credit. Fix
  prices with the methods on the cost accounting page and watch the unpriced figures.
- Hard cost caps (rejecting over-budget traffic), finer dimensions such as user/model/service, per-budget
  time zones or custom alert percentages are not implemented in 3.11.

## Console

- **Quota Runtime Configuration** page, **Cost Budgets** section: lists scope, period, currency, limit and
  state; supports create, edit, enable/disable and delete. Writes require `config:quota:write`; read-only
  users do not see write buttons.
- **Quota Usage Monitoring** page, **Cost Budget Status** section: shows spent, limit, remaining,
  utilization, level (normal/warning/over budget), window and evaluation time, and marks disabled budgets.
  Values stay separate per currency with no conversion or grand total; read-only users holding
  `monitoring:quota:read` can view it.
- **Token Usage Analysis** page shows the cost report by currency, described in
  [Cost Accounting and Reconciliation](cost-accounting.md#cost-report-by-currency).

## API

Only the `data` part of `RouterResponse` is shown below; every real response is wrapped in the usual
`RouterResponse` envelope. All timestamps are ISO-8601 local date-times without an offset, for example
`2026-12-26T03:00:00`. The endpoints reuse existing quota permissions; no new permission code was added.

| Method and path | Permission | Meaning |
| --- | --- | --- |
| `GET /api/config/quota/budgets` | `config:quota:read` | List budgets; optional query parameters `scopeType`, `scopeId`, `period`, `currency`, `enabled` |
| `POST /api/config/quota/budgets` | `config:quota:write` | Create a budget; returns `201` |
| `PUT /api/config/quota/budgets/{id}` | `config:quota:write` | Update a budget; omitted or `null` fields keep their previous values |
| `DELETE /api/config/quota/budgets/{id}` | `config:quota:write` | Delete the budget and its alert state; returns an empty `data` |
| `GET /api/monitoring/quota/budgets` | `monitoring:quota:read` | List real-time status for every budget, including disabled ones |
| `GET /api/monitoring/quota/budgets/{id}` | `monitoring:quota:read` | Get one real-time status; `404` when missing |

Errors: a missing body, invalid enum, unsupported currency, invalid amount, empty `API_KEY` `scopeId` or a
non-existent key for `API_KEY` returns `400`; a missing budget returns `404`; a dimension conflict returns
`409`. For `GLOBAL`, configuration updates normalize `scopeId` to `*`; for `API_KEY`, `scopeId` is kept and
checked against the key index.

### Create and partial update examples

```bash
POST /api/config/quota/budgets
Content-Type: application/json

{
  "scopeType": "GLOBAL",
  "scopeId": "*",
  "period": "MONTHLY",
  "currency": "USD",
  "limitAmount": "100.00",
  "enabled": true
}
```

`data` of the `201 Created` response:

```json
{
  "id": 1,
  "scopeType": "GLOBAL",
  "scopeId": "*",
  "period": "MONTHLY",
  "currency": "USD",
  "limitAmount": "100.00",
  "enabled": true,
  "createdAt": "2026-12-26T03:00:00",
  "updatedAt": "2026-12-26T03:00:00"
}
```

For a budget on one API key, use `scopeType: "API_KEY"` and the key's ID, for example:

```json
{
  "scopeType": "API_KEY",
  "scopeId": "key_abc123",
  "period": "DAILY",
  "currency": "CNY",
  "limitAmount": "20.00"
}
```

A partial update that disables the budget and raises the limit to `150.00`:

```bash
PUT /api/config/quota/budgets/1
Content-Type: application/json

{ "limitAmount": "150.00", "enabled": false }
```

### Status response example

```json
{
  "budgetId": 1,
  "scopeType": "GLOBAL",
  "scopeId": "*",
  "period": "MONTHLY",
  "currency": "USD",
  "limitAmount": "100.00",
  "spentAmount": "83.20",
  "remainingAmount": "16.80",
  "utilizationRatio": "0.832000",
  "level": "WARNING",
  "enabled": true,
  "windowStart": "2026-12-01T00:00:00",
  "windowEnd": "2027-01-01T00:00:00",
  "evaluatedAt": "2026-12-26T03:00:00"
}
```

This is a real-time calculation at one instant; `evaluatedAt` advances with each status request. See
"Usage and levels" above for the field definitions.

## Upgrade note for existing PostgreSQL deployments

Besides creating `cost_budget` and `cost_budget_state`, the v3.11 V32 migration adds
`idx_token_usage_api_key_occurred (api_key_id, occurred_at)` and
`idx_token_usage_currency_occurred (cost_currency, occurred_at)` on the existing `token_usage` table.
Inside a Flyway transaction the script can only use a regular `CREATE INDEX`, which blocks writes while a
large index builds. In a maintenance window you can first run `CREATE INDEX CONCURRENTLY IF NOT EXISTS ...`
for the same definitions and then let the migration run: the script uses `IF NOT EXISTS` and skips indexes
that already exist. The two `cost_budget` tables are new, so they do not need this treatment. H2 and
PostgreSQL migration scripts must stay semantically paired.
