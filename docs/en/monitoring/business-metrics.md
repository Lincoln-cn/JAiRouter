# Business Metrics Analysis

Business metrics analysis aggregates the persisted call history (`api_call_history`) and token usage (`token_usage`) tables into 11 fixed business metrics. It powers the console page at `/monitoring/business-metrics` and four read-only HTTP endpoints. Queries are read-only: they create no tables, change no samples, and write no security audit events.

> Values come from persisted sample rows, not real-time streaming counters. Call history is written asynchronously in batches (samples are dropped when the buffer is full), and token usage is settled after each request. Both have write latency, so the numbers for the same window will not match Micrometer live metrics (`/actuator/prometheus`) one for one.

## Metric definitions

`BusinessMetricDefinition` is the single source of truth. `GET /api/monitoring/business-metrics/catalog` returns the same catalog and expressions that the console displays.

| Metric key | Name | Unit | Source | Expression and notes |
| --- | --- | --- | --- | --- |
| `request_count` | Requests | `requests` | `api_call_history` | `COUNT(*)`: persisted request rows in the window; rate-limit and quota rejections are not included (counted separately by the v3.13.1 [Rate-Limit Rejection Statistics](rejection-stats.md)) |
| `success_rate` | Success rate | `percent` | `api_call_history` | `SUM(CASE WHEN is_success THEN 1 ELSE 0 END) / COUNT(*) * 100`; returns `null` when the denominator is 0 |
| `error_rate` | Error rate | `percent` | `api_call_history` | `SUM(CASE WHEN NOT is_success THEN 1 ELSE 0 END) / COUNT(*) * 100` |
| `error_count` | Errors | `requests` | `api_call_history` | Number of rows where `is_success = false` |
| `latency_avg_ms` | Average latency | `ms` | `api_call_history` | `AVG(response_time_ms)`; `null` without samples or when all values are `NULL`; no percentiles |
| `prompt_tokens` | Prompt tokens | `tokens` | `token_usage` | `SUM(prompt_tokens)`, counting non-null values only |
| `completion_tokens` | Completion tokens | `tokens` | `token_usage` | `SUM(completion_tokens)`, counting non-null values only |
| `total_tokens` | Total tokens | `tokens` | `token_usage` | `SUM(total_tokens)`, including estimated values with `estimated = true` |
| `cost_amount` | Cost | `currency` | `token_usage` | `SUM(cost_amount) WHERE cost_currency = :currency`; `currency` is required, no exchange-rate conversion, rows without a price (`cost_amount IS NULL`) are excluded |
| `cost_per_request` | Cost per request | `currency/request` | `token_usage` (derived) | `SUM(cost_amount) / COUNT(*) WHERE cost_currency = :currency`; `COUNT(*)` counts **priced rows in that currency** |
| `cost_per_1k_tokens` | Cost per 1k tokens | `currency/1k_tokens` | `token_usage` (derived) | `SUM(cost_amount) / SUM(total_tokens) * 1000 WHERE cost_currency = :currency`; the denominator sums `total_tokens` over priced rows in that currency |

Value conventions:

- `success_rate` and `error_rate` are percentages from 0 to 100, rounded to 4 decimals with `HALF_UP`; average latency uses 2 decimals; costs and derived costs use 8 decimals.
- Without samples, or when the denominator is 0, `value` is `null` (serialized explicitly as JSON `null`); it **never falls back to 0**.
- `sampleCount` is the number of non-null rows that actually participate in that metric's aggregation: request counts use request rows, average latency counts only rows with a latency value, token metrics count rows with a non-null value for that field, and cost metrics count rows in the requested currency whose amount is non-null.
- Cost metrics only look at the single requested currency and never total across currencies; the response echoes the currency actually used (`currency` field and `meta.currency`).

## Sources and retention

| Source table | Retention property | Default | Notes |
| --- | --- | --- | --- |
| `api_call_history` | `jairouter.call-history.retention-days` | 30 days | Call records (asynchronous batch writes, dropped when the buffer is full); request count, success rate, error rate, error count, and average latency come from here |
| `token_usage` | `jairouter.monitoring.token-usage.retention-days` | 90 days | Token usage and settled costs; the eight token/cost metrics come from here |

- Both retention properties drive the cleanup job and query clamping.
- When a query spans multiple metrics, the clamp boundary uses the **smaller retention period among the requested metrics' sources**. As soon as one call-history metric is requested, the effective window only reaches back 30 days; token/cost-only queries reach back 90 days.

