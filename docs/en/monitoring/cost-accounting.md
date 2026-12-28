# Cost Accounting and Reconciliation

This page explains how the gateway computes cost, where the numbers live, and how to line them up
with a provider invoice.

> Prerequisite: prices must be configured under `jairouter.cost.pricing.models`
> (see [Application Config](../configuration/application-config.md#cost-prices-costpricing)). A call to a
> model without a price produces no cost figure at all.

## How cost is computed

The cost of one call is the input part plus the output part:

```
cost_amount = round(prompt_tokens × input_per_million / 1_000_000, 8)
            + round(completion_tokens × output_per_million / 1_000_000, 8)
```

Four rules:

- **Prices are per million tokens**, matching how providers publish them.
- **Eight decimal places, round half up.** Input and output are converted separately and then added, so
  different call sites cannot drift apart and skew a `SUM`.
- **No price means null, not zero.** Null says "cannot be computed"; zero says "this model is free".
- **`provider` is the instance's adapter type name, not a vendor name.** `token_usage.provider` stores
  the `adapterType` of the selected instance (e.g. `openai` / `azure` / `deepseek` / `bedrock` / `cohere`);
  the `provider` in `jairouter.cost.pricing.models[]` must match it verbatim (case-insensitive),
  otherwise the price lookup misses and the cost stays empty.
  Aggregations must keep them apart, otherwise reconciliation reports "in the invoice but not local".

### Image-input estimation and settlement

Actual usage and cost are settled from the upstream `usage`. Quota reservation uses a local estimate as a conservative
pre-flight amount. That estimate reserves a flat **85 tokens per `image_url` block** without inspecting the image;
it is not the model's actual vision-token usage.
Do not substitute the reservation for `prompt_tokens` or use it to reconcile a provider invoice. Image routes must
select a vision-capable adapter; see [routing rules](../configuration/routing-rules.md#vision-capability-routing).

Prices take effect from `effective_from`: a price change only affects later records, and existing rows keep
the cost they were written with.

## Where the data lives

- Table `token_usage`: `provider`, `model_name`, `prompt_tokens`, `completion_tokens`, `cost_amount`,
  `cost_currency`, `occurred_at`.
- API: `GET /api/token-usage/statistics`, `GET /api/token-usage/recent` and
  `GET /api/token-usage/cost-report` (used by the console's **Token usage analysis** page).
- Console: the **Token usage analysis** page aggregates cost by model and by API key, and shows the
  cost report by currency with unpriced and truncation notices.

Reconciliation needs full detail, so export from the database rather than the API.

## Cost report by currency {#cost-report-by-currency}

The cost section of the console's **Token usage analysis** page and `GET /api/token-usage/cost-report`
share one report by currency. It answers "how much did each currency cost in this window, and which
usage has no price" as a summary; it does not replace exporting full detail for reconciliation above.

`startTime` and `endTime` are optional ISO-8601 local date-times (for example `2026-12-01T00:00:00`):

- `endTime` defaults to now; `startTime` defaults to `now - 7 days`. Each default is applied independently,
  and supplied values are used as-is without checking their order.
- Time bounds match `/statistics`: the query uses `BETWEEN`, so **both ends are inclusive**. Cost budgets
  use `[start, end)` instead; do not apply the same bounds to both by habit.

Fields of the response `data`:

| Field | Meaning |
| --- | --- |
| `startTime`, `endTime` | The effective window |
| `byCurrency[]` | One bucket per currency: `currency`, `totalCost` (sum of priced cost in that currency), `requestCount` (priced rows), `totalTokens` (`total_tokens` of priced rows) |
| `unpricedRequestCount` | Rows in the window with `cost_amount IS NULL` **or** `cost_currency IS NULL` |
| `unpricedTotalTokens` | Sum of `total_tokens` of those unpriced rows |
| `truncated` | Whether this restricted read used only the most recent 20000 rows (see below) |

`byCurrency[].totalCost`, like the other public amount fields, is returned as a **decimal JSON string**
(for example `"12.50000000"`). Clients should display and calculate it as a string rather than converting it to a
JavaScript `number`, which would round large costs or costs with many fractional digits.

Four rules:

- **Only rows with both an amount and a currency enter a currency bucket.** An empty `byCurrency` array
  means there was no priced usage in the window; it does not mean cost is necessarily 0 (all usage may be
  unpriced).
- **Unpriced rows never enter a currency bucket.** Their count and tokens appear only in
  `unpricedRequestCount` and `unpricedTotalTokens`, and they are excluded from priced currency totals.
- **No cross-currency total and no conversion.** Each `byCurrency[]` entry stands alone; the response has
  no grand total across currencies.
- **Permission and data scope:** with the global read permission `monitoring:tokenusage:read`, the database
  aggregates all matching rows and `truncated` is always `false`. With only the self read permission
  `monitoring:tokenusage:self:read`, only the current account's rows are counted: up to the most recent
  20000 rows (`MAX_SCOPED_ROWS`) are read in recent-first order. If more matching rows exist,
  `truncated=true`, and the currency buckets, unpriced counts and tokens are all partial sums over those
  20000 rows. Narrow the time range and query again for a more complete result. Exactly 20000 rows with no
  more beyond them gives `truncated=false`.

To see how soft cost budgets alert on these priced amounts by scope, period and currency, see
[Cost Budgets](cost-budget.md).

## Export the usage detail

H2 (development and demo):

```sql
SELECT provider, model_name, prompt_tokens, completion_tokens, cost_amount, cost_currency, occurred_at
FROM token_usage
WHERE occurred_at >= TIMESTAMP '2026-12-01 00:00:00'
  AND occurred_at <  TIMESTAMP '2027-01-01 00:00:00';
```

PostgreSQL (production):

```sql
COPY (
  SELECT provider, model_name, prompt_tokens, completion_tokens, cost_amount, cost_currency, occurred_at
  FROM token_usage
  WHERE occurred_at >= TIMESTAMP '2026-12-01 00:00:00'
    AND occurred_at <  TIMESTAMP '2027-01-01 00:00:00'
) TO STDOUT WITH (FORMAT csv, HEADER true);
```

Save the result as `usage.csv` and rename the columns to the ones the script expects: `provider`, `model`,
`prompt_tokens`, `completion_tokens`, `cost_amount`, `cost_currency`.

## Run the reconciliation

`scripts/cost/reconcile-cost.py` ships with the repository and has no third-party dependencies:

```bash
# 1) Check the arithmetic first (fixed sample prices, no key needed)
python scripts/cost/reconcile-cost.py --self-check

# 2) Compare against the invoice
python scripts/cost/reconcile-cost.py --usage usage.csv --bill bill.json --threshold 0.01
```

The invoice file is grouped by currency, provider and model:

```json
{
  "USD": {
    "openai": { "gpt-4o": 12.34, "gpt-4o-mini": 0.87 },
    "deepseek": { "deepseek-chat": 3.5 }
  }
}
```

The output is a per-(provider, model) difference table. Rows whose relative difference exceeds
`--threshold` (1% by default) are marked, and the script exits with `1`. Pay attention to the
**"N rows without a price"** note: those rows never entered the local total, so the gap is not a
miscalculation, it is a missing price.

## Why the numbers can differ

Ordered by how often it actually happens:

1. **No price configured** — local is null, the invoice has a number. Count rows where
   `cost_amount IS NULL` first.
2. **Prompt cache hits** — providers charge less for cached input tokens; the gateway has a single input
   price, so cached input is billed at full price locally and local runs high.
3. **Batch endpoints and volume discounts** — batch APIs are often about half price; the gateway computes
   list price, so local runs high.
4. **Reasoning tokens** — some providers fold them into output tokens, others report them separately. The
   gateway records whatever `completion_tokens` the provider returns, so a difference in scope shows up
   directly.
5. **Audio and images** — billed per second or per image, outside the token model; the gateway produces no
   cost figure for those calls.
6. **Currency and exchange rates** — the configured price currency must match the invoice currency; the
   gateway does not convert, and the script compares within a currency so it never adds USD to CNY.
7. **Invoice lag and time zones** — providers cut the day in UTC or Pacific time. Align the export window
   with the billing period before comparing.

Items 2 to 5 are **known limits of the current implementation**, not defects: to mirror a discounted price
locally, put the discounted figure into the price table (for example set `input_per_million` to the price
the invoice actually used) and note it in your deployment runbook.

## Suggested cadence

- **First month after go-live**: weekly, watching mainly for rows without a price and whether the price
  table covers the models actually in use.
- **Once stable**: quarterly, focusing on provider price changes and any new billing dimension (cache,
  batch, reasoning tokens).

When the gap keeps concentrating on one cause, adjust the price table or the runbook rather than the
formula — changing the formula makes historical and new records incomparable.
