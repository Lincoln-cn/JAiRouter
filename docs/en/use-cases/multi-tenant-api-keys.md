# Multi-Tenant API Keys, Quotas and Rate Limits

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

When several teams or applications share one JAiRouter, the typical needs are: **issue each team its own API key, limit daily tokens / daily requests / requests per minute per key, and see usage per key in the console.** This guide covers where to configure, how to operate, how to verify, and which metrics to alert on.

## Capabilities at a glance

- Per-key quota fields: `daily-token-limit`, `daily-request-limit`, `rate-limit-per-minute`, `quota-alert-threshold` (0.0–1.0; `0.8` means alert at 80%).
- `0` means **unlimited**; quota counters reset at `00:00:00` each day.
- Exceeding the daily quota or per-minute limit returns HTTP `429`; rate-limit responses carry `X-RateLimit-*` and `Retry-After` headers.
- Without Redis, rate-limit counters live in a single replica's memory; multi-replica deployments must enable distributed rate limiting (`jairouter.ratelimit.distributed.enabled`, requires Redis).

## Option 1: Console (recommended)

1. Sign in to the console at `http://localhost:8080` as an admin.
2. Go to **Security → API Keys**, create or edit a key, and under Quota pick a preset (Unlimited / Dev / Standard / Strict) or fill in:
   - Daily token quota
   - Requests per minute
   - Alert threshold (0.0–1.0)
3. Save; changes apply immediately.
4. View usage: **Observability → Usage Statistics → Quota Usage**, showing per-key daily token usage, request count, and alert state.

## Option 2: Declarative YAML

Add keys with quotas under `jairouter.security.api-key.keys[]` (replace the sample values with your own secrets):

```yaml
jairouter:
  security:
    api-key:
      enabled: true
      header-name: "X-API-Key"
      keys:
        - key-id: team-a-dev
          key-value: "sk-replace-with-your-own-key-a"
          description: "Team A dev"
          permissions:
            - READ
          expires-at: "2027-12-31T23:59:59"
          enabled: true
          daily-token-limit: 1000000
          rate-limit-per-minute: 60
          quota-alert-threshold: 0.8
        - key-id: team-b-prod
          key-value: "sk-replace-with-your-own-key-b"
          description: "Team B prod"
          permissions:
            - READ
          expires-at: "2027-12-31T23:59:59"
          enabled: true
          daily-token-limit: 50000000
          rate-limit-per-minute: 600
          quota-alert-threshold: 0.9
```

Notes:

- Keys without `permissions` or `expires-at` use system defaults; set them explicitly in production.
- Never commit real secrets to Git; use a secret manager or the console in production.
- Restart/reload after editing files; console and API changes need no restart.

## Option 3: Manage quotas through the admin API

Pass the admin JWT in `X-Jairouter-Token`:

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)

# View quota for a key
curl -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/auth/api-keys/team-a-dev/quota

# Set: 2,000,000 tokens/day, 120 req/min, threshold 0.9 (0 = unlimited; threshold 0.0-1.0)
curl -X PUT http://localhost:8080/api/auth/api-keys/team-a-dev/quota \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "dailyTokenLimit": 2000000,
    "dailyRequestLimit": 0,
    "rateLimitPerMinute": 120,
    "quotaAlertThreshold": 0.9
  }'
```

Reset daily quotas in bulk:

```bash
curl -X POST http://localhost:8080/api/auth/api-keys/quota/reset-all \
  -H "X-Jairouter-Token: $TOKEN"
```

> API paths may vary slightly between versions; every change in the console quota dialog calls the corresponding API, which you can confirm in the browser network panel.

## Verify quotas and rate limits

Set a small limit (e.g. `rate-limit-per-minute: 3`) and send five chat requests within a minute:

```bash
for i in 1 2 3 4 5; do
  curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8080/v1/chat/completions \
    -H 'Content-Type: application/json' \
    -H 'X-API-Key: <team-a API Key>' \
    -d '{"model":"qwen2.5:7b","messages":[{"role":"user","content":"hi"}],"max_tokens":4}'
done
```

Expect `200` for the first three and `429` for the last two. Inspect the headers:

```bash
curl -i http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <team-a API Key>' \
  -d '{"model":"qwen2.5:7b","messages":[{"role":"user","content":"hi"}],"max_tokens":4}'
```

Look for `X-RateLimit-Remaining-Requests`, `X-RateLimit-Reset-Requests`, `Retry-After`, and the `rate_limit_exceeded` error code. See [Error Codes](../api-reference/error-codes.md) for error body fields.

To verify daily token quotas, set `daily-token-limit` to a tiny value (e.g. `200`) and send a few requests with long answers until `429` (daily token quota exhausted; the message contains today's used tokens and the quota). Token accounting needs upstream `usage`; streaming requests settle at the end.

## Distributed rate limiting for multiple replicas

In-memory counters only apply within one JAiRouter replica. For multiple replicas, set `jairouter.ratelimit.distributed.enabled: true` in your configuration.

This depends on Redis. When the distributed counter times out (default 50ms), failure behavior follows system configuration; verify Redis connectivity and latency in a test environment first.

## Metrics and alerts

Metrics exposed on `/actuator/prometheus` for API keys:

- `jairouter_security_api_key_daily_token_usage`
- `jairouter_security_api_key_daily_request_count`
- `jairouter_security_api_key_quota_exceeded_total`

Plus `jairouter_rate_limit_events_total`, `jairouter_rate_limit_remaining`, `jairouter_rate_limit_usage_ratio` for global/service rate-limit monitoring. Combine with [Prometheus + Grafana monitoring](./prometheus-grafana-monitoring.md) for a per-team usage ranking dashboard.

## Common issues

| Symptom | Check |
| --- | --- |
| Quota set but no limit takes effect | `0` means unlimited; confirm you edited the right key; multi-replica needs distributed limiting |
| Rejected in the first minute | `rate-limit-per-minute` too small, or one key shared by many apps; issue one key per team/app |
| `403` instead of `429` | Permission/role issue, not quota; check the key's `permissions` |
| No usage in the console | Volume too small or aggregation pending; also check `jairouter_security_api_key_daily_token_usage` |
| Still over limit the next day | Reset is at local midnight `00:00:00`; check server timezone or call the reset API |

## Next steps

- Rate-limit algorithms and global quota config: [Rate Limiting](../configuration/rate-limiting.md), [Quota](../configuration/quota.md).
- Consume these keys from coding assistants: [Cline / Continue with local models](./coding-assistant-integration.md).
- Full API key lifecycle: [API Key Management](../security/api-key-management.md).