## Window, time zone, and clamping

- The range is a half-open interval `[from, to)` in ISO-8601 format. Values may carry a time zone offset (`2027-01-01T00:00:00+08:00` or `Z`); without an offset they are interpreted in the server local time zone.
- When `to` is omitted it defaults to now; when `from` is omitted it defaults to `to - 24 hours`. The default window is the last 24 hours.
- `from` must be earlier than `to`; a requested span longer than `max-range-days` (default 90 days) returns 400.
- Timestamps with an offset are converted into the server time zone (`ZoneId.systemDefault()`) before querying; timestamps without an offset are treated as server local time.
- The requested window is clamped: the start cannot be earlier than "now minus retention", and the end cannot be later than "now". `data.range` returns both the requested window (`from`/`to`) and the effective window (`effectiveFrom`/`effectiveTo`) plus the `clamped` flag.
- When the effective window is empty after clamping (for example, the whole range is older than retention), the endpoint returns 400 saying the range is outside the retention period.
- The response `meta` includes `timezone` (the request offset when one was supplied, otherwise the server time zone), `serverTimezone`, and `generatedAt`; when a currency was supplied it also includes `currency`. Bucket boundaries always align to the server time zone.

## Time series and buckets

`GET /api/monitoring/business-metrics/timeseries` splits every metric into aligned buckets (`data.bucket` reports the actual `hour` or `day`):

| `bucket` | Meaning |
| --- | --- |
| `auto` (default) | Hour when the effective window is at most 2 days, otherwise day |
| `hour` | Only allowed when the effective window is at most 7 days; longer ranges return 400 |
| `day` | Daily buckets; bounded by `max-range-days` |

- Buckets start at the effective window start rounded down to the start of the hour or day and run to the window end. Each point has `bucketStart` and an exclusive `bucketEnd`; empty buckets are kept with `value = null` and `sampleCount = 0`, so charts show gaps instead of 0.
- `timeseries` requires supplied offsets to match the server time zone. A mismatching offset (for example `Z` while the server is at `+08:00`) returns 400 explaining that bucketing only supports the server time zone and asking callers to convert the time or pass local time without an offset. `summary` and `breakdown` do not have this restriction.
- `series` maps each metric key to an array of points. Every point has `bucketStart`, `bucketEnd`, `value`, and `sampleCount`; when a comparison was requested it also has `baselineValue` and `changePct`.

## Period-over-period and year-over-year comparison

`summary` and `timeseries` accept an optional `compare` parameter; `breakdown` does not support comparisons.

| Value | Baseline window (relative to the clamped effective window) |
| --- | --- |
| `prev_period` | The immediately preceding window of **equal length**: `[effectiveFrom - length, effectiveFrom)` |
| `prev_year` | The effective window shifted back by one calendar year (Feb 29 maps to Feb 28) |

- The baseline window is also clamped to "now minus retention" through "now"; the result appears in `comparison.range`.
- When the baseline is partially clamped, `baselineClamped = true`; when the baseline is entirely outside retention or unavailable, `comparison` is `null` and `baselineUnavailable = true` — no baseline is fabricated.
- `changePct = (current - baseline) / |baseline| * 100`, rounded to 4 decimals with `HALF_UP`; it is `null` when the current or baseline value is `null`, or when the baseline value is 0.
- In `summary`, results live in `comparison.metrics[metric key]` as `{ baseline, changePct }`. In `timeseries`, comparison values sit directly on each point while `comparison` only describes the comparison type and baseline range. Buckets align by position when baseline and current bucket counts are equal; otherwise they match by anchored time.

## Dimension filters, grouping, and paging

- `filter` is a repeatable query parameter in the form `dimension:value` with exact-match semantics; different dimensions are combined with AND. Multiple dimensions may be given, but **repeating the same dimension returns 400**. Allowed dimensions are `serviceType`, `model`, `provider`, `apiKeyId`, and `userId`; unknown dimensions or bad formats return 400.
- `breakdown` requires `groupBy` (one of the five dimensions above). Each row in `rows[]` has a `key` (the dimension value, possibly `null`) and `values` (metric key to `MetricValue`).
- `breakdown` accepts `sortBy` defaulting to `value` (the first requested metric), `name` (group key, lexicographic), or any requested metric key; any other value returns 400. `sortOrder` is `asc` or `desc` (default `desc`). `page` is 0-based; `size` defaults to 20 and must be 1 through 100. Paging happens after grouping, and `totalElements`/`totalPages` describe all groups.

