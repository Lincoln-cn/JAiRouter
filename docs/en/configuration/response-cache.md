# Response Cache

<!-- 版本信息 -->
> **Doc Version**: 1.2.0
> **Last Updated**: 2026-09-06
> **Git Commit**: -
> **Author**: Lincoln
<!-- /版本信息 -->

## Overview

Starting with **v2.9.9**, JAiRouter ships a **response cache**: it caches the complete downstream LLM response under a cache key and, when an identical request arrives again, serves the cached result directly while **skipping the downstream call** — cutting latency and cost. **v2.9.10** extends it with three capabilities: streaming SSE caching, an invalidation API (by service / model / bulk), and a three-part cache key with optimized rate-limiting short-circuit semantics.

- **Off by default (opt-in)**: `jairouter.response-cache` is disabled unless enabled; enabling it does not affect the behavior of non-hit requests
- **Stacks with the v2.9.0 prefix cache (prefix cache / KV cache)**: the two solve different problems —
  - Prefix cache: still calls downstream but reuses its prefill computation, reducing first-token latency (TTFT) and prefill cost
  - Response cache: **skips the downstream entirely** for byte-identical requests, serving cached content directly
- A cache hit consumes no downstream token quota; miss / cacheSalt-bypass behavior is identical to running with the cache off

## Quick Start

```yaml
jairouter:
  response-cache:
    enabled: true        # enable the response cache (default false, opt-in)
    ttl: 1h              # cache TTL (default 1h, aligned with liteLLM)
    max-size: 10000      # maximum number of cached entries (default 10000)
```