## HTTP API

Base path `/api/monitoring/business-metrics`, all `GET`, authentication required:

| Endpoint | Required parameters | Optional parameters | `data` shape |
| --- | --- | --- | --- |
| `/catalog` | none | none | `items[]`: `key`, `name`, `unit`, `source`, `retentionDays`, `dimensions`, `requiresCurrency`, `derived`, `expression`, `note` |
| `/summary` | `metrics` | `from`, `to`, repeatable `filter`, `currency`, `compare` | `range`, `currency`, `metrics` (metric key to `{ value, sampleCount, unit }`), `comparison`, `baselineClamped`, `baselineUnavailable` |
| `/timeseries` | `metrics` | `from`, `to`, `filter`, `currency`, `bucket`, `compare` | `range`, `currency`, `bucket`, `series`, `comparison`, `baselineClamped`, `baselineUnavailable` |
| `/breakdown` | `metrics`, `groupBy` | `from`, `to`, `filter`, `currency`, `sortBy`, `sortOrder`, `page`, `size` | `range`, `currency`, `groupBy`, `rows`, `totalElements`, `totalPages`, `page`, `size` |

- `metrics` is a required comma-separated list of metric keys; duplicate keys are deduplicated, while empty items, unknown keys, or more than `max-metrics` (default 11) return 400.
- Cost metrics (`cost_amount`, `cost_per_request`, `cost_per_1k_tokens`) require `currency` or return 400. Supported currencies are `USD`, `CNY`, `EUR`, `JPY`, and `GBP` (trimmed and upper-cased).
- Responses use the standard `RouterResponse` envelope: `success`, `message`, `data`, `meta`; on failure `data` is absent and `errorCode` is present.

Example:

```bash
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/monitoring/business-metrics/summary?metrics=request_count,success_rate,latency_avg_ms&from=2027-01-01T00:00:00&to=2027-01-02T00:00:00&compare=prev_period"
```

Response (excerpt; outer envelope fields omitted):

```json
{
  "data": {
    "range": {
      "from": "2027-01-01T00:00:00",
      "to": "2027-01-02T00:00:00",
      "effectiveFrom": "2027-01-01T00:00:00",
      "effectiveTo": "2027-01-02T00:00:00",
      "clamped": false
    },
    "currency": null,
    "metrics": {
      "request_count": { "value": 120, "sampleCount": 120, "unit": "requests" },
      "success_rate": { "value": 97.5, "sampleCount": 120, "unit": "percent" }
    },
    "comparison": {
      "compare": "prev_period",
      "range": { "from": "...", "to": "...", "effectiveFrom": "...", "effectiveTo": "...", "clamped": false },
      "metrics": {
        "request_count": { "baseline": { "value": 100, "sampleCount": 100, "unit": "requests" }, "changePct": 20.0 }
      }
    },
    "baselineClamped": false,
    "baselineUnavailable": false
  },
  "meta": {
    "timezone": "Asia/Shanghai",
    "serverTimezone": "Asia/Shanghai",
    "generatedAt": "2027-01-02T12:00:00"
  }
}
```

Error semantics:

- 400 `INVALID_PARAM`: empty, unknown, or too many metrics; malformed or duplicate filters; bad time formats, `from >= to`, span over the limit, or a window entirely outside retention; missing or unsupported `currency`; invalid `bucket` / `compare` / `groupBy` / `sortBy` / `sortOrder` / `page` / `size`; or a mismatching offset in `timeseries`.
- 401 / 403: unauthenticated or lacking the business metrics read permission.
- 503 `SERVICE_NOT_AVAILABLE`: disabled by `enabled=false`, or the query exceeded `query-timeout-ms` (default 10000 ms). Timeouts ask the caller to narrow the range and retry.
- If any requested metric fails, the whole request fails; failed metrics are never silently reported as 0.

## Permissions and data scope

| Permission code | Meaning | Default role templates |
| --- | --- | --- |
| `monitoring:businessmetrics:read` | Global view: data of all users and API keys | ADMIN, OPERATOR, VIEWER |
| `monitoring:businessmetrics:self:read` | Own view: only the signed-in user (`user_id`) and API keys created by that user | USER only (ADMIN's global access is unrestricted) |

- Callers holding only `self:read` get rows filtered by `user_id = current user OR api_key_id IN (API keys created by that user)`; when the user has created no API keys, only the `user_id` condition remains.
- The menu and route entry appear when either business metrics read code is held. Queries are read-only and produce no security audit events.
- See the [RBAC permission matrix](../security/rbac-permissions.md) for the full permission count and role template reference.

## Configuration

Module configuration file `config/monitor/business-metrics.yml` (imported by `spring.config.import` in `application.yml`):

```yaml
jairouter:
  monitoring:
    business-metrics:
      enabled: true
      query-timeout-ms: 10000
      max-range-days: 90
      max-metrics: 11
```

| Property | Default | Notes |
| --- | --- | --- |
| `jairouter.monitoring.business-metrics.enabled` | `true` | When false, every business metrics endpoint returns 503 (permission checks still run first) |
| `jairouter.monitoring.business-metrics.query-timeout-ms` | `10000` | Overall query timeout in milliseconds; timeouts return 503 |
| `jairouter.monitoring.business-metrics.max-range-days` | `90` | Maximum requested span in days; values of 0 or less mean unlimited |
| `jairouter.monitoring.business-metrics.max-metrics` | `11` | Maximum metrics per query; values of 0 or less mean unlimited |

Retention lives elsewhere: call history reads `jairouter.call-history.retention-days` and token usage reads `jairouter.monitoring.token-usage.retention-days`; both apply to cleanup jobs and to business metrics query clamping.

## Console page

The "Observability → Business Metrics Analysis" page (route `/monitoring/business-metrics`) calls these APIs:

- **Range**: last 24 hours, 7 days, 30 days, 90 days, or a custom range submitted as server local time without an offset.
- **Filters**: multi-select metrics (defaults: requests, success rate, average latency, cost), exact single-value filters for service type, model, provider, API key, and caller, bucket automatic/hour/day, comparison none/period-over-period/year-over-year, and currency.
- **Summary**: cards show metric values and sample counts; `null` is rendered as "—", never 0. The page also requests the unit-cost metrics (`cost_per_request`, `cost_per_1k_tokens`) for the separate "Unit cost" cards.
- **Trend chart**: one line per metric; with a comparison, metrics with baseline data also render a dashed baseline series; gaps remain gaps instead of dropping to 0.
- **Breakdown table**: group by one of the five dimensions, sort by value, name, or a requested metric, and page through rows; filter or paging changes re-query.
- **Hint bar**: shows the server time zone, window-clamp and baseline-clamp/unavailable hints, the data source note, and the scope-limit hint.

## Current limits

The following are outside this page and the four endpoints, and are not presented as supported:

- Latency percentiles (P50 / P95 / P99) and rate metrics such as QPS/RPS;
- Response cache hit ratio (request count comes from persisted call records and excludes rejected requests; data-plane `/v1/**` 429 rate-limit and quota rejections are counted separately by the v3.13.1 [Rate-Limit Rejection Statistics](rejection-stats.md));
- Cross-currency exchange-rate conversion or cross-currency totals;
- Multi-value (IN) filtering on a single dimension and custom time granularity;
- Report export, asynchronous jobs, or custom retention periods.

## Troubleshooting

- **400 "查询范围不在数据保留期内" (range outside retention)**: the requested window is entirely older than the retention of the sources involved. Check whether call-history metrics (30 days) are included, or choose a more recent range.
- **400 from `timeseries` saying bucketing only supports the server time zone**: `from`/`to` carry an offset that differs from the server time zone. Pass server local time without an offset, or convert the time and drop the offset.
- **400 "成本类指标必须指定 currency 参数" (cost metrics require currency)**: cost metrics need an explicit `currency` limited to `USD`/`CNY`/`EUR`/`JPY`/`GBP`.
- **Cards or lines show "—" / `null`**: no matching samples in the window, samples missing the relevant field (for example rows without latency or without pricing), or a zero denominator. Check `sampleCount` to tell which.
- **Comparison is missing**: inspect `baselineUnavailable` and `baselineClamped`. A year-over-year window is usually older than the 30/90-day retention, so `prev_year` is often unavailable under the default retention.
- **Numbers are lower than live monitoring**: the two use different definitions. Business metrics count persisted samples only; call history is written asynchronously in batches and drops samples when full, while live Micrometer metrics count each request as it happens.