| Property | Default | Description |
|----------|---------|-------------|
| `enabled` | `false` | Master switch; when off, lookup short-circuits, but invalidation/clear operations still execute so stale entries can be removed (#1824) |
| `ttl` | `1h` | Cache entry TTL (aligned with the liteLLM default); must be within `1s`–`7d`, otherwise startup warns and falls back to `1h` (#1765) |
| `max-size` | `10000` | Maximum number of cached entries; beyond that, Caffeine's capacity policy evicts entries automatically |
| `only-deterministic` | `true` | Cache only deterministic requests (see below) |
| `skip-streaming` | `true` | Skip streaming requests; set to `false` to enable streaming caching (v2.9.10+) |
| `user-isolation` | `optional` | Tenant-internal `user` isolation granularity (v3.10.0+): `optional` isolates by request-body `user` within a tenant (identical to previous behavior); `strict` caches only requests that carry a `user` (rerank requests have no `user` field, so they are never cached under `strict`); `off` ignores `user` and shares everything. Invalid values fall back to `optional`; changing the default changes the hit surface |

It takes effect as soon as it is enabled — no restart or extra setup needed. The cache is a **purely additive capability**: non-hit requests behave exactly as when it is off.

> `user-isolation` only affects the `user` segment of the cache key. It does not change the tenant dimension: the tenant key is always the API Key ID (falling back to the client IP when absent), see "Cache Key and Tenant Isolation" below.

## Eligible Requests

### P0 Non-Streaming (v2.9.9)

| Service | Cacheable when | Notes |
|---------|----------------|-------|
| `chat` (non-streaming) | `temperature` is explicitly `0` **and** `n` is `1` or absent | Sampling is deterministic and reproducible; all other parameters (messages, etc.) enter the cache key |
| `embedding` | Always (deterministic by nature) | Cached directly |
| `rerank` | Always (deterministic by nature) | Cached directly |
| `image` / `TTS` / `STT` | Never | Binary / non-P0 services are excluded from the cache |

- With `only-deterministic: true` (default), `temperature` must be **explicitly** `0`. A request that omits `temperature` is **not** cached: the OpenAI-compatible default is `1.0` (random sampling), so treating it as deterministic would return the first output for the whole TTL (#723)
- `n` must be `1` or absent; `n > 1` requests are not cached (each generation differs, so caching adds no value)

### P1 Streaming Cache (v2.9.10)

| Service | Cacheable when | Notes |
|---------|----------------|-------|
| `chat` (streaming, `stream=true`) | `skip-streaming: false` **and** `temperature` is explicitly `0` **and** `n` is `1` or absent | Requires explicitly disabling `skip-streaming`; same determinism constraints as non-streaming |

- With `skip-streaming: true` (default), streaming requests get no cache key and neither read nor write the cache
- Streaming and non-streaming cache keys are natively separated into distinct buckets — no cross-contamination

## Cache Key and Tenant Isolation

The cache key uses a **three-part** format (v2.9.10), balancing readable prefixes (for prefix-based invalidation) with content obfuscation:

```
rc:{serviceType}:{model}:{sha256}
```

- **Readable prefix**: `serviceType` (e.g. `chat`, `embedding`) and `model` (e.g. `gpt-4o`) are stored in plaintext, enabling the invalidation API to match and clear entries by prefix
- **SHA-256 digest segment**: a SHA-256 hash of the normalized request body — **holds no plaintext message content**

SHA-256 digest input:

```
cache key = SHA-256(tenantKey | [user?] | serviceType | model | canonicalJson(requestBody))
```

- **Tenant isolation**: `tenantKey` = API Key ID (`apiKeyId`), falling back to the client IP (`clientIp`) when there is no API key. Identical requests from different tenants get different keys and never share cache entries — preventing cross-tenant leakage
- **Optional `user` segment** (governed by `user-isolation`, v3.10.0+): chat / embedding requests carrying an optional `user` join the key when it is non-empty; when empty, caching degrades to API-key (tenant) granularity. Three `user-isolation` levels: `optional` (default, i.e. the behavior above) / `strict` (a `user` is required, otherwise neither read nor write; rerank request bodies have no `user` field, so they are never cached under `strict`) / `off` (ignore `user`, share within the tenant)
- **Normalized request body**: fields serialized in a fixed order, strings trimmed of whitespace, nested objects sorted, lists kept in order — key ordering or whitespace differences do not fragment the cache
- **cacheSalt bypass**: when chat / embedding requests pass a non-empty `options.cacheSalt`, the request **neither reads nor writes** the cache and goes straight downstream (for cases that need a forced-fresh result)
- **Conversation semantics**: the gateway has no sessionId — clients carry the full conversation history in `messages`, which fully participates in the cache key, so different contexts are distinguished naturally:
  - Repeated requests within the same session (identical messages) → cache hit, as expected
  - Different sessions hit only when requests are byte-identical, so deterministic requests cannot cross-pollute contexts
- **Generic greetings need no special handling**: single-turn high-frequency greetings (hello / what can you do) naturally hit often; staleness is bounded by TTL plus cacheSalt; semantic-level reuse (normalizing hello vs hi) is under later semantic-cache evaluation

## Cache Hit Semantics

- **Consistent response shape**: on the console surface (`/api/**`) a cache hit returns a `RouterResponse` isomorphic to a normal non-streaming success response (`data` holds the cached downstream data) — transparent to callers. On the native surface (`/v1/**`, the OpenAI / Anthropic compatible entry points) a hit returns the downstream **raw JSON** instead, with no `RouterResponse` wrapper
- **Hits do not produce call-history records**: cache-hit requests short-circuit before the adapter executes (call history is recorded on the downstream execution path), so they are **not written to call history** — only the hit counter is incremented; use `jairouter_response_cache_hits_total` when auditing hit requests
- **No downstream token quota consumed**: hits skip the downstream call entirely and generate no new downstream usage
- **Rate limiting semantics** (updated in v2.9.10): the cache read is now moved ahead of instance selection (`selectInstance`) — before the cache lookup, **service-level rate limiting is explicitly executed** (one deduction); a hit short-circuits immediately, skipping instance selection; a 429 from rate limiting **takes priority over the cache** (hard boundary); a miss proceeds through the full `selectInstance` (internal rate limiting is skipped to avoid double deduction)
- **Metrics** (tags: `service`, `model`):

| Metric | Type | Description |
|--------|------|-------------|
| `jairouter_response_cache_hits_total` | Counter | Cumulative cache hits |
| `jairouter_response_cache_misses_total` | Counter | Cumulative cache misses |
| `jairouter_response_cache_hit_ratio` | Gauge | Hit ratio 0.0~1.0 (cumulative hit/(hit+miss)) |

## Streaming Cache

v2.9.10 supports caching `stream=true` chat requests, subject to the following conditions:

- `skip-streaming: false` (explicitly enabled — **defaults to `true`, skipping streaming**)
- With `only-deterministic: true` (default), `temperature` must be explicitly `0` and `n` must be `1` or absent; omitting `temperature` means non-deterministic, i.e. no caching (#723)

### Storage

Streaming responses are written to the cache after the full stream completes. The cached value is the list of transform-ed per-chunk SSE data strings, `model`, `usage`, and `finish_reason`, preserving the original SSE framing boundaries.

### Replay

On a cache hit, the response is replayed as a **raw SSE stream** (`Content-Type: text/event-stream`), with a `[DONE]` marker appended at the end — matching the shape of a normal streaming response, without `RouterResponse` JSON wrapping.

### Bucket Separation

Streaming (`stream=true`) and non-streaming (`stream=false`) cache keys are natively placed in distinct buckets, preventing cross-contamination — identical messages with different streaming modes are cached independently.

## Invalidation API

v2.9.10 provides an explicit cache invalidation endpoint:

```
DELETE /api/config/cache/response
```

### Query Parameters

| Parameter | Required | Description |
|-----------|----------|-------------|
| `serviceType` | No | Service type (e.g. `chat`, `embedding`); clears all entries for that service |
| `model` | No | Model name (e.g. `gpt-4o`); combined with `serviceType` for precise clearing |

- **No parameters**: clears all cached entries
- **`serviceType` only**: clears all entries for that service type
- **`serviceType` + `model`**: precisely clears entries for the given service + model
- **Invalid `serviceType`**: returns 400

### Three-Part Key

The invalidation API relies on the readable prefix of the three-part cache key format `rc:{serviceType}:{model}:{sha256}` to perform prefix-matched bulk deletion.

### RBAC

The invalidation endpoint requires the `config:cache:write` permission; the status endpoint (`GET /api/config/cache/response`, v2.10.2) requires `config:cache:read`. The `ADMIN` and `OPERATOR` roles include both permissions by default.

### Examples

```bash
# Clear all cached entries
curl -X DELETE http://localhost:8080/api/config/cache/response

# Clear by service type
curl -X DELETE "http://localhost:8080/api/config/cache/response?serviceType=chat"

# Clear by service + model
curl -X DELETE "http://localhost:8080/api/config/cache/response?serviceType=chat&model=gpt-4o"
```

## Runtime Status & Configuration (v2.10.2)

The management console reads cache status and applies runtime changes (no restart) via the following endpoints:

```
GET  /api/config/cache/response        # status snapshot
PUT  /api/config/cache/response/config # runtime partial update
```

- **GET status snapshot**: returns `enabled` / `ttlSeconds` / `maxSize` / `size` / `skipStreaming` / `onlyDeterministic` plus cumulative `hits` / `misses` / `hitRatio` (`null` when there is no data yet); `ttlSeconds` is the **effective** value (the `1h` fallback when the configured value is out of range); requires the `config:cache:read` permission
- **PUT runtime config**: partial update — send only the fields to change: `enabled` / `skipStreaming` / `onlyDeterministic` / `ttlSeconds` (range 1~604800) / `userIsolation` (`off` / `optional` / `strict`); if any field is invalid the request returns 400 `INVALID_REQUEST` and nothing is applied (no partial write); `maxSize` stays read-only (fixed at Caffeine construction)
- Runtime changes **reset to the yaml config on restart** (not persisted); for persistent changes edit `jairouter.response-cache` (see "Quick Start")

## Limitations and Roadmap

Current version boundaries:

- **Distributed**: the cache is in-process Caffeine; each instance is independent. A shared / Redis cache is planned for a later version
- **Semantic matching**: when the exact lookup misses, an optional SimHash approximation can be used (see "Semantic Cache" below). Off by default, since a hit skips the upstream call and is only safe for requests judged deterministic
- Binary services (image / TTS / STT) never enter the cache
- **Semantic cache candidate reads**: a semantic lookup loads the whole candidate set for that model/scope and compares entry by entry, so latency and memory grow with the entry count; a rework of the read path is scheduled ([#1708](https://github.com/Lincoln-cn/JAiRouter/issues/1708)).

## Semantic Cache (optional)

The exact cache requires byte-identical request bodies. The semantic cache adds a layer on top: when the exact lookup misses, a SimHash comparison decides whether the new request is merely a rephrasing of one already cached. **Off by default and enabled only by explicitly setting `jairouter.semantic-cache.enabled: true` — turning on the exact cache (`jairouter.response-cache.enabled`) alone does not turn on the semantic cache.**

```yaml
jairouter:
  semantic-cache:
    enabled: true            # default false
    max-entries-per-model: 512
    ttl: PT10M
    max-hamming-distance: 3  # lower is stricter; 0 requires identical fingerprints
    min-text-length: 8       # shorter requests skip semantic matching (greetings and the like)
    allow-non-deterministic: false
```

How it works:

1. The request text is normalized (lowercased, punctuation folded to single spaces), split into character 3-grams, and hashed to a 64-bit fingerprint with SHA-256.
2. A new request is compared against every cached entry for the same model by Hamming distance; a distance at most `max-hamming-distance` **and** a token count within 20% counts as a hit.
3. A hit returns the cached response without calling the upstream. A miss forwards as usual and, on success, records a semantic entry. The write side uses the same original request text as the read side, regardless of the call-history record level or `maxContentLength` truncation.

Why SimHash instead of vector embeddings: embeddings would require an extra upstream call per request, cancelling out the very call the cache is meant to save. SimHash needs no external calls and no extra dependency; the trade-off is that it only recognizes small wording changes ("what's the weather today" vs "how's the weather today"), not questions asked in different words.

Behavior:

- **Both non-streaming and streaming paths are supported**: a non-streaming hit replays the whole cached response, while a streaming hit replays the cached value as SSE frames and adds the usage frame when requested.
- Enabled only for requests judged deterministic (`temperature` zero or unset, and `n` not greater than 1); otherwise it would conflict with sampling. Set `allow-non-deterministic: true` to override.
- Entries are bucketed per model with at most `max-entries-per-model` each (oldest evicted first), and expire after `ttl`, 10 minutes by default.
- **Image-bearing requests bypass semantic caching**: when a request contains any `image_url` block, the semantic cache neither looks up nor writes an entry. Even if the same text was cached alone before, changing or adding an image cannot produce a near-match. Exact caching is unaffected but still requires an identical complete request key, including the image content.
- Replicas keep independent caches, same as the in-process exact cache.

Metrics: `jairouter.semantic.cache.hits` / `jairouter.semantic.cache.misses` (see [Monitoring Metrics Reference](../monitoring/metrics.md)).

### Hit auditing

A cross-user hit writes a row into `cache_cross_tenant_audit`: which scope matched, how old the entry was, how many candidates the scope held. The matched body is not recorded — it may contain sensitive content, and the audit only needs to answer "was this scope read by another tenant".

`SemanticCacheAuditCleanupScheduler` deletes rows older than 30 days at 04:20 daily, staggered from call history (02:00) and usage data (03:00) so the three tables are never scanned at once.

## Related Documents

- [Changelog](../reference/changelog.md)
- [KV Cache](./kv-cache.md)
- [Rate Limiting](./rate-limiting.md)
- [Monitoring Metrics Reference](../monitoring/metrics.md)
