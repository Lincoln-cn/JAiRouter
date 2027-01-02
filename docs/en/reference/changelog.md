# Changelog

<!-- 版本信息 -->
> **Document Version**: 3.12.2
> **Last Updated**: 2027-01-01
> **Git Commit**: -
> **Author**: Lincoln
<!-- /版本信息 -->



This document records the version update history and important changes of the JAiRouter project.

## Versioning Scheme

JAiRouter follows the [Semantic Versioning](https://semver.org/) specification:

- **Major Version**: Incompatible API changes
- **Minor Version**: Backward-compatible new features
- **Patch Version**: Backward-compatible bug fixes

## Version History

### [Unreleased]

#### Added

- **Business metrics analysis** (#2159, #2160, #2161): Added the four read-only `/api/monitoring/business-metrics` endpoints (catalog, summary, time series, breakdown), unifying the definitions of 11 business metrics over `api_call_history` and `token_usage`; added server-time-zone bucketing, retention clamping with a `clamped` flag, `prev_period`/`prev_year` comparisons with baseline-clamp hints; added the `monitoring:businessmetrics:read` and `monitoring:businessmetrics:self:read` permission codes (total 82→84), with USER holding only the self read code.
- **Business metrics console page** (#2161): Added the "Observability / Business Metrics Analysis" menu entry and the `/monitoring/business-metrics` page with range presets, dimension filters, metric multi-select, bucketing, comparison, currency, summary cards, trend chart, unit costs and grouped breakdown rows.
- **Custom alert rules** (#2163, #2164, #2165): Added rule, state and history tables (V33 migration) supporting five whitelisted metrics (request count, error rate, average latency, total tokens and cost) with threshold, window, duration and cooldown settings; each evaluation interval is evaluated by a single replica behind a scheduled task lock and moves through the OK/PENDING/FIRING/RESOLVED state machine, recording firing, recovery and repeat notifications in `alert_rule_history`; added paginated history endpoints, `jairouter.alert_rule_*` Prometheus metrics and structured business event logs, with daily retention cleanup; added the `monitoring:alertrules:read` and `monitoring:alertrules:write` permission codes (total 84→86) and four audit event types (enum 43→47).
- **Alert rules console page** (#2166): Added the "Observability / Alert Rules" menu entry and the `/monitoring/alert-rules` page with rule list, create/edit drawer, enable toggle, delete confirmation and history drawer; write actions are shown only with `monitoring:alertrules:write`, otherwise the page is read-only.
- **Rate-limit rejection statistics** (#2180, v3.13.1 metric credibility): Added the `rate_limit_rejection` event table (V34 migration) and the async batch writer `RejectionEventRecorder` (bounded queue, drops and counts events when full without blocking requests), recording 9 kinds of data-plane `/v1/**` 429 rate-limit and quota rejections; added the read-only `/api/monitoring/rejection-stats/{summary,timeseries,breakdown}` endpoints (single-value filters, server-time-zone bucketing, retention clamping, grouped sorting and paging), the `monitoring:rejectionstats:read` and `monitoring:rejectionstats:self:read` permission codes (total 86→88), the `jairouter.monitoring.rejection-stats.*` configuration block and daily 05:00 retention cleanup.

#### Documentation and tests

- Added Chinese and English business metrics analysis documentation (`docs/zh/monitoring/business-metrics.md`, `docs/en/monitoring/business-metrics.md`) covering the 11 metric definitions, sources and retention, time-zone bucketing, window and baseline clamping, comparison semantics, filtering and paging, permissions, configuration and current limits; linked from site navigation and the monitoring guide index (#2162)
- Added business metrics analysis E2E coverage and synchronized the frontend menu/route counts (#2162); synchronized configuration keys and permission codes into the configuration docs and RBAC permission matrix
- Added Chinese and English custom alert rule documentation (`docs/zh/monitoring/alert-rules.md`, `docs/en/monitoring/alert-rules.md`) covering the five allowlisted metrics, rule model and validation, state machine and transitions, scheduling and concurrency, history queries and cleanup, Prometheus metrics and structured logs, HTTP API, permissions and audit, configuration and current limits; linked from site navigation and the monitoring guide index (#2167)
- Added custom alert rules E2E coverage (create → enable → evaluate → history → disable) and wired it into the stable subset (#2167)
- Added Chinese and English rejection statistics documentation (`docs/zh/monitoring/rejection-stats.md`, `docs/en/monitoring/rejection-stats.md`) and linked it from site navigation, the monitoring guide index, configuration docs and the RBAC permission matrix; added rejection statistics E2E coverage and wired it into the stable subset (#2180)

#### Fixed

- **Call history statistics no longer silently return zeros** (#2178): when any aggregation query in `ApiCallHistoryService.getStatisticsGlobal` throws, the endpoints now return `503 SERVICE_NOT_AVAILABLE` (`RouterResponse.error("Call history statistics query failed, please try again later")`) and log the stack trace, instead of returning default zeros or empty lists that look like "no data"; `/api/call-history/statistics*` and `/dashboard` share this behavior, while the restricted self-scope `aggregateInMemory` path is unchanged.
- **Value summary `backendP95` naming aligned with actual semantics** (#2179): `/api/monitoring/value-summary` now returns `backendMaxMs` (maximum duration per instance in milliseconds) and keeps `backendP95` as a compatibility alias (its value was always a maximum; the old name will be removed in the next major version); the frontend value summary card reads `backendMaxMs` first and falls back to the legacy field.

### [3.12.2] - 2027-01-01 - Frontend dev-dependency maintenance, sanitization cleanup and documentation calibration

> This PATCH maintenance release after v3.12.1 updates frontend development dependency overrides and the lockfile to clear audit advisories, removes an unused statistics value class from the sanitization rule engine, and isolates thread context in a rate-limiter tracing test. It also calibrates the Chinese and English monitoring, tracing, troubleshooting and reference documentation against current source and configuration. There are no business runtime behavior changes, breaking API changes, database migrations, configuration keys or permission codes. This entry lists only changes since v3.12.1 and does not repeat fixes already shipped in v3.12.1.

#### Fixed and maintenance

- **Frontend development dependency audit advisories**: Raised `glob` in `overrides` from 14.0.6 to 15.0.20 and `minimatch` from 11.0.10 to 11.0.31, and refreshed `ws`, `parse5` and `semver` within their parents' allowed ranges. `npm audit` reports no advisories, and `lint:ci`, `type-check`, the build and frontend unit tests pass. Only development dependencies and the lockfile changed; runtime dependencies and business code are untouched (#2131)
- **Sanitization rule engine cleanup**: Removed the unreferenced nested `CacheStatistics` value class from `OptimizedSanitizationRuleEngine` without changing sanitization matching or caching behavior (#2132, PR #2133)
- **Tracing test isolation**: `RateLimiterTracingWrapperTest` now clears the `TracingContextHolder` thread-local in `@BeforeEach` and `@AfterEach`, preventing rate-limiter tracing context from leaking between tests (#2134, PR #2135)

#### Documentation and website

- Calibrated 40 Chinese and English documents against current source and configuration, covering monitoring alert rules, dashboards, deployment and tests; tracing configuration, usage and troubleshooting; troubleshooting; security overview; and reference entry points. Corrections include the default authentication headers and anonymous actuator scope, Prometheus being protected by default, real configuration keys and metric names, template paths, ports and example commands, and explicit boundaries for metrics without production writers and display-only configuration (#2091, PR #2136)
- Replaced the Chinese and English OpenAPI references with the actual dev-profile export (OpenAPI 3.1.0, about 348 paths) and removed the obsolete authentication scheme and expired endpoints (#2091, PR #2136)
- Follow-ups registered during the documentation review are tracked separately and are not changed by this patch: monitoring setup script template paths and ports that disagree with repository resources (#2137), preset Grafana dashboard queries that disagree with exported metrics or histogram buckets (#2138), and tracing export/sampling/processing metrics without production writers plus tracing configuration that is only echoed (#2139)

#### Upgrade notes

- Upgrading from v3.12.1 requires no database migration, configuration-key or permission-code changes. Update the container image or application package; client compatibility is unchanged.
- Some configuration keys, metric names and alert examples in older monitoring and tracing guides had no consuming implementation. Use the documentation updated in this release as the reference. Content already shipped in v3.12.1 is not repeated here.

### [3.12.1] - 2026-12-29 - Playground image input, configuration validation and budget alert fixes

> This PATCH release after v3.12.0 adds image input to Playground chat in the console and fixes streaming parameter mapping, OpenAI-compatible tool-call history, first-time configuration version allocation, generic-entry rate-limit validation and concurrent cost-budget alerts. It has no breaking API changes and adds no database migrations, configuration keys or permission codes; it does not include v3.13 custom alerts/business metrics or v3.14 hard cost caps (#2071).

#### Added

- **Playground chat image input**: Click the image button, drag images in or paste them; PNG/JPEG/WebP/GIF files are checked for type and magic bytes on the client, with multi-image preview and removal. The first send and regeneration preserve text/image order in history, and plain-text requests keep their existing shape (#2112)
- **Images stay in conversation memory only**: Browser local storage keeps only text, file names and other metadata, never image Base64. Refreshing, switching or starting a new chat releases the original images; history shows sanitized placeholders, and history missing images cannot be sent or regenerated (#2112)
- **Request limit and errors**: The complete request body including Base64 is capped at 10 MiB; invalid files or excess size are reported before sending, and gateway 400, 413 and 503 errors are shown on the page (#2112)

#### Fixed

- **Streaming Playground generation parameters are honored**: Streaming Playground requests previously sent camelCase fields such as `maxTokens`, `topP`, `frequencyPenalty` and `presencePenalty` that the backend silently ignored. They now reuse the same `snake_case` mapping as non-streaming requests, so `max_tokens`, `top_p`, `frequency_penalty` and `presence_penalty` reach the backend. Conversation messages, custom fields and plain-text request shapes stay unchanged (#2121)
- **OpenAI-compatible tool-call history**: Text-only and image-bearing tool-call history no longer loses message-level fields such as `tool_calls`, `tool_call_id` and `function_call`. Ordinary plain-text requests without extra fields keep their previous forwarding shape (#2116)
- **First configuration save on a fresh database**: When `config_data` contains historical versions but the version sequence has not been initialized, the first save no longer fails with a configuration-version conflict ("保存配置版本失败"). The allocator continues from the highest existing historical version and persists the sequence; CAS allocation for an existing sequence is unchanged (#2114)
- **Validation when saving rate-limit settings through the generic entry point**: `PUT /api/config/type/services/{serviceType}` validates the merged effective `rateLimit` with the same rules as runtime before persisting. Invalid values return 400 without writing storage, a configuration version or an audit record; validation repeats inside the write lock. Warm Up requires an explicit positive `warmUpPeriod`. The console also rejects invalid settings before issuing any PUT and submits `warmUpPeriod` with the form (#2101)
- **Concurrent cost-budget alert deduplication**: The initial alert-state row is now created with an insert-only statement instead of a JPA `merge` that could overwrite an `alertedLevel` already advanced by a concurrent request, which caused duplicate warnings in one budget window. A unique-constraint race is treated as success only when the state row already exists; existing CAS advancement and alert outputs stay unchanged (#2102)

#### Testing and verification

- **v312 semantic-cache E2E stability**: The semantic-cache "write bypass" probe text was adjusted so it cannot accidentally fall within the default SimHash threshold of the read-bypass text and hit an earlier entry. Production cache algorithms and default thresholds are unchanged (#2119)

#### Documentation and website

- Updated the Chinese and English Web Console tutorial and Playground sections with image input steps, the dual gate of vision declaration and adapter transport, and image storage and privacy boundaries (#2112)

### [3.12.0] - 2026-12-28 - Multi-image input passthrough and vision-aware routing: v3.12 theme A

> This MINOR release after v3.11.2 delivers v3.12 theme A: multi-image input passthrough, vision capability declarations and adapter transport constraints, and safeguards for caching and recording image-bearing requests. It has no breaking API changes, new database migrations or permission codes, and adds no console pages. Playground image input is not included (scheduled separately for v3.12.1, #2112).

#### Added

- **Multi-image input**: The OpenAI-compatible and Anthropic Messages entry points accept `user` messages with interleaved text and images in their existing image-block formats: PNG/JPEG/WebP/GIF Base64 data URLs and pass-through-only `http(s)` image URLs. Multiple images and text/image order are preserved; invalid or unsupported image blocks return 400 without echoing the original image data (#2096, #2097)
- **Vision-aware capability routing**: Added `Capability.VISION`, inferred from wire messages containing an `image_url` block. Instances declare `capability.vision`; routing supports the `tools` and `vision` intersection, `ALLOW`/`DENY` semantics for `unknown-policy`, the dual gate of capability declaration and adapter transport support, actionable 503 diagnostics, and routing metrics labeled by capability and reason (#2094)
- **Adapter image transport and egress conversion**: Added `supportVisionInput` to adapter capabilities with an explicit built-in matrix; the OpenAI-compatible wire and Claude Messages egress preserve image-block order and structure (#2093)
- **Deployment topology documentation**: Added a single-node deployment guide clarifying the boundary between local state and shared-state multiple replicas, and linked it from the deployment documentation index (#2099)

#### Security and privacy

- Image-bearing requests bypass semantic-cache reads and writes; exact-cache keys include the normalized text/image wire, so different images, or plain and image-bearing requests, do not share an entry. Upstream requests still carry the original image data (#2095)
- Logs, call history, audits, error responses and exception fallbacks record only MIME type and character count for data URLs, and strip query, fragment and userinfo from remote image URLs. Each image reserves a conservative estimate of 85 tokens; settlement uses upstream usage (#2095)

#### Fixed

- Exact- and semantic-cache hit replay now verifies that a stored string is valid JSON. Invalid historical cache values are not returned to clients; they count as a miss, fall back to the upstream and are overwritten (#2109, PR #2110)

#### Documentation and website

- **v3.12 capability docs**: Expanded the capability table, three-state vision routing and exclusion reasons, image-entry limits, cache and redaction boundaries, the adapter transport matrix, and the single-node deployment guide (#2098, #2099)
- **Website and documentation site**: Added bilingual promotional landing pages and moved the documentation site to `/docs/` and `/docs/en/`, with legacy-path redirects and a unified sitemap. GA4 and AdSense now load only after consent, with a bilingual privacy policy and a Cookie settings entry; cookie-free Cloudflare Web Analytics provides anonymous statistics

#### Verification and known boundaries

- Added real-path E2E coverage for the v3.11 cost-budget reports and capability routing (#2090)
- The E2E suite against a real dev backend and a local fake upstream covers multi-image text/image ordering, declaration and transport filtering, the `tools` and `vision` intersection, both `unknown-policy` values, 503 and redaction, semantic-cache bypass and exact-cache isolation. It runs in the `e2e-smoke` workflow (#2098)
- Remote image URLs are format-checked and passed through, not downloaded by the gateway. The 85-token image estimate is a conservative reservation, not a provider billing promise. The capability table is authoritative for the adapter support matrix

### [3.11.2] - 2026-12-26 - Unused configuration cleanup and stale configuration docs review

> This is a PATCH release after v3.11.1 containing only unused configuration cleanup, related comment and documentation fixes, and a review of outdated configuration docs. It adds no features, database migrations or configuration items, and runtime behavior is unchanged.

#### Fixes

- State persistence configuration now keeps only the four keys read at runtime (`redis.enabled`, `file.enabled`, `file.path`, `recovery.enabled`): removed the unused `StatePersistenceProperties` binding class and no-op Redis connection/TTL, H2, file-compression, recovery and fallback keys, with the Chinese and English configuration documentation updated accordingly (#2084)
- Routing monitor removed the never-read `jairouter.loadbalancer.routing-monitor.stats-refresh-interval-ms` setting and the `RoutingMonitorConfig.statsRefreshIntervalMs` binding field. The WebSocket keeps the initial snapshot on connect, real-time routing events and the 30-second heartbeat, with no periodic stats push added (#2085)
- Removed the unused `PerformanceThresholdConfig` binding class. Nothing reads `monitoring.performance.thresholds.*`; the thresholds that actually take effect remain provided by `MonitoringProperties` through `monitoring.thresholds.*` (#2086)

#### Documentation

- Reviewed and corrected outdated configuration documentation (#2087): the application import list now includes `pricing.yml` and `tags-header.yml` (32 to 34 entries); the KV cache page now states that it is off by default and must be enabled explicitly; the dynamic configuration page fixes the authentication header, login example and extra instance fields; and the adapter page corrects the upstream credential description.

#### Before upgrading

- Every removed binding class and configuration key had no runtime reader. Service behavior is unchanged and no database migration is required. If custom YAML still contains removed persistence keys (such as `redis.host`, `h2.enabled`, `file.compress`, `recovery.timeout`, `fallback.*`), `monitoring.performance.thresholds.*`, or the routing monitor's `stats-refresh-interval-ms`, remove them as well; performance thresholds continue to use the effective `monitoring.thresholds.*` keys.
- No caller API, permission code or environment variable changes are required. Configuration management, health checks and cost budgets work as before after upgrading.

### [3.11.1] - 2026-12-26 - Cost budget precision, transaction boundaries and rate-limit configuration preservation

> This is a PATCH release after v3.11.0 containing bug fixes only. It adds no database migrations or configuration items.

#### Fixes

- Cost budget and cost report amounts are now decimal JSON strings, and the console handles them as strings from pre-filling through validation, submission and display. This prevents large or tiny amounts from being rounded, shown in scientific notation or silently rewritten through JavaScript `number` (#2074)
- When saving rate-limit settings from service management, turning the master switch off no longer submits only `{ enabled: false }`. Both PUT requests keep the full parameters and fields not shown in the UI, with only `enabled` set to `false`, so re-enabling the limiter no longer falls back to default settings (#2075)
- Cost budget creation, updates and deletion now write the budget and alert state in a single transaction; uniqueness conflicts are translated to 409 only when saving the budget, and patrol gauges are removed only after commit so failed or rolled-back writes cannot leave stale alert state or drop metrics prematurely (#2076)

#### Before upgrading

- Amount fields in the cost-budget configuration, budget-status and cost-report APIs are now decimal JSON strings: `byCurrency[].totalCost` in cost reports; `limitAmount` in budget configuration; and `limitAmount`, `spentAmount`, `remainingAmount` and `utilizationRatio` in budget status. Custom clients and scripts that read these responses should parse decimal strings rather than converting them to floating-point numbers. Requests still accept strings or numbers, but new clients should send strings. The built-in console has been updated accordingly.
- Disabling and re-enabling a service-level rate limit now preserves the full original configuration; failed cost-budget writes roll back atomically. No database migration or configuration change is required.

### [3.11.0] - 2026-12-26 - Capability-aware routing and cost governance: v3.11 themes A/B

> This is a MINOR release after v3.10.3 that delivers the two v3.11 themes — capability-aware routing (theme A) and cost governance (theme B) — together with fixes, documentation and dependency maintenance in the interval (parenthesized references in this section are merged PR numbers). It adds a V32 database migration; both themes are backward compatible by default, and upgrade notes are at the end of this section.

#### Capability-aware routing (theme A)

- Added `tools` capability inference, three-state parsing of the instance `capability.tools` tag (`true` / `false` / `UNKNOWN`) and the `jairouter.routing.capability.*` settings. `TOOLS` is required only for chat requests that declare tools. Defaults are `enabled: true` and `unknown-policy: allow`, so existing instances without declarations keep routing as before (#2061)
- The routing layer filters candidates by capability declarations after branches, resource pools and `auto-model` are resolved, and returns an explicit 503 when no candidate matches; request, exclusion-reason and no-candidate Micrometer metrics were added (#2062)
- Capability requirements flow from initial selection into streaming and non-streaming execution and adapter reselection, so retries keep the constraint (#2063)
- Added capability-tag configuration and operator documentation and synchronized comments (#2064)

#### Cost governance (theme B)

- Added Flyway V32: `cost_budget` and `cost_budget_state` tables plus two `token_usage` indexes; implemented a budget model, exact threshold evaluation and cost aggregation by scope (`GLOBAL` / `API_KEY`), calendar period (`DAILY` / `MONTHLY`) and currency (`USD` / `CNY` / `EUR` / `JPY` / `GBP`) (#2065)
- Added `/api/config/quota/budgets` and `/api/monitoring/quota/budgets`, a 60-second background patrol, `WARNING` (80%) / `EXCEEDED` (100%) threshold counters, structured logs, an in-process event and deduplication state; soft budgets only alert and never block requests (#2066)
- Added `GET /api/token-usage/cost-report` and the console cost section: unpriced usage is reported separately, restricted-scope reads above 20000 rows set `truncated`, and currencies are never added or converted across each other (#2067)
- Added cost-budget management and budget-status views to the quota configuration page (create, edit, enable/disable, delete and real-time spent/remaining/utilization/level), reusing existing quota read/write permissions (#2068)
- Fixed budgets of deleted API keys: a budget that keeps its original binding can still update other fields; the patrol skips a missing key without alerts or gauges; creating a budget for or rebinding to a nonexistent API key returns 400 (#2070)
- Added bilingual Cost Budgets documentation, expanded cost-report and API docs and Javadoc wording, and recorded follow-up evaluation items such as hard caps (#2072)

#### Fixes

- JWT cleanup results now use the backend's real fields (`removedTokens`, `removedBlacklistEntries`, `durationMs` and so on); `success=false` shows the error instead of a success message (#2046)
- Saving service-level rate limits now preserves the client IP switch and extension fields not shown in the form, so the second PUT no longer drops them (#2047)

#### Documentation and dependencies

- Corrected stale roadmap facts (tech stack, storage, semantic cache, release cadence) and marked the v3.11 themes (#2051)
- Upgraded the frontend `postcss-selector-parser` dependency from 7.1.6 to 7.2.1 (#2033)
- Recorded the `jjwt-impl` JWE decompression advisory as unreachable after code review (no upstream fix available): added the acceptance entry to the OSV baseline and regression tests rejecting compressed JWEs (#2049)

#### Before upgrading

- This release includes Flyway V32 (one script each for H2 and PostgreSQL): it adds `cost_budget` and `cost_budget_state` and two indexes on the existing `token_usage` table, `idx_token_usage_api_key_occurred` and `idx_token_usage_currency_occurred`. For large existing PostgreSQL tables, consider pre-creating the same indexes with `CREATE INDEX CONCURRENTLY IF NOT EXISTS` in a maintenance window, following the comments in the migration, before the migration runs; otherwise the ordinary `CREATE INDEX` inside Flyway may block writes while it builds. The two new tables do not have this concern.
- Capability-aware routing is enabled by default (`jairouter.routing.capability.enabled: true`) with `unknown-policy: allow`: existing instances without `capability.tools` remain eligible as `UNKNOWN`, so default routing does not change. Marking an instance `capability.tools: "false"`, or setting `unknown-policy` to `deny`, excludes it from requests that declare tools. See [Routing Rules Configuration](../configuration/routing-rules.md) for the full semantics.
- Cost budgets are soft budgets: they only provide status, metrics, structured logs and in-process events and never reject requests. Usage recording is asynchronous and best-effort; threshold signals and patrol gauges can lag by roughly one patrol interval (60 seconds plus execution time), while the status API computes in real time. Unpriced usage is excluded from budget amounts; hard caps are out of scope for this release.
- An `API_KEY` budget bound to a deleted API key can still have its limit edited or be deleted, but it no longer participates in patrol alerts or appears in gauges; creating a budget for or rebinding to a nonexistent API key returns 400. Clean it up from the console as needed.
- The `jjwt-impl` JWE decompression advisory (`GHSA-j78m-9g88-c867` / `CVE-2026-142242`) has no upstream fixed version. Code review confirms the repository does not perform JWE decryption; this release records that acceptance in the OSV baseline and adds regression tests rejecting compressed JWEs. Reassess if JWE decryption is ever introduced.

### [3.10.3] - 2026-12-23 - Audit rounds 20–32: real observability readings, trace export and routing boundaries

> Collects the audit fixes, documentation corrections and dependency security fixes merged after v3.10.2 (the parenthesized references in this section are merged PR numbers). No database schema changes; one placeholder endpoint is retired and several behaviour corrections are listed under "Before upgrading".

#### Concurrency, rate limiting and routing rules

- The cluster fallback path now stacks the site-wide concurrency cap (#1956); the site-wide gate remains when a per-subject cap is disabled (#1964); cluster concurrency quota acquisition has an explicit timeout and falls back locally (#2000)
- Service-level rate-limit configuration is validated to reject invalid overrides (#2031)
- Safe-regex validation recognizes quantifiers hidden in comments after a `COMMENTS`-mode group (#1965) and named backreferences, and allows valid group prefixes (#1961); the global regex compile cache is bounded (#1971)
- `WEIGHT` conditions fix the `MIN_VALUE` seed that matched constantly (#1969); the in-house ratio sampler fixes its actual sampling rate and determinism, keeping a deterministic fallback for non-standard trace IDs (#1967)
- Sampling-rate configuration rejects NaN and other non-finite values (#1998)

#### Streaming, caching and messaging

- An explicitly supplied `stream_options.include_usage` is forwarded verbatim to OpenAI-compatible upstreams, and usage is validated from what the upstream actually returns (#2034)
- Non-streaming semantic-cache writes use the same original request text as reads, unaffected by call-history logging level or `maxContentLength` truncation (#2035)
- The WebSocket monitoring auth interceptor is always registered: with JWT disabled, JWT bearer handshakes fail closed (401), while the API Key branch still checks key validity and branch read permission (#1992)
- Health state is persisted before notification, and snapshots with no subscribers are skipped (#1999)
- The configuration-version list API masks sensitive request headers (#2030)

#### Real observability readings and tracing

- Audit-log capacity checks measure actual table usage (#2016)
- The Redis memory metric reads real `INFO memory` (#2017); JWT persistence health checks read real `INFO clients/memory` (#2018)
- JWT blacklist cleanup counts actual Redis deletions and stops masking failures (#2025)
- Model call trends, trace operation lists and remaining rate-limit capacity in tracing read real data (#2024, #1988, #2026)
- Metric instance caches are wired into the `MetricsMemoryManager` LRU (#2020); the metrics retry queue is wired and monitoring aggregate read endpoints are cached (#2019)
- The placeholder trace export endpoint is retired and docs point to `POST /api/tracing/query/export` (#2021); frontend trace search export now downloads the backend-returned content (#1973)

#### Trace queries, event history and cleanup

- Trace search sends time ranges as millisecond timestamps (#1975); recent-trace pagination keeps list semantics (#1977); search excludes traces of tracing endpoints themselves (#1979)
- Trace export honours search filters and includes retained error traces (#1985); operation lists are aggregated from real traces instead of placeholder constants (#1988); the cleanup endpoint validates retention and returns 400 (#1989)
- Trace cache fallback copies the read-only list before sorting (#1982); error-trace iteration copies a snapshot under lock (#1983)
- Circuit-breaker and routing event recorders restore chronological order and return the latest window from the ring buffer (#1959); recorders reuse the clamped history window (#1957)
- The error-handling, performance-tracing, JWT-persistence metric and cleanup metric services that were never wired into call paths are retired (#2003, #2002); confirmed zero-reference legacy methods and whole classes are removed (#2001)

#### Documentation corrections

- Outdated validation-rule and storage docs are corrected with manual review recorded (#2005); the circuit-breaker docs are rewritten to match the implementation (#2006)
- Global rate-limit documentation is aligned: local mode buckets by `scope` (default `service`, one allowance per service type), while distributed mode shares the same Redis key across replicas (#2032)

#### Dependency security

- Spring Boot is upgraded from 4.1.2 to 4.1.4 (same 4.1 patch line, resolving Spring Framework 7.0.12 and Spring Security 7.1.4), addressing CVE-2026-59414 (#2038)
- The frontend axios dependency is upgraded from 1.20.0 to 1.23.0, addressing CVE-2026-139876; the unused transitive `proxy-from-env` entry is removed from the lockfile (#2038)

#### Before upgrading

- The placeholder `GET /api/tracing/actuator/export` endpoint is retired. Use `POST /api/tracing/query/export` with a JSON body (`startTime`, `endTime`, `format`, `maxRecords` and optional filters); the exported text is returned in `data.data`.
- With JWT disabled, WebSocket handshakes carrying the JWT bearer subprotocol now return 401; the API Key branch is unchanged, and default behaviour with JWT enabled is unchanged.
- Safe-regex validation covers more constructs (quantifiers in `COMMENTS`-mode comments, named backreferences and more), so more unsafe or invalid `REGEX` configurations are rejected or skipped. After the `WEIGHT` `MIN_VALUE` seed fix, matching results may differ from before. Sampling rates accept only finite values in `[0, 1]`.
- Cluster concurrency quota acquisition has an explicit timeout and falls back locally; both the cluster fallback path and the case where a per-subject cap is disabled keep the site-wide concurrency gate; invalid service-level rate-limit overrides are rejected.
- Streaming requests explicitly carrying `stream_options.include_usage` are now forwarded upstream and use the actual returned usage; non-streaming semantic cache can write and match from the original request even when call history is disabled or truncated; monitoring aggregate read endpoints are cached, so readings may lag slightly.
- Spring Boot is upgraded to 4.1.4 and frontend axios to 1.23.0 to include the dependency security fixes. This repository does not use server-side gRPC reflection affected by the Spring Boot 4.1.4 default change.

### [3.10.2] - 2026-12-17 - Audit rounds 10–21: startup races, streaming and export boundaries, rule safety and release guards

> Collects the audit fixes, dependency bump and console/documentation corrections merged after v3.10.1 (the parenthesized references in this section are merged PR numbers). No breaking changes; the round-21 real dual-replica concurrency, PostgreSQL migration and frontend build evidence lives in the audit record.

#### Cost, statistics and quota

- Price writes: blank normalization, a currency allowlist (USD/CNY/EUR/JPY/GBP, blank means USD) and a re-read on concurrent unique-key collisions (#1838)
- Price writes and deletes invalidate the cache before persisting (#1833); a failed lookup no longer caches "no price" for 60 seconds (#1834)
- The pricing page only accepts the last query response (#1836); filters/page live in the URL, Enter submits and paging is sliced client-side (#1804)
- Restricted (self scope) usage statistics push the owner filter into SQL and page through results, capped at 20000 rows (#1828)
- Weekly/monthly keys in restricted statistics are zero-filled and `NULL` rows skipped; an unknown load-balancer strategy no longer silently falls back to random (#1839)
- LB selection counts carry per-instance labels (#1835); quota reserve locks use fixed 256 stripes instead of growing without bound per API key (#1939)

#### Authentication, rules and startup races

- JWT decoding uses base64url + UTF-8, covering legacy ASCII-only tokens and claims with Chinese text (#1827)
- 401 clears only the token this request actually sent, so tabs no longer kick each other offline (#1826)
- A customized role no longer has its ordinary revoked codes reclaimed unconditionally (#1832); the validation chain also checks the hash-dimension blacklist (#1879)
- The bootstrap admin password source now follows the same rule as the startup gate (#1889)
- Routing-rule REGEX conditions share `SafeRegexValidator` for validation and compilation; unsafe or invalid patterns return 400 or are skipped on the hot path (#1934)
- The bulk priority endpoint returns 400 for null elements and invalid priority values instead of partially updating (#1936)
- Safe-regex validation blocks top-level consecutive variable quantifiers and nested-alternation ReDoS (#1950)
- Role-permission seeding on concurrent first startup is idempotent (#1942), JWT-account unique-key conflicts are tolerated (#1947), and configuration/service-configuration writes converge through CAS (#1952)

#### Cache, configuration, streaming and routing

- Tags-header configuration fields are published as `volatile` (#1829), cross-replica updates are decided by content change (#1830), and the cross-replica event chain has tests (#1831)
- Tags-header configuration boundaries are tightened, with cache invalidation and model-key escaping (#1842)
- Runtime configuration validation no longer partially persists on failure (#1901); hot-updated fields gain `volatile` visibility (#1903)
- Rate-limit configuration gains a field whitelist and type validation so malformed values are not persisted (#1905)
- Semantic cache scope uses reversible escaping so `|` and `/` no longer collide in the same bucket (#1917)
- Claude/Cohere in-stream errors match Anthropic native behaviour: a protocol error frame is emitted and the stream ends without a success terminator (#1878)
- Stream cache replay adds a usage frame only when the request carries `include_usage`, which is now part of the cache key (#1924)
- Re-selection carries routing context and the service-level rate-limit acquired flag; half-open probes are separated and the sticky ring uses snapshots (#1880, #1887)
- A missing resource-pool strategy name falls back to the service-type load balancer (#1825)
- Tracing wrapper statistics use concurrent-safe maps and bound the number of client-IP keys (#1922)

#### Resilience, threading and operational docs

- Expired-data cleanup uses chunked deletes with a per-round cap (#1898); cleanup drops the outer transaction and moves to the blocking pool (#1892)
- Legacy blocking scheduled tasks move to a dedicated scheduler pool (#1894); remaining blocking scheduled tasks and cluster event callbacks are isolated (#1896)
- Cleanup sharding, scheduled-lock lease renewal, removal of rate-limiter state persistence and audit configuration cleanup (#1882)
- Configuration version metadata and history use thread-safe collections (#1919)
- Performance-trend calculation (#1907), tracing fallback reads (#1909), cluster membership queries (#1911) and circuit-breaker management queries (#1913) move off the event loop
- The release checklist gains the version guard plus `[Unreleased]` and "tag ≠ Release" notes (#1841); release-body PR-list and count checking corrects the v3.10.1 body (#1837)
- The fast gate allows an empty or absent "planned support" section (#1802); the multi-replica API-key convergence note is corrected to the 60-second full refresh (#1803)
- Environment-variable documentation and stale references are corrected (#1890); the monitoring-metrics reference is rewritten from code (#1925)
- Database migration docs are updated to match the code (#1940); the application-side migration `lock_timeout` guidance is corrected (#1948); index-migration concurrency guidance gains per-item checks (#1949)

#### Console, query bounds and dependencies

- Cache-management and routing pages distinguish load failure from empty, with a retry (#1840); exception-summary load failures show an error placeholder (#1885)
- Audit, blacklist, access-heat pages and the governance-chain panel are fixed (#1881)
- Pagination, `limit` and offset bounds are tightened, and offset overflow is fixed (#1927)
- Trace export uses open-ended time bounds when the range is omitted (#1931)
- CSV/JSON export escaping and formula-prefix protection cover trace, circuit-breaker event and routing event exports (#1932)
- Development dependency Vite is bumped from 8.3.5 to 8.4.4 (#1937)

#### Before upgrading

- Price writes accept only the currency allowlist; CSV exports prefix a single quote to cells starting with `=`, `+`, `-`, `@` and similar characters, so machine consumers should follow CSV escaping rules.
- Rule REGEX writes reject invalid or unsafe patterns; streaming errors emit a protocol error frame and terminate without a success terminator; cached replay adds a usage frame only when requested.
- Out-of-range pagination/limit values are clamped or fall back instead of returning 500; failed runtime configuration validation no longer partially takes effect; semantic-cache scope escaping means older colliding `|`/`/` buckets are not reused.

### [3.10.1] - 2026-12-13 - Audit round 9 fixes: cost semantics, cache invalidation and routing admission

> Fixes the 26 issues found by the 2026-12-13 audit round 9 (all P2/P3 recorded as issues and closed; #1739 is closed at option B by documenting the boundary). No breaking changes.

#### Cost and business metrics

- Price-table write semantics: currencies are upper-cased, a single-sided filter no longer falls back to the full list, and an empty `effectiveFrom` means "effective now" (#1757, #1763, #1775, #1784)
- The restricted statistics view (callers holding only `monitoring:tokenusage:self:read`) now fills `byCostCurrency`, matching the global view (#1755, #1785)
- Cost-aware balancing now compares token-weighted cost with a 5% cheapest-tier tolerance; unpriced instances join the fallback pool and mixed-currency candidates are not converted (#1756, #1758, #1786)
- The pricing page shows per-million prices with 8 decimals, the "effective tiers" metric matches the rows, and the table and empty state are no longer rendered together (#1778, #1798)
- Pricing-page read failures show an error with retry, and write failures are no longer silent (#1769, #1774)

#### Load balancing

- Strategy names converge on the single authority in `LoadBalancerManager`; `weighted-random` is accepted as an alias, case-insensitively (#1766, #1795)
- Cost-aware selection reports metrics under the active strategy and records a separate delegation event (#1768, #1790)

#### Caching and tenant isolation

- "Invalidate by model" no longer degenerates into clearing every cache (a P1 fix that deletes the model prefix per service type) (#1773)
- An out-of-range cache TTL falls back to 1 hour and the effective value is echoed in the status snapshot (#1765, #1793)
- The cache page distinguishes "load failed" from "not ready", and service types and statistics are aligned (#1769, #1783, #1791)
- Reading the semantic-cache status now requires the `config:cache:read` rule (#1779, #1787)

#### Routing and security

- The tags header now rejects request-level keys that collide with the internal `provider`/`model` dimensions after prefix stripping (#1760, #1794)
- The tags-header master switch is a single submission and asks for confirmation before disabling (#1781, #1797)
- Tags-header config is persisted under its own store key and synced across replicas; GET reports `source` as `persisted` or `default` (#1776, #1799)
- The tags-header save hint now says "runtime configuration" (#1770, #1782)
- Console config endpoints gained semantic permission-rule tests (#1767, #1796)

#### Frontend and guards

- Empty permissions no longer pass, and tabs share token state with a single-flight refresh (#1780, #1789)
- Cache-key golden keys and the style-entry guard cover more cases (#1762, #1771, #1788)
- Element Plus on-demand style injection is disabled, so the dev server no longer loses state on full reloads (#1754)

#### Documentation

- Cost and cache docs align with the implementation (#1759, #1761, #1764, #1772, #1792)
- The capability-matching boundary is written into the roadmap and routing rules (#1739, #1800)

### [3.10.0] - 2026-12-13 - Cost attribution loop, cost-aware load balancing and tenant/routing isolation

#### Cost and business metrics

- New model price table (migration V28): `model_pricing` stores per-million-token input/output prices keyed by `provider + modelName + effectiveFrom`, with a cached lookup entry point in `ModelPricingService` (#1725)
- Usage writes now settle cost using the price in effect at that moment (migration V29 adds `cost_amount` / `cost_currency` to `token_usage`); changing a price does not rewrite past records (#1726)
- Usage statistics gain a per-currency cost summary (`byCostCurrency`), surfaced as cost cards on the usage page (#1727, #1733)
- Prices can be declared in `jairouter.cost.pricing.models` and imported at startup; invalid or failing entries are skipped without blocking startup (#1728)
- The token usage page gains API Key / caller / upstream dimensions (#1738)
- New console page for model prices (`/config/pricing`) with list, create and delete; prices are entered per million tokens

#### Load balancing

- New `cost-aware` strategy: picks the cheapest eligible instance by the cost derived from its input/output prices (#1729)
- The console strategy catalog and filters show the new strategy

#### Caching and tenant isolation

- New `jairouter.response-cache.user-isolation` (`off` / `optional` / `strict`; the default `optional` matches previous behaviour): under `strict`, requests without caller identity are not cached, fixing cross-user response mixing in the shared tier (#1730)
- Semantic cache candidate reads now separate metadata from body and fetch the body by id after a hit, cutting repeated reads of large responses (#1708)
- Instance and model configuration changes invalidate the response cache (#1654)

#### Routing and security

- Request-level tag headers gain an admission switch and namespace isolation: only `x-`-prefixed client tags participate in routing, and the setting is readable/writable from the console (#1734)
- The global concurrency cap returns 429 and distinguishes the rejection source in its message (#1654, #1717)
- Rate limiting gains a fail-closed switch for storage failures (default remains fail-open) (#1653)
- The IP blacklist decision cache TTL is configurable (#1653)
- Data masking exclusion now matches on exact paths and separator boundaries (#1716)
- New permission codes `config:routing:read|write` and `config:pricing:read|write`, wired into role templates and URL rules (100 rules)

#### Adapters

- New Cohere v2 adapter (`/v2/chat`, streaming and non-streaming) with unified error mapping (#1731)

#### Maintainability and configuration honesty

- Audit retention days collapse to a single definition, and the single-source guard recognizes lax spellings (#1721)
- Blocking scheduled tasks move to a dedicated scheduler pool so long jobs no longer starve each other (#1722)
- Removed two configuration keys under JWT persistence monitoring that had no readers (#1715)
- The admin console can be disabled; when disabled `/admin` returns 404 (#1653)
- Documentation configuration examples are aligned with real keys, and three missing sections were added to the Chinese API reference (#1701, #1713)

#### CI

- The documentation version workflow gained a concurrency group and push retries to avoid race failures when writing back to master (#1743)
- The sitemap workflow no longer turns a failed push into a green run (#1744)

#### Upgrade notes

- New migrations **V28** (`model_pricing`) and **V29** (`token_usage.cost_amount` / `cost_currency`) are additive and backward compatible; **no** `flyway repair` is needed
- Cost features start not configured: without prices, usage cost stays NULL and those requests are excluded from the per-currency cost summary (#1726)
- `cost-aware` must be enabled explicitly in the load balancer configuration; `user-isolation` defaults to `optional` (identical to previous behaviour) — `strict` caches only requests that carry a `user`
- The Cohere adapter requires an `api-key` and a configured instance before use

### [3.9.4] - 2026-12-11 - Seven-round audit fixes, single-source configuration and dependency upgrade

#### Security and authentication

- Client IP resolution is unified on `jairouter.security.client-ip.trusted-proxies` (the only key that actually takes effect): three competing key names existed and only rate limiting honoured one, so login brute-force protection and audit records saw the reverse proxy address (#1607); the `legacy` pass-through token is no longer injected unconditionally and must arrive from a trusted proxy
- New startup gates for production and staging: configured API keys that are shorter than 24 characters or contain example words now refuse to start in production/staging (escape hatch `JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS` covers this item only); `staging` is judged exactly like `prod` (#1484, #1487)
- The `legacy` configuration tree combined with `jairouter.security.enabled=false` refuses to start in prod/staging, because that combination makes all main-surface endpoints anonymously reachable; dev/test/default are allowed, and `enabled: true` in `security-base.yml` restores it (#1655)
- JWT now validates `aud`; clients that do not declare an audience can leave `jwt.audience` empty (#1562). WebSocket handshakes are no longer anonymous and reuse the same authentication chain (#1541, #1559)
- The blacklist is fail-closed when Redis is unavailable (`jwt.blacklist-fail-closed-when-unavailable`) instead of silently degrading to "the blacklist is down but requests pass" (#1547)
- Login brute-force protection counts by the real client IP and warns when forwarded headers come from an untrusted peer; failure-counter expiry now actually works (#1526)
- SSRF protection hard-rejects private/loopback addresses and re-checks after DNS resolution (DNS rebinding); WebSocket handshakes are authenticated (#1610, #1617)
- `/actuator/prometheus` requires authentication by default (`jairouter.security.prometheus-public: false`): it was being let through by the empty `SecurityRequirement{}` that springdoc generated; deployments that scrape anonymously must opt in (#1687)
- A new `OpenApiSecurityCustomizer` removes the empty security requirements springdoc generates, so `/v3/api-docs` no longer answers 401 for an empty BasicAuth requirement (#1684)
- Sanitization failures now go through the central exception handler (`数据处理失败` plus an error code), fixing an error body that was built and never used; streaming sanitization no longer leaks its buffer on cancellation

#### Configuration and startup

- YAML seeds no longer override API keys written by the management API: keys are compared with tombstone/soft-delete semantics, so a key revoked in the console stays revoked across restarts (#1656)
- Configuration de-duplication: 36 duplicate keys removed (#1639, #1664); `jairouter.security.legacy-enabled` and dead configuration trees deleted; a duplicate-key gate now runs in CI
- Startup is initialized in asynchronous, staged layers, so health checks are no longer blocked by 15 seconds of serial loading (#1671); each layer reports its own failures
- Circuit-breaker and rate-limit configuration initialization runs once, fixing duplicate rule loading and a `POST /refresh` that did not take effect (#1680)
- Scheduler shutdown now waits explicitly (`scheduler.shutdown.await-termination-seconds`), so tasks are not silently dropped on shutdown (#1681)
- The default `@Async` executor uses a bounded queue (core 8 / max 16 / queue 1000 / CallerRuns fallback) instead of an unbounded `SimpleAsyncTaskExecutor` that spawned a thread per request (#1697)

#### Routing, adapters and streaming

- Load balancer `active` counts no longer double-count or go stale: end-of-request and failure paths release consistently (#1698, #1696)
- Streaming errors now produce client-readable error frames (OpenAI `data: {"error":…}` / Anthropic `event: error`) instead of only a log line followed by a silent close
- The request-body caching filter caches only on paths that may retry; fixed-length bodies are no longer copied in full
- Adapter curl snippets escape model names that contain backslashes, and Base64 images are preserved
- Removed `EnterpriseRetryPolicy` dead code and `RetryPolicy.withRetry` (zero callers, #1695)

#### Billing, quota and cache

- Quota resets only on the daily window; request quotas no longer reset across windows, and historical backfill is attributed to the right window (#1667)
- Cache hits no longer skip quota: a zero-token reservation checks rate limits and quota, and over-limit requests are rejected
- API key rotation generates atomically (database-generated key with unique-conflict retry), so concurrent rotations no longer produce two keys (#1668)
- Configuration refresh/rollback invalidates the response cache (`ResponseCacheConfigRefreshInvalidator`, #1689)
- File state storage writes atomically (temp file plus replace) and throws `IllegalStateException` on corruption instead of silently losing state (#1686)
- Removed `@Transactional` from methods that return `Mono` (the transaction never took effect and misled callers, #1676)

#### Audit and operations

- Rejected audit queue tasks are recorded with `RejectedExecutionException` and a metric instead of being dropped silently (#1672)
- Audit log cleanup takes a distributed lock (`taskLock.tryAcquire("audit.cleanup", …)`), so replicas no longer run full-table cleanups together (#1690)
- Old log archiving uses a single writer and paged reads, avoiding duplicate writes to the same file under concurrency (#1694)
- Configuration cleanup commits in batches of 200 rows instead of loading everything at once (#1693)
- Service configuration updates use a row lock for read-modify-write, fixing concurrent updates that overwrote each other's fields (#1670)
- Data-scope declarations now deny by default: a missing `dataScope` no longer means "allow everything" (#1683)
- V20 was restored to the content published with v3.9.3, and a migration immutability guard now protects it (#1700)

#### Frontend console

- Unified 401 handling: an expired session triggers a global logout and redirects to the login page instead of only showing a toast (#1540)
- Session restore and "remember me" now survive a forced refresh
- Removed the untyped JSON renderer and duplicated monitoring snapshot logic

#### Dependencies and build

- Frontend `minimatch` upgraded from 11.0.8 to 11.0.10, closing the Dependabot alert (#1691)

#### Upgrade notes

- **V20 migration**: 3.9.3 **does not** need a repair; a direct upgrade from **3.9.2 or older to 3.9.4 fails at startup on a checksum mismatch**, so run `flyway repair` (or set `--jairouter.migration.repair-on-start=true`) first. See the deployment guide's "Upgrading from 3.9.x"
- **New startup gates**: production/staging without a strong `JWT_SECRET` / `INITIAL_ADMIN_PASSWORD`, a configured API key that is too weak, or `legacy` combined with `security.enabled=false` all refuse to start; staging is treated like prod
- **Prometheus requires authentication by default**: deployments that scrape anonymously must set `jairouter.security.prometheus-public: true`
- **Kubernetes manifests**: the image tags in `deploy/k8s/base/deployment.yaml` and `deploy/k8s/migrate/migration-job.yaml` must be changed to `3.9.4` by hand (the release script does not touch them)
- **Kubernetes `JWT_PERSISTENCE_*` variables now actually take effect**: database persistence is used only when `JWT_PERSISTENCE_ENABLED=true`; otherwise file storage is used
- **V27 indexes**: for large PostgreSQL tables (tens of millions of rows), create the indexes with `CREATE INDEX CONCURRENTLY` before starting to avoid a long startup lock; H2 is unaffected
- **Removed configuration trees**: the seven sub-blocks under `jairouter.security.audit.*`, the whole `jairouter.security.performance.*` tree, and `jairouter.security.legacy-enabled` are gone; leaving them in YAML has no effect

#### Full details

See the [changelog](https://github.com/Lincoln-cn/JAiRouter/blob/master/docs/en/reference/changelog.md) for the itemized history.

### [3.9.3] - 2026-12-05 - Five-domain audit fixes

#### Protocol and upstream error semantics

- When an upstream returns 200 with a body that is not valid JSON (an HTML error page or an intercepting gateway page), the gateway now fails fast with **502 + `UPSTREAM_RESPONSE_INVALID`** instead of treating it as an instance fault and retrying. The failure is not counted toward instance circuit breaking, so a wrong configuration can no longer escalate into a fleet-wide 503. An instance that keeps producing such bodies is suspended for 300 seconds by a new global comparison (`jairouter.router.upstream-format-detection.*`): it is suspended only when clearly ahead of the runner-up, and a close spread only raises an alert
- Reversible sanitization no longer touches the database on the event loop: streaming responses prefetch the mapping once before the stream opens and do in-memory replacement per chunk (#1347)
- The `/admin/**` static fallback now validates dot segments and stays inside the `static/admin` subtree (#1348)
- Generic exception fallbacks use fixed wording and no longer echo internal exception details to clients (#1352)
- Token usage is persisted under the real service type and accepts case variations (#1369)

#### Billing, usage and quota

- Cache hits replay a usage frame for OpenAI-compatible clients (`stream_options.include_usage`), so cached responses carry token statistics (#1385)
- The `estimated` flag is threaded end to end (DTO, entity, migration V24), letting the frontend distinguish estimates from upstream values (#1386)
- Cancellation and failure settle by what was actually delivered to the client: streaming settles the forwarded chunks on error or cancel, and a zero-output request is rolled back (#1387)
- Quota week windows use ISO weeks (`WeekFields.of(Locale.CHINA)` started on Sunday, so year-boundary weeks were assigned to the wrong week) (#1389)
- Tool calls and images are estimated with real token accounting instead of character counts (#1390)

#### Configuration writes and versions

- Circuit breaker, load balancer and rate limit PUTs are really persisted and broadcast (#1363, #1366)
- Instance-level and service-level writes assign a version and validate thresholds (#1364, #1365)
- Config version writes are serialized per key with an independent transaction, keeping `is_latest` at exactly one row and resolving version inversions by "higher wins" (#1377)
- Monitoring switches gained the `jairouter.` prefix (#1378)
- Config write paths are atomic: a failure leaves no half-written state and validation is unified (#1373-#1376)

#### Rate limiting and circuit breaking

- The global rate limit is wired into the main request path (it previously only covered admin endpoints) (#1368)
- Circuit breaker thresholds follow config hot reload, adaptive evaluation is exclusive across replicas (#1362, #1367), and thresholds converge through shared storage (#1409)
- Six hygiene issues in rate limiting and circuit breaking: soft failure counting, single warning per invalid field, executor shutdown, multiple subscriptions, cache reset on reset, and the sliding window clock (#1379-#1384)

#### Audit and observability

- Account and permission management operations write security audit events (#1370)
- JWT cleanup timing, audit and alert failures upgraded to warn, filter authentication failures and missing tokens audited, PII failure audit, IP blacklist block audit (#1391-#1396)
- Reactor context propagation is completed, so `trace_id` in asynchronous audit records is no longer empty (#1392)
- Dashboard read points match registered names, and active API keys, in-flight requests and 5-minute active principals are now recorded (#1371, #1404)
- Removed base counters that were never incremented; known tag combinations for sanitization and security violations are pre-registered at startup as zero-valued series (#1405, #1407, #1430)
- Diagnostic output no longer writes directly to stdout/stderr (#1432); unreferenced private methods removed (#1431)
- Four audit gaps: retention-level keys are case-insensitive (#1428), cleanup method names match their real scope (#1429), a hard-coded storage estimate no longer triggers emergency cleanup (#1346), and per-risk-level cleanup no longer reuses a single retention period (#1345)

#### Call history and cache

- Summary columns no longer store plaintext bodies: METADATA_ONLY leaves them empty and FULL records a placeholder (#1397); SUMMARY sanitizes before truncating (#1414)
- Semantic cache hits compare sampling parameters, so a different `max_tokens` no longer reuses the same entry (#1350); legacy keys no longer match (#1372)

#### Other

- IP blacklist feeds request interception (disabled by default) (#1342)
- Config writes record before and after values (#1343)
- Config writes can carry a change reason through a request header (#1433)

#### Upgrade notes

- **Upstream format errors changed semantics**: clients now receive 502 with error code `UPSTREAM_RESPONSE_INVALID` (previously 500 after up to 3 retries), and retries happen at most once. To disable suspension of persistently misbehaving instances, set `jairouter.router.upstream-format-detection.enabled=false`; the fast-fail and 502 semantics stay in effect
- New migrations **V24** (`token_usage.estimated`) and **V25** (audit event type constraint relaxed for `IP_BLACKLIST_BLOCKED`)
- Zero-valued series for sanitization and security violations are pre-registered at startup; when adding an alert type, update `SecurityMetrics#preRegisterKnownZeroSeries` accordingly

#### Full details

See the [changelog](https://github.com/Lincoln-cn/JAiRouter/blob/master/docs/en/reference/changelog.md) for the itemized list.

### [3.9.2] - 2026-11-29 - Dead code and stale documentation cleanup

#### Cleanup

- Removed the whole `monitor/stats` package (event bus, batch processor, circular time buffer, aggregated stats): its five types reference only each other, with zero hits outside the package; the statistics mechanism actually in use is Spring `ApplicationEventPublisher`
- Removed `SimpleExpiringCache` (the client IP rate-limit cache is Caffeine-backed), `ByteBufferPool`, `MetricsSupport` and `ReactiveStoreManager`
- Removed 7 test classes together with the matching `config/suppressions.xml` entry, −3279 lines in total

#### Documentation

- Dropped the `[Unreleased] - In Development` template section from the English changelog: it held only placeholder sentences and no concrete entries, and it sat between historical releases, misplacing the reading order
- Updated the test-scale figures in both READMEs to 680 test classes and 5,400+ test methods, matching the measured numbers

### [3.9.1] - 2026-11-28 - Billing accuracy, multi-replica consistency and cross-protocol streaming

#### Bug Fixes

- **Cross-protocol streaming body loss**: when a claude / gemini instance was reached over the OpenAI protocol, the adapter's chunk transformer never entered the call chain and the body was dropped entirely. It is now wired in, including for events such as Anthropic `ping` that carry no text.
- **Missed billing**: both the streaming and non-streaming usage extractors only recognized OpenAI field names, so anthropic `input_tokens` / `output_tokens` and gemini `usageMetadata` were invisible — streaming requests were not recorded at all and non-streaming ones fell back to text estimation. Usage is now normalized per upstream shape, with a rule for filling in a missing `total`.
- **Concurrent slots across replicas**: added `jairouter.ratelimit.concurrent-scope` (default `local`, preserving previous behaviour). With `cluster`, a Redis key holds the global count; the slot key expires in seconds so a crashed replica releases it automatically.
- **First-write conflicts on configuration**: a cross-replica first insert that hits the unique constraint is retried (up to 3 attempts) instead of failing the caller.

#### Operator notes

- `concurrent-scope=cluster` requires `jairouter.security.cache.redis.enabled` plus a Redis connection; without them the startup log reports an ERROR and counting falls back to local (one count per replica).

### [3.9.1] - 2026-11-28 - Removal of `/api/tracing/query/performance/errors`

`GET /api/tracing/query/performance/errors` has been removed. It was a functional subset of
`/api/tracing/query/error-analysis` — `errorTrend` came from the same method, and the error-rate
distribution lacked the `operation` / `instance` / `client` filters — and its `commonErrors` field
was always an empty array (the code comment said "simulated"). After the console switched its error
trend to `/error-analysis`, nothing called it.

- **Callers must migrate**: scripts still hitting this endpoint will get 404; use
  `GET /api/tracing/query/error-analysis` instead (three filters, `errorTrend`, three ranking
  dimensions and `filterOptions`).
- **Cleaned up alongside**: the frontend `getErrorAnalysis()` helper and the `ErrorAnalysis` /
  `ServiceErrorRate` / `CommonError` type definitions.

### [3.9.1] - 2026-11-28 - Console menu re-grouping, dark-mode readability and list-page consistency

- **Menu re-grouping** (URLs, permission codes and page count unchanged — still **8 groups / 35 items / 49 pages**):
  - Audit Logs moved from Security to Observability;
  - Response Cache Management and Quota Runtime Config moved out of Traffic Governance to the platform side;
  - Account Management, Permission Management and SLA Access moved out of the system group into a new top-level group **Access & Identity**;
  - the former System group is renamed **Platform Settings** and split into sections: Runtime Configuration / Deployment & Infrastructure / Audit.
- **Dark-mode readability fix** ([#1178](https://github.com/Lincoln-cn/JAiRouter/issues/1178)): with a manually selected dark theme the `body` inherited the near-black first-paint color (1.03:1 contrast), making config labels unreadable; text color is now owned by the base rules in `tokens.css`, with `html.dark` first-paint styles plus table-header and `.config-label` colors fixed.
- **List-page and mixed-page rules applied**: 12 collection pages now follow "metric strip → toolbar → table → empty state", edit forms use right-side drawers and destructive actions use `ConfirmAction`; mixed pages were split into tabs or had their reference blocks moved below the editable ones.

### [3.9.1] - 2026-11-28 - Login protection configuration (persisted thresholds + lock release)

- **New codes `security:loginguard:read` / `security:loginguard:manage`** (76 permission codes): the first reads thresholds and locked principals, the second changes thresholds and releases locks. The six built-in role templates are unchanged; the paired-read table grows to 11 entries, and OPERATOR (55 codes) does not hold `loginguard:manage`, so B11 also withholds the matching read code.
- **New table `security_login_guard_config`** (single row, `config_id = 'default'`): `jairouter.auth.login-bruteforce.*` in `config/auth/login-guard.yml` only seeds the row when it is missing; afterwards the database is authoritative (same rule as `jwt_accounts`). The dev profile relaxes it to 20 failures / 5-minute window / 5-minute lock.
- **Readable rate-limit message**: the 429 body now says "too many attempts, retry in N min M s" instead of a bare "please retry later".
- **New endpoints** `GET|PUT /api/security/login-guard`, `GET /api/security/login-guard/locked`, `POST /api/security/login-guard/unlock`, plus audit events `LOGIN_GUARD_CONFIG_CHANGED` / `LOGIN_GUARD_UNLOCKED` (33 values, migration `V17`).
- **New page**: Security → Login Protection (`/security/login-guard`) with the threshold form, the list of currently locked principals, and server-side unlock.
- Migration `V17__login_guard_config.sql` creates the table and widens `security_audit.event_type` to 33 values; an existing deployment seeds the row on its first startup after the upgrade.

### [3.9.1] - 2026-11-28 - SLA access credentials (one-time token + refresh)

- **New codes `system:sla:read` / `system:sla:manage`** (74 permission codes) and two built-in role templates: `SLA_READONLY` (35 codes, read-only inspection) and `SLA_OPERATOR` (53 codes, inspection plus configuration writes).
- **New SLA endpoints**: `POST /api/auth/sla/bootstrap` (anonymous; exchanges a one-time token), `POST /api/auth/sla/refresh` (anonymous; exchanges the refresh credential); admin endpoints under `/api/security/sla/**` (accounts, bootstrap issuance, revoke).
- **New tables**: `sla_service_accounts`, `sla_bootstrap_tokens`, `sla_refresh_tokens` (migration V16).
- **New console page**: System → SLA Access (`/system/sla`).
- Four new audit events: `SLA_BOOTSTRAP_ISSUED` / `SLA_BOOTSTRAP_CONSUMED` / `SLA_REFRESH` / `SLA_CREDENTIAL_REVOKED`.
- Migration note: the SLA tool can replace `login()` in `sla/lib/client.mjs` (admin password) with bootstrap + refresh; the old path still works until then.
- **Live-run fixes (found against a running server while the unit tests were green)**:
  - `POST /api/auth/sla/bootstrap` and `/refresh` returned 401 `AUTH_MISSING` — the authentication filter runs before the authorization chain, so `permitAll` alone does not admit a request; both endpoints are now listed in the auth-excluded paths as well, guarded by `AnonymousEndpointConsistencyTest`.
  - SLA failure semantics now carry explicit statuses: invalid/used/expired token → 401, bound-IP mismatch or disabled account → 403, duplicate name → 409, unknown account → 404 (some cases previously surfaced as 500).
  - `expiresIn` is in **seconds** (default 3600); the examples used to say 60 and have been corrected.
  - Newly added built-in roles are now seeded from their template into an existing database; the additive reconcile used to skip roles with no rows at all, which left an upgraded deployment signing in and then failing with 403 everywhere.

### [3.9.1] - 2026-11-28 - Call-history bodies split from metadata

`callhistory:view` is split into `callhistory:read` + `callhistory:full-content`:

* **Metadata and bodies now have separate codes**: the read rule on `/api/call-history/**` requires `callhistory:read`; bodies of FULL-level records are decrypted (and a `FULL_CONTENT_ACCESS` audit entry is written) only for callers holding `callhistory:full-content`. Everyone else gets summaries with the encrypted fields stripped, on both list and detail. `DELETE /api/call-history/cleanup` still has no write rule and stays deny-by-default (ADMIN only).
* **Role impact**: OPERATOR inherits `callhistory:read` through the "all `:read` codes" rule (54 codes) and can browse records and summaries; `callhistory:full-content` is ADMIN-only by default; USER and VIEWER hold neither (VIEWER excludes it explicitly to stay at 31 codes). The catalogue grows from 70 to 71 codes.
* **Migration note**: `callhistory:view` no longer exists in the catalogue; deployments that manually granted it must switch to `callhistory:read` under System → Permissions (grant `callhistory:full-content` as well to read bodies).

### [3.9.1] - 2026-11-28 - Monitoring config page, one shared validator, and emergency impact preview

* **New System → Monitoring Config page**: two tabs — `Monitoring Config` (`/monitoring/config`) hot-edits the monitoring switch, metric prefix, collection interval, categories, six sampling ratios and collection performance (in-memory only; a restart restores the config files), and `Runtime & Emergency` (`/monitoring/config/runtime`) shows health, degradation, errors, cache and both circuit breakers while offering error reset, forced recovery, cache clearing and breaker open/close behind a confirmation. Menu visibility uses `monitoring:config:read`, write buttons use `monitoring:config:write`; of the built-in roles only ADMIN and OPERATOR can reach it.
* **Hot reload and emergency actions are audited**: a new `MONITORING_CONFIG_CHANGED` audit event (`AuditEventType` 26 → 27, with a V15 migration each for H2 and PostgreSQL) records actor, action and detail; an audit write failure never blocks the operation.
* **One validator for both write surfaces**: `/api/monitoring/config/*` and `/actuator/metrics/*` share the same sampling/performance bounds (sampling 0..1, `batchSize >= 1`, `bufferSize >= batchSize`), and a violation returns 400 on either path; `/actuator/metrics/*` is documented as the ADMIN break-glass bypass, marked `@Deprecated`, and is not consumed by the console.
* **Emergency impact preview**: `GET /api/monitoring/emergency/preview?action=` reports entry counts, the top error keys, the current degradation level and sampling ratios, and breaker state and failure rate before an action runs (lists capped at 20 rows, totals separate); the console feeds it into the confirmation popover.
* **Permission codes 71 → 72**: `monitoring:config:read` (read access to the page and the impact preview) is granted to OPERATOR through the manage/read pairing rule, since it already holds the write code (54 → 55); VIEWER stays at 31 and USER at 33, and neither sees the monitoring config page.

### [3.9.0] - 2026-11-20 - Console information architecture rebuilt, permissions bound to visible entries

This release turns the console from "features piled into a menu" into "one entry per object", and makes permission codes line up with menu entries: every page you can see has a code, and every code has a page.

**Permission model**

* **New AUDITOR role (7 roles / 79 permission codes)**: a minimal read-only set for third-party auditors - dashboard, audit log, page access heat, client access guide. No write actions.
* **"Self-only read" scopes**: added `callhistory:self:read`, `monitoring:tokenusage:self:read`, `monitoring:exceptions:self:read`. With these, the backend narrows responses through `DataScope` (call history by userId or keys the user owns; out-of-scope detail returns 404 rather than 403 so existence is not leaked).
* **USER template cut from 34 codes to 9**, each mapping to a page the role can actually open. On startup the seeder reclaims retired codes via `REVOKED_BY_ROLE` - the previous contract was append-only, so existing databases would otherwise keep codes with no entry.
* **Page-level audience contract**: menu items declare `object / audience / view`; the menu is filtered per role and the route guard sends a user back to their own role's home page.

**Console**

* **Five role home pages**: governance console (ADMIN), operations board (OPERATOR), my usage (USER), trends report (VIEWER), audit log (AUDITOR).
* **One entry per object (39 items / 53 pages)**: previously 49 flat items with configuration, lists and charts mixed inside the same group. Multi-view objects (call records/statistics, circuit breaker monitoring/history/config, deployment trio, monitoring config/runtime) are now single entries with a view switcher moved into the content area; the five playground tools and the client access guide became separate menu items.
* **Configuration pages: one save per page, switches apply immediately** via `ConfigPageShell` + `useConfigDraft`; the action bar stays pinned, switches apply on change and roll back on failure. Configuration pages no longer carry statistic cards or lists.
* **Collection pages use a right-side drawer**, observation pages share toolbar ordering and empty states, mixed pages are split into observation / list / configuration.
* **New pages**: SLA access, page access heat (stores only userId + path + role; no query strings, no client IP), login guard thresholds.

**SLA access**

* One-time bootstrap token exchanged for a long-lived refresh credential (90-day rolling by default), so deployments no longer store the admin password. `SLA_READONLY` / `SLA_OPERATOR` service roles can be revoked at any time.

**Visual**

* unslop pass: locally bundled Inter, a single accent (light `#0e7490` / dark `#6ee0e8`), ink-filled primary buttons, no pills or gradients, chart series palette decoupled from the accent, `--ja-primary` alias retired.

**Fixes**

* **Token usage and exceptions no longer leak across users (#1185 / #1189)**: `exception_events` gains `user_id` / `api_key_id` and backfills from call history by `trace_id` (V19).
* **Audit events keep the `details` column (#1186)**: `SecurityAuditEvent` had no such field, so rows written through `recordEvent` always stored an empty details.
* **Tracing search service-name dropdown works again** (backend field is `name`, the UI read `serviceName`); **API key permissions no longer show raw `imggen` / `imgedit`** (stored in canonical camelCase, UI tolerates historical lowercase rows); **the model & instances menu group icon is back**.
* **Single source for migration versions**: a guard test reads the version list from `db/migration` instead of four hard-coded literals.
* **dev scripts fixed**: `-Dserver.port` after `-jar` was dropped by the JVM (port silently ignored), `-Pfast` produced a thin jar without `static/admin`, and `dev-start.sh` had hard-coded paths.

**Upgrade notes**

* Two new migrations: `V18__ui_page_views.sql` (page access table) and `V19__exception_ownership.sql` (adds ownership columns to exceptions and backfills by `trace_id`; unresolvable rows stay empty).
* **The USER permission cut is a behaviour change**: after upgrading, USER only reaches the pages behind its nine entries. Integrations relying on the old `config:*:read` codes must be re-granted in Access & Identity -> Permissions.
* If custom console CSS references `--ja-primary`, switch to `--ja-accent` (the `-light-N` / `-dark-N` Element mirrors remain).

### [3.8.8] - 2026-11-16 - Tracing that can be investigated, not just watched

This release turns tracing into a usable investigation path: layered service names, console operations that leave a trail, error traces that survive eviction, tracing metrics that can back alerts, and an error view aggregated by dimension.

* **Service-name and span-kind layers (#1153)**: service names are now `gateway` (`/v1/**`), `console` (console and internal APIs) and `web` (static assets); spans carry `spanKind` (`SERVER` / `INTERNAL` / `CLIENT`). The detail drawer separates gateway time from upstream time.
* **Console operation records (#1154 / #1160)**: console write operations are traced with readable operation names (e.g. `cluster.config.update`) and their `trace_id` is written into the change audit; the "Operation Records" page answers who changed what and when, and links straight to the trace. Console writes are always sampled regardless of the global ratio.
* **Error traces kept apart and archived (#1155)**: error traces get their own 1000-entry retention area so console traffic cannot evict them, and 4xx/5xx traces are archived asynchronously into the new `trace_archive` table (7 days by default) so they survive a restart.
* **Tracing metrics (#1156)**: `jairouter_trace_requests_total`, `jairouter_trace_duration_seconds` (with histogram) and `jairouter_trace_errors_total`, plus `jairouter_web_requests_total` / `jairouter_web_errors_total` / `jairouter_web_errors_by_client_total` for static assets. Alerts are meant to be driven by Prometheus and an external Alertmanager; the product ships no push channel.
* **Error analysis view (#1167)**: the dashboard "Error Analysis" tab ranks errors by operation, upstream instance and client, with an error timeline and filters.
* **Call history stops losing records (#1165)**: a `Mono.zip` that never emitted when both sources were empty, a NOT NULL `trace_id` colliding with a missing fallback, and a batch queue that was never cleared. Call history now stores the real trace id, so slow calls link to their traces.

### [3.8.7] - 2026-11-14 - Probes ask the right endpoint, and a dependency failure no longer kills a replica

This release answers two questions: which endpoint should a probe call, and does a replica still count as alive when a dependency is down. Every Dockerfile `HEALTHCHECK` used to hit the aggregate `/actuator/health`, which includes `jwtRedis` and other dependencies — so a Redis hiccup marked the replica dead and restarted it, even though the replica could still serve requests. Deployment assets now use `liveness`/`readiness`, and dependency verdicts gained a hot-editable switch.

* **Deployment assets use dedicated probes**: all five Dockerfile `HEALTHCHECK` commands now hit `/actuator/health/liveness`, and the `healthcheck` in `deploy/demo/docker-compose.yml` hits `/actuator/health/readiness`. The aggregate health endpoint is no longer used by orchestration probes.
* **jwtRedis failure verdict can be turned off**: new `jairouter.security.jwt.redis-health.fail-health` (default `true`, preserving current behavior). When set to `false`, an unreachable Redis reports `UP` with a `details` entry describing the impact (rate limiting and quota fail open, JWT blacklist may be stale), instead of turning `/actuator/health` into a 503.
* **Readiness can aggregate dependencies**: new `jairouter.health.readiness.include-dependencies` (default `false`) plus an always-registered `readinessDependencies` aggregator. When enabled, the readiness probe consults `db`/`redis`, skipping contributors that are not registered and ignoring contributors that throw. It is off by default because draining traffic during a dependency outage widens the failure.
* **Configurable in the console**: the "System → Health Probe Settings" page reads and updates both switches with immediate effect, and shows a table of which endpoint each consumer should use. New permission codes `config:health:read/write` (67 → 69).
* **Documentation**: `api-reference/monitoring-api` gained three sections on choosing a probe endpoint (including why readiness excludes dependencies, given Spring Boot's strict membership validation), and probe examples in the deployment docs now use liveness.
* **Upgrade note (from 3.8.6)**: 3.8.6 had `config_sequences` inside `V1__baseline.sql`; this release moves it back to `V12__config_sequences.sql` so published migrations are no longer edited. Flyway validates checksums, so **a database created by 3.8.6** fails with `Migration checksum mismatch for migration version 1` and needs one `flyway repair`, or a startup with the new `--jairouter.migration.repair-on-start=true` (repair then migrate; remove the flag afterwards). 3.8.5 and earlier, and fresh installs, are unaffected — see "Upgrading an Existing Deployment (Flyway validation)" in `production.md`.

### [3.8.6] - 2026-11-14 - Multiple replicas start agreeing on configuration, members and health

This release addresses one class of problem: **in a multi-replica deployment every replica told its own story**. A configuration change was visible only to the replica that handled it, nobody could say how many replicas existed, and an upstream instance could be down on replica A while replica B still routed to it. All three now have an answer, and all three are visible in the console.

* **Configuration changes propagate across replicas (#1132)**: new `jairouter.cluster.config-sync.{enabled (default true), poll-interval-ms (default 5000), event-bus-enabled (default true)}`. Each replica polls the configuration version in shared storage and reloads when it advances; with `cluster.events.enabled` it also gets an immediate Redis pub/sub notification. The old "other replicas are not notified" contract is gone.
* **Configuration versions are unique across replicas (#1135)**: new `config_sequences` table (V12 migration) and `ConfigVersionAllocator`, which allocates a version with "read current value, compare-and-set, back off and retry" instead of "read max version and add one". Concurrent writes no longer collide on the same version.
* **Cluster member discovery and visibility (#1136)**: new `jairouter.cluster.{mode=auto|standalone|cluster, advertise-url, heartbeat-interval-ms=5000, ttl-seconds=15, member-store=redis|db}`. In cluster mode every replica renews a member record every 5 seconds (Redis lease or PostgreSQL table) and expiry decides liveness; `GET /api/cluster/status` returns the member table, the configuration version and a summary, and the console gets a "System → Cluster Settings" page. **Standalone costs nothing**: when the verdict is standalone, no heartbeat thread starts at all.
* **Upstream health is shared across replicas (#1137)**: new `jairouter.cluster.health-sharing.{enabled (default false), mode=local|shared|quorum, tolerance-count=1, grace-seconds=30}`. Off by default, so behavior is unchanged; once on, routing can consult other replicas' reports. Under `quorum`, a healthy local verdict wins, and an unhealthy local verdict requires enough replicas to see the instance healthy.
* **Optional-condition queries now run on PostgreSQL (#1134)**: the three "skip this condition when the parameter is null" JPQL queries for audit events, exception events and call history became Spring Data Specification predicates built only from the parameters that are present. On PostgreSQL the old form failed with `could not determine data type of parameter $1` (H2 inferred it, so the tests never caught it). A static guard now fails the build if `(:param IS NULL OR ...)` reappears.
* **Health checks no longer turn `/actuator/health` into a 400 (#1133)**: both `Health.Builder#withDetail` and `Map.of` reject null, and Redis timeouts often carry no message, so the health indicator threw an NPE that the global exception handler rendered as 400. New `HealthDetails.safeMessage(Throwable)`; nine call sites across three indicators now use it.

**Rate limiting and quota**

* **Per-API-key per-minute limiting joined the main path (#1113/#1114)**: a fixed-window per-minute limiter (`jairouter.ratelimit.apiKey.*`, on by default) runs before the quota check and answers 429 with `X-RateLimit-*` headers; under multiple replicas it uses an atomic Redis Lua increment so the ceiling is global, and degrades fail-open when Redis is unavailable. The old per-minute limiter on the authentication side is removed to avoid double accounting. Quota windows no longer include `MINUTE` (existing data stays readable).
* **Configurable in the console (#1116)**: the "Traffic governance → Rate limiter" page reads and edits the per-minute parameters; changes apply immediately, and fields that need a restart say so. New permissions `config:ratelimit:read/write`.

**Deployment and operations**

* **Kubernetes multi-replica assets (#1108–#1113)**: `deploy/k8s/base/postgres.yaml` (Secret + Service + StatefulSet), ConfigMap gains `DATABASE_URL`/`USERNAME` and `semantic-cache.redis.enabled`, and the Deployment injects `DATABASE_PASSWORD` through a secretKeyRef; the migration Job moved to `deploy/k8s/migrate/` with a companion `deploy/k8s/apply.sh`.
* **Lifecycle scripts (#1117, #1140)**: `deploy/lifecycle/{linux,windows}` was exercised end to end on a real server (install, uninstall, reinstall, purge) and nine classes of problems were fixed: docker compose detection, `--dry-run` requiring the jar, a missing prefix-ownership guard, a hard-coded env file path that collided across instances, `spring.config.import` taking precedence so the configured port was ignored, unquoted `JAVA_OPTS`, logs landing outside the install directory, rollback killing only the wrapper shell and leaving an orphaned java holding the H2 lock, and non-purge uninstall deleting the ownership marker.

**Session stickiness and the console**

* **Startup warning when stickiness cannot work (#1127)**: with `sticky.enabled=true` and more than one instance, the load balancer never spreads. Startup now logs a `STICKY_INEFFECTIVE` warning with the fix command, and `sla doctor` checks for it too.
* **Stickiness scope made visible (#1128–#1130)**: the service management page gains a "Stickiness" column and a scope selector (same credential + same model / same tenant across models), and marks "sticky + multiple instances" rows with an orange tag.

**Other**

* Authentication failures now say which header and which endpoint to use (#1124); an API key without explicit `permissions` defaults to all service types (#1125).

### [3.8.5] - 2026-11-12 - Instance changes no longer wipe service-level config

This one has the same shape as the previous release: **what was written on one path is dropped on another**.
Every instance mutation (`createInstance` / `updateInstance` / `deleteInstance`) ends by calling `saveVersion()`,
which builds the new version from `buildFullConfigFromDatabase()` and immediately refreshes the runtime config -
and that method started from a **fresh empty map** per service, writing only `adapter`, `loadBalance`, `instances`.

So after "disable session stickiness, then add an instance", stickiness silently went back to enabled;
service-level `rateLimit`, service-level `circuitBreaker` and `fallback` were dropped, and
`loadBalance.hashAlgorithm` was reset to `md5`.

* **Instance mutations keep service-level config (#1102)**: `buildFullConfigFromDatabase()` now starts from the
  existing service config and only overrides `adapter` and `loadBalance.type` from the entity; other keys are
  preserved and `hashAlgorithm` is no longer hard-coded.

### [3.8.4] - 2026-11-12 - Stickiness state is now visible in the API

The previous release made stickiness configurable, but the read side never returned it:
`GET /api/config/type/services/{type}` is built from `ServiceConfiguration#toMap()`, and that record had no
`sticky` field, so the written toggle vanished from the response. Operators could not see the current state,
the console could only show the default, and the SLA `verify` check could not confirm a disable had taken effect.

* **The service config read endpoint now returns `sticky` (#1099)**: new `StickyConfiguration` record and a
  `sticky` field on `ServiceConfiguration` (with a compatibility constructor so existing callers are untouched).
  `fromMap` accepts booleans and the strings `true` / `false`; an unparsable value is **not** written as `false`
  (`getStickyScope` treats anything but TRUE as disabled, so writing false would silently turn stickiness off);
  services that never configured it do **not** emit the key, so "unset" stays distinguishable from "explicitly on".

### [3.8.3] - 2026-11-12 - Sticky sessions can now be turned off

With more than one instance of a service, every load balancing strategy (`round-robin` / `random` /
`least-connections` / `ip-hash` / `consistent-hash`) kept sending all requests to the same instance. The
balancer itself was correct: **session stickiness is enabled by default** and **could not be disabled**.
`getStickyScope` falls back to `tenant_model` affinity (keyed by `apiKeyId|serviceType|modelName`) whenever
a service has more than one instance and no explicit `sticky` block. The config API had no `sticky` field and
`ConfigConverterHelper` did not parse the block, so even `sticky.enabled=false` in YAML had no effect.

Stickiness is intentional (it helps upstream prefix caching), but being invisible and unavoidable made it look
like a load balancing bug.

* **Service config accepts `sticky` incrementally (#1095)**: `PUT /api/config/type/services/{type}` now takes
  `sticky` (`enabled` / `affinityKeyScope`) using the same incremental merge as #1088, and
  `ConfigConverterHelper` parses it so disabling actually takes effect at runtime. An unparsable value keeps the
  `true` default instead of accidentally disabling stickiness.
* **New console toggle**: "Services -> Edit" shows the effective value (displayed as on when unset, matching the
  server default) and submits it explicitly, with a hint that the load balancing strategy will not spread traffic
  while it is on.
* **SLA toolchain `sla-0.2.2`**: new `sticky.toggleable` check in `verify`; `lb.spread` now checks stickiness
  first and reports "load balancing overridden by session stickiness" instead of a balancer defect; the `bundle`
  summary gained a "load balancing and session stickiness" section.

### [3.8.2] - 2026-11-12 - Gateway behavior fixes: config writes, load balancing, quota and operations

The common thread this round is "the configuration looked applied but was not": service updates wiped omitted
fields, least-connections never spread load, per-key quotas never blocked anything, and the tracing drop rate sat
at 50% forever. None of these produced an error - they only showed up under real load and careful comparison.

* **Service config updates merge incrementally (#1088)**: `PUT /api/config/type/services/{type}` used to build a new
  map from scratch keeping only `instances`, so any omitted `adapter` / `rateLimit` / `circuitBreaker` / `fallback`
  was silently cleared while the endpoint still returned success (observed: chat's `adapter: gpustack` became
  `null` and the whole service type stopped routing). It now starts from the existing config, treats `null` as
  "no change", merges nested blocks field by field, and finally writes back `fallback`.
* **Least-connections actually spreads (#1085)**: the tie comparison used strict less-than, so with equal weighted
  connections the first instance always won and sequential requests all landed on one instance. A rotating cursor
  now picks the starting point; instances with fewer connections still win.
* **Deleting an instance clears its circuit breaker (#1086)**: only the persisted row was removed, leaving the
  registry entry to be reused by a new instance with the same `baseUrl`.
* **Health-check logging throttled (#1087)**: an unreachable upstream wrote one WARN per instance per round
  (4653 lines in 22 minutes), pushing real errors out of the rotation window. WARN is now emitted only on state
  transition.
* **Quota ledger enabled by default (#1089)**: `QuotaProperties.enabled` defaulted to `false`, so
  `QuotaEnforcementService` let everything through and per-key limits never applied (observed: a key with
  `dailyRequestLimit=5` served 8 requests). Default is now `true`; set `jairouter.quota.enabled=false` to opt out.
* **Container memory settings (#1090)**: all six Dockerfile definitions set both `-Xmx` and `-XX:MaxRAMPercentage=75.0`, and
  `-Xmx` won - a 2GB container still capped the heap at 512MB. `-Xmx` is removed so the heap follows container memory.
* **Deployment docs cover directory ownership (#1090)**: the image runs as uid/gid 10010; root-owned `data/` and
  `logs/` cause a `Permission denied` restart loop with empty logs. The docs now include the initial
  `chown -R 10010:10010`.
* **`/actuator/info` exposes build.version (#1077)**: previously only `tracing.config.serviceVersion=1.0.0`
  (not the product version), so the SLA toolchain could not check version compatibility.
* **Missing static assets are traceable (#1079)**: a missing build artifact returned nothing and logged nothing,
  while Prometheus templated the URI to `/admin/**`. It now logs a WARN and returns a `text/plain` 404.
* **threaddump exposed in production (#1081)**: there was no way to capture evidence from a hung or deadlocked
  process. heapdump stays disabled on purpose (hundreds of MB per dump).
* **Tracing drop rate no longer inflated (#1083)**: expired entries were removed from a shadow queue used only for
  capacity checks, then processed normally and counted as handled - and also counted as dropped, pinning the rate
  near 50%. Genuine drop accounting is unchanged.

**Upgrade notes**

* **Quotas now actually block**: per-API-key daily/hourly/monthly request and token limits take effect and return
  429 when exceeded. Set `jairouter.quota.enabled=false` to keep the previous behavior.
* **Container heap ceiling changed**: no longer a fixed 512MB/1GB/256MB but 75% of container memory. Adjust if you
  run very small containers.
* **`/actuator/info` gains a `build` section** and `threaddump` is exposed in prod only; clients with strict
  response assertions need to adapt.
* **Service config writes are incremental**: clearing a field by sending `null` (for example `fallback`) no longer
  works; use version rollback instead.

### [3.8.1] - 2026-11-08 - Availability audit fixes: image routing, health verdicts, console fallbacks

This release is the outcome of a dedicated audit aimed at one question: can the web console and the server be taken down by anything in the current tree? The audit covered the built frontend bundle, all 55 console routes, 325 OpenAPI paths and a real running instance. No P0 issue was found. What was fixed are three cases that looked fine but silently degraded, plus a set of problems visible to operators.

* **Service type resolution for the image services (#1031)**: the resolver compared a lowercased, hyphen-stripped key against the camelCase constant `ServiceTypeConstants.IMG_GEN` (value `"imgGen"`), a comparison that could never be true; `ServiceType.valueOf("imggen")` failed for the same reason, because the enum values are camelCase. As a result `img-gen`, `imgEdit` and `img-edit` all resolved to `null`, and the runtime `getAllInstances()` / `getAvailableServiceTypes()` quietly dropped those services. Image editing answered `404 No instances found` on every request, and both image services never took part in health checks or statistics (the batch covered 5 services / 7 instances while the configuration holds 7 services / 9 instances). Resolution now lives in a single `ServiceTypeNames` helper (case-insensitive enum match first, then a normalized alias table), the two duplicate implementations in `ConfigurationValidator` and `ConfigValidator` delegate to it, and a round-trip test asserts that every enum value can be resolved back from its config key. After the fix the health batch covers 7 services / 9 instances, `/api/models/stats` reports 1/1 instead of 0/0, and `/v1/images/edits` forwards upstream instead of failing locally.
* **Blank page for unmatched routes (#1032)**: the console had no catch-all route, so any mistyped or stale address rendered a fully blank page with no layout and only the site name in the title, which reads as a broken server. It now falls back to a 404 page inside the normal layout, showing the requested path and offering "back to dashboard" / "go back".
* **Static asset caching (#1033)**: the entry page and the hashed build output under `/admin/assets/**` were all served `no-cache, no-store`, forcing about 3.3 MB to be downloaded again on every refresh. Missing assets were also answered by the SPA fallback as `text/html` with status 200, so a `.js` request could receive HTML and fail with an unhelpful MIME error. Hashed assets now carry `max-age=31536000, immutable`, everything else stays `no-store`, and a missing asset under `/admin/assets/**` returns 404.
* **Response semantics of `/v1/images/edits` (#1034)**: the endpoint only accepts `multipart/form-data`, but a JSON request reached the wildcard fallback and got a 501 saying the endpoint is not provided over `/v1` — in a message that also claimed image generation and editing are already mapped natively. JSON requests now get 415 with instructions for submitting `image` as a file field plus normal form fields, and the remaining 501 message states the actual coverage.
* **Landing pages for parent menu entries (#1035)**: `/config`, `/security`, `/system`, `/monitoring` and `/tools` had no redirect and rendered only a breadcrumb. Each now redirects to its first child.
* **Duplicated log lines in production (#1036)**: the `prod` profile attached both `CONSOLE` and `ASYNC_TRACING` to the root logger, and the latter writes straight to stdout, so every line appeared twice in container logs. The tracing appender is gone from that profile; structured events still go to `ASYNC_STRUCTURED`, and the `json-logs` profile still offers JSON on stdout.
* **Schema ownership on H2 (#1037)**: H2 ran Flyway and also kept `ddl-auto=update`, so on every start Hibernate probed each table, failed to find it, and re-issued `CREATE TABLE`, producing a dozen `Table "xxx" already exists` warnings with stack traces. H2 now lets Flyway own the schema the same way PostgreSQL does (`ddl-auto` overridden to `none`); the 24 entity tables were diffed against the H2 scripts and match one to one.
* **Migration baseline version (#1046)**: following the previous change, a database that already had tables but no `flyway_schema_history` had its baseline set at version 1 and then replayed V2..V11, failing on `ADD COLUMN deleted` in `V6__jwt_account_soft_delete` because the column already existed. The baseline version is now taken from the newest script in the migration directory, so such a database is accepted as current and no history script is executed.
* **False healthy verdicts (#1038)**: the check `probeHealthy || failureStreak < failureThreshold` applied hysteresis unconditionally, and with a previous state that defaulted to true, the first failure of an upstream that had never succeeded was absorbed and recorded as healthy — with every upstream unreachable, the health report still said `9 healthy / 0 unhealthy`. Only instances that have actually been probed successfully now get hysteresis; the rest are reported unhealthy on the first failure.
* **Static asset compression (#1039)**: three console chunks exceed 1 MB and nothing was compressed. With `server.compression` enabled (verified on the Netty stack) `/admin/assets/*.js` returns `Content-Encoding: gzip` when asked; SSE endpoints are unaffected, since `text/event-stream` is streamed chunked and is not compressed.
* **Image metadata and jar selection (#1047, #1048)**: all six Dockerfile definitions pinned `LABEL version` to `3.1.1`; it is now injected as the `APP_VERSION` build argument, which both the CI workflow and the build script pass. `COPY target/model-router-*.jar app.jar` failed with an unrelated message when `target/` held more than one jar; the jar is now copied to a directory first and a single-jar assertion prints the actual contents on failure.

**Upgrade notes**

1. **H2 schema is owned by Flyway from this release on** (#1037, #1046). A normal upgrade needs no action. If the startup log shows `Successfully baselined schema with version: 11`, that database had no migration history and was accepted as current; if its structure is in fact behind 3.8.1, missing columns are not added automatically and need manual review. The log line is the signal to look for.
2. **Health numbers may look worse than before** (#1038). Upstreams that were previously reported healthy by mistake are now reported unhealthy. This is a correction, not a regression, but a monitoring baseline built on the old numbers needs to be taken again.
3. **Response compression is on** (#1039). If the front proxy or gateway also compresses, disable it on one side to avoid compressing twice.
4. No public API contract changed. The JSON request to `/v1/images/edits` moved from 501 to 415 because the old code did not describe the real reason; multipart requests behave exactly as before.

### [3.8.0] - 2026-11-08 - Unified instance identity, breaker failure detail, shared semantic cache backend

- **Instance identity unified as UUID (#1009)**: `instanceId` used to carry two different meanings — the query API returned the string form of the database primary key ("1"), while the breaker and rate limiter runtime keys used the UUID from services.yml, so passing the former to breaker admin endpoints always failed. The DTO `instanceId` now always returns the UUID (matching the `service_instance.instance_id` column); the database primary key stays in the `id` field. Admin endpoints accept both forms (UUID or plain numeric key), so existing integrations keep working; rule TARGET_INSTANCE and pool member matching accept UUID, instance name and primary key alike.
- **Circuit-breaker 503 carries the real failure detail (#1010)**: the 503 raised when every instance is open used to say only "all instances are in circuit breaker state", hiding the real failure (connect failure, timeout, 5xx). The 503 body `data` field now carries the latest failure (`lastFailure: {instanceId, instanceName, reason, at, exceptionClass}`); `GET /api/config/instance/{serviceType}` gains `circuitState` / `openedAt` / `lastFailureReason` fields; the breaker reset response also carries `lastFailureReason`.
- **Downstream failure logs gain the target address (#1011)**: 502/504 error logs used to print only the exception class name, with no target instance address. Logs now carry `target=host:port` (extracted from the exception message along the cause chain) and the full stack. Logs never carry request bodies or credentials; clients still never see internal addresses.
- **Instance queries carry adapter diagnostics (#1004 observability)**: `GET /api/config/instance/{type}` gains `adapterResolved` and `adapterWarning`. When no adapter is configured, the warning states that the request will fail at forward time and where to set it; when the configured adapter is not registered, the warning lists the registered names. `adapterResolved` is three-state: `true` / `false` / `null` (unknown when the registry is unavailable, never a false alarm). Both fields are diagnostic only — health status and routing are unchanged.
- **Pluggable shared backend for the semantic cache (#1002)**: the near-neighbor pool lived in process memory, so multi-replica deployments saw the hit rate drop to 1/N with no signal. A `SemanticCacheStore` interface is introduced; the default stays in-memory (behavior unchanged). A new Redis backend (`jairouter.semantic-cache.redis.enabled`, default false, entries stored in a hash, encrypted with AES) lets replicas share one cache; cross-tenant isolation is unchanged (tenant A entries are never returned to tenant B). The multi-replica self-check gate warns when replicas run without this switch.
- **Gateway value summary card (#1005 completed)**: the dashboard gains a "value" card showing the semantic cache hit rate, saved upstream calls, guard hits (redaction / blocking) and the slowest outbound instance — all from runtime counters, no cost figures.
- **Fixes**: container-network upstream access by compose service name returned 502 (#1014: the SSRF guard delegated DNS resolution to the Netty DNS resolver, which cannot resolve Docker built-in DNS names; resolution now uses the JDK default resolver, guard checks unchanged); service-level adapter config was not copied onto instances (#1004: initialization now applies instance-level then service-level then global default; existing instance rows need one re-save in the console or a re-init).
- **Docs**: the performance KPI table gains a row-by-row mapping to the measured baseline (#944), including the limits of the capacity formula; the scripts/ directory is cleaned up (three one-off scripts from the v1.8.1 and v2.x era removed; the README now matches the real layout - the tools/ table had been listing three files that do not exist).

**Upgrade notes**

1. **The `instanceId` meaning change is a public contract change**: any script or integration that used `instanceId` as a database key must switch to the `id` field (plain numeric calls to admin endpoints keep working through the dual-form parser). The frontend and admin APIs are unaffected.
2. The semantic cache Redis backend is off by default; behavior is unchanged unless enabled. Enabling needs a reachable Redis, and is recommended for multi-replica deployments.
3. The 503 body `data` field used to be null; it now carries the failure detail in breaker scenarios — parsers that read only `success`/`message`/`errorCode` are unaffected.

### [3.7.3] - 2026-11-06 - Field-level policy and streaming support for reversible redaction

- **Field-level policy now works**: `json-paths` was defined in the settings since the feature landed but had no consumer — matching always ran over the whole body. A setting that is accepted but ignored is worse than no setting at all. Matching is now scoped to the configured paths, supporting both `$.a.b` and `$.a[*].b`, with placeholder numbering continuing across paths. When no path matches, the body is not JSON, or parsing fails, matching **falls back to the whole text**, so a misconfigured path never causes a missed redaction.
- **Streaming now covered**: previously only the non-streaming path was redacted, so with the feature on, PII in a streaming request still went upstream in the clear. The request side is now redacted as usual and the response side restores each chunk on its own. There is no cross-chunk buffering: when the upstream splits a placeholder across two chunks, that piece is not restored — the client sees a complete `[PII_1]` once adjacent chunks are concatenated, and the real value never leaves the gateway because it was already replaced on the request side.

**Upgrade notes**

1. Neither change alters behavior by default — reversible redaction is still off until you enable it.
2. If you had configured `json-paths` believing it took effect, behavior changes after upgrading: only the fields at those paths participate in matching. To restore whole-body matching, clear `json-paths`.
3. In streaming, a placeholder split across chunks is not restored. That is the "keep placeholders, never guess" rule showing up on the streaming path, not a defect.

### [3.7.2] - 2026-11-06 - Semantic cache, reversible redaction, and usage data retention

- **Semantic cache (optional, off by default)**: when the exact cache misses, a SimHash near-match can reuse a previous response. Configured under `jairouter.semantic-cache.*`, `enabled: false` by default. SimHash was chosen over vector embeddings because an embedding call would add one more upstream round trip per request, while the whole point of a semantic cache is to remove one; the cost is that only reworded versions of the same question match, not genuinely different phrasings.
- **Reversible redaction (optional, off by default)**: ID card numbers, mobile numbers, bank cards and email addresses in the request are replaced with `[PII_n]` before the request leaves the gateway, then restored in the response. Rules are configurable; each original value is encrypted with AES-256-GCM into `pii_token_vault` with a TTL and cleaned up automatically. Restoration is a literal string substitution only, so a placeholder the model rewrote is returned unchanged rather than guessed. Every restoration writes a row to `pii_access_audit` containing scope, caller, path and restored count, with no original values. Configured under `jairouter.pii.reversible.*`, `enabled: false` by default.
- **Usage data retention**: `token_usage` had no cleanup task at all (the other six tables did), so it grew without bound on long-running deployments. A daily retention job has been added (90 days by default, runs at 03:00, staggered against the call history cleanup). Configured under `jairouter.monitoring.token-usage.*`.

**Upgrade notes**

1. All three capabilities are off by default; upgrading does not change behavior until you enable them.
2. Two new database migrations: `V9` (reversible redaction vault) and `V10` (redaction audit). Applied automatically at startup.
3. New configuration file `config/security/pii-reversible.yml` (off by default, no rules), added to `spring.config.import` in `application.yml`.
4. Reversible redaction currently covers the non-streaming JSON path only; the streaming path is not wired (#989) and the field-level policy does not yet consume the `json-paths` setting (#988). Both are recorded as issues, and streaming will behave differently from non-streaming when this capability is on.
5. The vault lookup during restoration runs on the event loop thread (the same as the existing token accounting in that method) and takes roughly a millisecond; if reversible redaction becomes a hot path it needs `boundedElastic` plus `flatMap`.

### [3.7.1] - 2026-11-04 - Container image build fix (#980)

#### Fixed

- **Container image build failure**: `Dockerfile.optimized`, `Dockerfile.distroless`, and `Dockerfile.jlink` still used the `layertools` packaging mode removed in Spring Boot 4.0, so the `v3.7.0` image build failed at the `extract` step (`Error: Unsupported jarmode 'layertools'`). All three variants now use the `tools` mode, matching the main `Dockerfile`.

#### Notes

- The `v3.7.0` GitHub Release and jar are unaffected; this release only restores the container images.


### [3.7.0] - 2026-11-04 - Spring Boot 4.1 upgrade and Jackson 3 migration (#963-#978)

The headline of this release is the **framework upgrade**: Spring Boot 3.5.16 to 4.1.2, with the application code moved to Jackson 3. OSS support for 3.5 ended on 2026-06-30, so staying on it means security fixes only through a commercial subscription.

The upgrade also surfaced two real constraint gaps that had nothing to do with the framework version (see "Fixes").

#### Upgrades

* **Spring Boot 4.1.2**: the modular split moved a large number of packages; Spring Security 7 changed the authorization contract; Spring Framework 7's `HttpHeaders` no longer implements `MultiValueMap`.
* **Jackson 3**: 169 files moved from `com.fasterxml.jackson.*` to `tools.jackson.*`. The trigger was a real defect: 4.1's HTTP converters use Jackson 3 while the application code used Jackson 2, and with both on the classpath the request body forwarded upstream turned into `JsonNode` getter output (see "Fixes").
* **Flyway via starter**: since 4.0, Flyway auto-configuration only lives in `spring-boot-starter-flyway`.

#### Fixes

* **Corrupted forwarded request bodies (P0)**: after the 4.1 upgrade every request the gateway forwards (chat / embeddings / rerank / tts) carried a body shaped like `{"array":false,"nodeType":"OBJECT",...}`, which upstreams necessarily rejected. Root cause was two Jackson versions coexisting; fixed by migrating to Jackson 3.
* **Timestamp columns missed NOT NULL**: 21 `created_at` / `updated_at` columns were nullable in the `V1` baseline while the entities declared `nullable = false`. H2 runs in `update` mode and never adds the constraint, so a fresh start reported nothing; only the schema comparison test caught it. Added `V8` (one for h2, one for postgres; backfill then constrain).
* **Migration job did nothing**: with only `flyway-core` declared, 4.1 does not run migrations; the `migrate` profile exited cleanly (code 0) without even creating `flyway_schema_history`.
* **Redis dependency missing from the jar**: `spring-boot-starter-data-redis-reactive` was marked `optional`, and since 4.1 boot marks `spring-data-redis` optional as well, so the packaging plugin dropped the whole closure and the app failed at runtime with `NoClassDefFoundError: ReactiveStringRedisTemplate`. This project is an application, not a library, so the marker was removed.

#### Upgrade notes

1. **`-DskipTests` changed meaning**: since 4.1 it no longer skips AOT processing of tests; use `-Dmaven.test.skip=true`. CI and build scripts were updated.
2. **Timestamp columns become NOT NULL**: `V8` backfills historical NULLs with the current time (rows that genuinely were NULL have no real timestamp to restore).
3. **JSON object key order changed**: Jackson 3 discovers properties in a different order than 2.x. Key order carries no semantic meaning for JSON objects, but anything comparing raw response strings should be checked.
4. **The `yyyy-MM-dd HH:mm:ss` format is preserved**: internal caches (JWT blacklist entries stored in Redis) keep the previous format, so existing data remains readable.
5. The dependency security baseline was scanned again against the new BOM; two previously accepted Spring Framework advisories no longer apply and were removed from the accepted list.

### [3.6.0] - 2026-11-02 - Streaming response guard, remaining capacity metrics, and throughput figures replaced with measurements (#944-#966)

The headline of this release is the **streaming response guard**: until now response sanitization only covered non-streaming paths, so `stream=true` sent sensitive content through untouched. This release also adds the last missing capacity metrics and replaces three throughput figures that had no measurement behind them.

#### New capabilities

* **Streaming response guard (SSE)**: with `stream=true`, every chunk is evaluated before it reaches the adapter transformer, with three possible outcomes: allow, redact, or abort. On redact, the rewritten text continues through the normal transformation; on abort, the stream is closed with a terminal frame and the response is **not written to cache** (otherwise a truncated body would be replayed later). Internal guard failures degrade to allow with a warning — the guard must never become the source of an interruption. Disabled by default.

  ```yaml
  jairouter:
    guard:
      enabled: true
      redact:
        patterns:
          - name: phone
            regex: '\b1[3-9]\d{9}\b'
            replacement: '[PHONE]'
      block:
        patterns:
          - name: api-key
            regex: '(?i)sk-[a-z0-9]{8,}'
  ```

* **WebSocket active session count**: new `jairouter.ws.active.sessions{endpoint}`, covering the circuit breaker and load balancer monitoring channels.

#### Observability

* Two metric families are now documented: `jairouter.sse.active.connections{endpoint}` and `jairouter.ws.active.sessions{endpoint}`.
* The docs now state the reading order: check the two queueing metrics first (outbound pool pending, Hikari pending), then the long-lived connection counts.

#### Documentation and figures

* `troubleshooting/performance.md` gains a **streaming** baseline (concurrency 10 / 50 / 100: 111.4 / 599.7 / 465.3 RPS) together with the precondition that all three rate-limit layers and the circuit breaker must be disabled before measuring.
* Three throughput figures with no measurement behind them are replaced: `reference/faq.md` claimed "1000+ RPS, P95 < 100 ms, 1000+ concurrent connections"; `monitoring/performance.md` claimed "950 RPS with monitoring enabled, 5% overhead" and told readers to run a benchmark test class that **does not exist**. Both now point at measured numbers and reproducible commands.
* Storage examples in `configuration/store-config.md` and `configuration/index.md` use the real `spring.datasource.*` / `spring.datasource.hikari.*` keys (the old examples used removed R2DBC keys and a nonexistent `store.type: file`).

#### Upgrade notes

1. **The guard is disabled by default** — this release does not change the response body of any existing deployment. Validate your rules in staging before enabling.
2. A new `config/router/guard.yml` is imported through `spring.config.import`; deployments without custom rules need no action.
3. Aborted streams never populate the response cache — that is an intentional contract, so cached entries can never be truncated bodies.
4. The guard evaluates chunk by chunk and does not carry state across chunks: a sensitive string split across two chunks will not match. This is a documented boundary; evaluate separately if you need cross-chunk buffering.
5. Throughput numbers in the docs are now measured values. If earlier capacity planning cited "1000+ RPS", recompute against the new table.

### [3.5.10] - 2026-11-01 - Measured performance baseline, E2E and coverage gates, OpenTelemetry migration (#940-#959)

The batch after v3.5.9 closes three areas that had never been systematically covered:
performance capacity now has reproducible load-test assets and measured numbers, the console
E2E suite actually runs in CI, and the coverage gate went from "configured but never executed"
to a real gate. The OpenTelemetry 1.35 to 1.67 migration is included as well.
**No API-breaking changes**; four things worth knowing are listed in "Upgrade notes" below.

#### Performance and capacity

- **Load-test assets and a measured baseline (#944)**: added `scripts/perf/mock-upstream.mjs` (a dependency-free OpenAI-compatible upstream) and `scripts/perf/loadtest.mjs` (a dependency-free load generator reporting RPS / p50 / p95 / p99 / error rate). `troubleshooting/performance.md` (zh/en) gained a "How we measure in this repository (reproducible)" section: the three rate-limit switches, a dedicated database recommendation, the three commands, the baseline table and how to read it. The "RPS > 100" claim in the docs had never been measured on a real build.
- **Connection pool parameters made explicit (#945)**: `config-service/core.yml` now carries a `hikari` block (`maximum-pool-size: 10`, `minimum-idle: 2`, `connection-timeout: 30000`, `max-lifetime: 1800000`). These are the values Hikari used implicitly, so **runtime behavior is unchanged**; the point is that pool sizing becomes a reviewable decision. `HikariPoolSettingsTest` binds the real YAML and asserts all four values (10 to 20 turns it red).
- **The saturation was not the connection pool (#945)**: at the ~100 RPS saturation point the pool is not the bottleneck. Raising it from 10 to 32 at concurrency 100 gave 384.7 versus 368.6 RPS while p99 went from 1160 ms to 2552 ms; the outbound reactor pool never had a pending connection; three jstack samples showed all 8 `reactor-http-nio-*` threads parked in `Selector.select`. The actual cause was **dev profile logging `org.unreal.modelrouter` at DEBUG**: a 20-second run wrote 425,210 lines (about 21k lines per second). Switching to WARN raised throughput from 97.2 to 320.5 RPS and dropped p50 from 493 ms to 79.8 ms at the same concurrency. The docs now say "turn off DEBUG before load testing".
- **Capacity metrics filled in (#947)**: the outbound pool now publishes `jairouter.outbound.requests.inflight` and `outbound.request.duration`, and reactor's built-in metrics are enabled (`reactor.netty.connection.provider.*` tagged `name=jairouter-outbound`). SSE long connections publish `jairouter.sse.active.connections` labelled by endpoint, wired into `v1-chat-completions`, `chat-completions`, `anthropic-messages` and `health-status`. The response cache publishes `jairouter.cache.response.size` (estimated on demand, without triggering cleanup).

#### CI gates

- **The coverage gate runs for the first time (#949)**: the JaCoCo rules were defined inside an execution while CI only ran `mvn -B test`, so `check` never fired. Measured coverage was 54.23% lines and 32.47% branches. The rules are now plugin-level, CI runs `mvn -B jacoco:check` explicitly, and the thresholds sit just below the current values (0.52 lines, 0.31 branches, 0.35 complexity).
- **Console E2E in CI (#948)**: added `.github/workflows/e2e-smoke.yml`, which boots a real backend and runs the `smoke,overview` specs whenever frontend or backend code changes, dumping backend logs on failure. `harness.mjs` no longer hard-codes a Chromium path from the developer machine (it reads `CHROMIUM_PATH` or asks playwright); `runner.mjs` gained an `E2E_MIN_CHECKS` anti-vacuous-pass guard (fewer checks than the floor exits 1, so "one check ran" cannot look green). The four overview-page jump assertions now match both Chinese and English labels instead of depending on browser locale.

#### Dependencies

- **OpenTelemetry 1.35 to 1.67 (#940)**: after the upgrade 17 tracing tests failed. The root cause was not span semantics but that **an `SdkTracerProvider` with no SpanProcessor degrades to a noop provider** (`PropagatedSpan`, `isValid()` false). Production code always installs a `BatchSpanProcessor`, so only the 5 test fixtures were affected (they now use `TestTracerProviders.sdk()`). The `zipkin` exporter left the BOM at 1.65; this repository keeps that export path and pins the last published release `1.64.0`, with `ZipkinExporterCompatibilityTest` exercising a real `SpanData` export to guard the binary compatibility of the mix. OSV findings dropped from 4 unaccepted advisories to **0**.

#### Documentation

- **Storage examples moved to the real configuration surface (#946)**: the 6 `spring.r2dbc.*` examples in `store-config.md` (zh/en) became `spring.datasource.*` plus `spring.datasource.hikari.*`; `store.type` accepts only `jpa` / `h2` (rejected at startup by `ConfigIntegrityValidator`), so the file and memory sections are gone; the Hikari failure message quoted is now the real `Connection is not available, request timed out after 30000ms`; the H2 data file path is corrected to `./data/jairouter`.
- **A fabricated section in the configuration overview (#955)**: section 6 of `configuration/index.md` was entirely invented (`store.type: file`, `auto-backup`, `backup-interval` match nothing in the code). It now describes the real configuration surface and states that there is no automatic backup switch.

#### Upgrade notes

1. **No API-breaking changes**: error codes, protocol shapes and endpoints are untouched.
2. **Connection pool parameters are now explicit**: `spring.datasource.hikari.*` is written out in `config-service/core.yml` (10 / 2 / 30000 / 1800000). Change pool size there instead of relying on Hikari's implicit defaults.
3. **OpenTelemetry moved to 1.67**: users of `tracing.exporter.type=zipkin` need to do nothing, the exporter is pinned to a compatible version. Code that builds its own `SdkTracerProvider` should make sure it installs a SpanProcessor.
4. **Two new CI gates**: code changes must pass `jacoco:check` (52% lines, 31% branches); frontend or backend changes must pass `e2e-smoke`. Local reproduction steps are in `development/contributing.md`.


### [3.5.9] - 2026-11-01 - Dependency security baseline, client-visible error semantics, and multi-replica startup fixes (#899-#941)

A batch of follow-ups after v3.5.8: supply-chain security, client-visible error semantics, multi-replica startup and
credentials, a frontend XSS fix, and a set of guard tests. **No API breaking changes**, but five behavior changes are
listed under "Upgrade notes" below.

#### Dependencies and supply chain

- **Runtime dependencies moved to the security fix line (#931)**: Spring Boot 3.5.5 → 3.5.16, plus pins the BOM still
  lagged on: netty 4.1.139, jackson 2.21.7, postgresql 42.7.14, log4j2 2.26.1, commons-lang3 3.19.0. Querying
  `mvn dependency:list` against OSV dropped **27 artifacts / 102 advisories (4 CRITICAL) to 3 artifacts / 4 advisories**,
  with zero unaccepted risk.
- **A dependency gate now exists (#931 / #941)**: `scripts/audit/osv-scan.py` + `osv-baseline.json` +
  `.github/workflows/dependency-scan.yml`, running weekly and on any `pom.xml` / `package*.json` change. The same
  workflow adds a frontend `npm audit --omit=dev --audit-level=high` step that only fails on production dependencies;
  development-chain advisories are recorded but do not fail the build. A CycloneDX SBOM is produced as a release artifact.
- **Three frontend transitive dependencies closed out (#96 / #98)**: `follow-redirects` 1.16.1 → 1.16.2 (high, via
  axios), `minimatch` 10.2.5 → 11.0.3 and `glob` 13.0.6 → 14.0.3 (moderate). `npm audit` went from 21 findings to 0;
  lint, build, and 221 unit tests pass.

#### Client-visible error semantics

- **Daily quota exhaustion returns 429 instead of 401 (#926)**: 401 means "the credential is unusable", and OpenAI /
  Anthropic clients do not retry it — they mark the key invalid. A daily quota only resets the next day.
  `DAILY_QUOTA_EXCEEDED` and `TOKEN_QUOTA_EXCEEDED` now both map to 429.
- **Upstream timeouts map to 504 and connection failures to 502 (#924)**: both previously fell into the generic 500 and
  leaked the raw Netty text. They are now distinguished by the cause chain, `extractHttpStatus` follows suit, and
  metrics no longer record a 504 as a 500.
- **An instance baseUrl rejected by the SSRF guard returns 400 (#928)**: the write-side check threw a JDK
  `SecurityException` while the global handler only recognizes the repository's own exception type, so an administrator
  aiming at a forbidden address saw "500 system error". A new `INVALID_BASE_URL` (400) normalizes the JDK exception.
- **The `path` field of security error bodies is the real request path again (#930)**: `getCurrentPath()` always
  returned the placeholder `/api/security`, unrelated to the request. It now reads the actual path from
  `ServerWebExchange`, or `null` when there is no exchange — no invented values.

#### Multi-replica and credentials

- **Enabling cluster event broadcasting failed startup (#918)**: `RedisClusterEventBus` has two public constructors and
  neither was annotated `@Autowired`, so Spring fell back to a no-arg constructor that does not exist; with
  `jairouter.cluster.events.enabled=true` startup died with `No default constructor found`. The two-argument
  constructor is now annotated, and a context test covers both "Redis available" and "degraded without Redis".
- **Replicas that do not share `JWT_SECRET` now warn (#919)**: the default is `${JWT_SECRET:${random.uuid}}`, so
  without the environment variable each replica signs with its own key and roughly `(n-1)/n` of requests intermittently
  get 401. The multi-replica self-check emits a WARN stating that tokens cannot be verified across replicas; health
  status is unchanged.
- **The multi-replica contract is documented (#920)**: `multi-replica.md` (zh/en) gains an "all replicas must share one
  `JWT_SECRET`" precondition, plus measured numbers — a newly created key becomes visible across replicas in about
  28.5 seconds, revocation convergence is bounded by the refresh interval but one case took over 80 seconds, and a key's
  `rateLimitPerMinute` is a per-replica local token bucket regardless of `ratelimit.distributed.enabled`.

#### Security

- **Monitor WebSocket control messages are now administrator-only (#916)**: both WS endpoints push events and accept
  `pause` / `resume` / `updateConfig`, but the security rule was only `authenticated()`, while the REST side requires
  `MONITORING_ROUTING_READ` / `LB_CONFIG_WRITE`. A key holding only `ROLE_CHAT` got 403 over REST yet could pause
  monitoring over WS. Control messages are now checked for `ROLE_ADMIN` at the entry point; others are logged as a
  warning and ignored.
- **The console sanitizes model output before rendering (#899)**: Playground assistant messages were rendered by
  `marked` and injected with `v-html`, and `marked` has shipped no `sanitize` since v5 — so HTML produced by a model ran
  with administrator privileges. `useMarkdown` now routes everything through `DOMPurify`.

#### Observability and logging

- **The default profile logs at INFO, and stdout is written once (#932)**: the default inherited DEBUG from root and
  printed each line twice through two appenders; at 3 rps that produced 2.9 GB in 6.5 hours. The default is now INFO
  with a single stdout writer; enable DEBUG explicitly when needed.

#### Guards and tooling

- **One-command release script plus a seven-place version guard (#914)**: `scripts/release/release.py`
  (`check` / `bump` / `tag`, dry-run by default) and `ReleaseVersionConsistencyTest`; the release checklist is corrected
  from four places to seven.
- **The key sets of three external error surfaces are pinned key by key (#912)**: a new
  `ErrorBodyContractSnapshotTest` asserts the top-level keys for nine status codes on the OpenAI surface, that the
  Anthropic surface never carries `code`, and that the console surface is not taken over by the `/v1` shape.
- **The config-binding scan is now a hard assertion instead of an audit mode (#911)**: the unbound-key set must equal
  the registry and the orphan-key set must be empty; it also fixes the constant-resolution false positive that reported
  `redis-reachability` / `redis-timeout-ms` as orphans.
- **A parity guard for the two migration sets (#908)**: `MigrationScriptParityTest` asserts that the H2 and PostgreSQL
  version sets and descriptions match exactly and that no version repeats within a dialect, with an anti-vacuity check.
- **Known-flaky external hosts are registered (#934)**: `regexr.com` is treated as a site-side flake so document-only
  changes are not repeatedly failed by it.
- **The release script no longer leaves a stale date on `latest_release` (#942)**: `bump` used to replace only
  up to the opening parenthesis, leaving the previous date behind, and `check` only read the version so it never
  noticed; the line is now replaced whole and `check` matches the full line (version + date + end of line).

#### Documentation

- **One Kubernetes Secret convention (#939)**: the old examples used `jairouter-secret` (singular) with
  `api-key` / `jwt-secret` / `database-password` keys, incompatible with the manifests' `jairouter-secrets` +
  `envFrom.secretRef`, so copying them produced `CreateContainerConfigError`. Everything now uses `jairouter-secrets`
  with environment-variable key names (`JWT_SECRET` / `INITIAL_ADMIN_PASSWORD` / `REDIS_PASSWORD`), and the examples no
  longer mention the non-existent `PROD_*_API_KEY` or the removed `api-key.keys` shape.

#### Upgrade notes (behavior changes)

1. **Quota exhaustion changed status codes**: `DAILY_QUOTA_EXCEEDED` / `TOKEN_QUOTA_EXCEEDED` now return 429 instead of
   401. Clients that treat 401 as "key invalid" must be updated.
2. **Upstream failures changed status codes**: timeouts are now 504 and connection failures 502 (both were 500).
3. **The default log level is INFO**: the default profile no longer emits DEBUG; set `logging.level.*` explicitly when
   troubleshooting.
4. **The dependency gate can fail a PR**: the new OSV / `npm audit` steps fail on `high` and above. Items that
   cannot be fixed go into `scripts/audit/osv-baseline.json` with a reason.
5. **WebSocket control messages are administrator-only**: `pause` / `resume` / `updateConfig` from a low-privilege
   principal are ignored and logged as a warning.

### [3.5.8] - 2026-10-31 - Two P0s in the observability path, plus nineteen correctness and honesty fixes (#848-#897)

The second audit pass: the observability path first, then every remaining surface. **No API breaking changes**,
but six behavior changes are listed under "Upgrade notes" below.

#### Blocking (P0, both in the observability path)

- **The async metrics processor fed its own output back into its queue (#848)**: `AsyncMetricsProcessor` injected a `@Lazy MetricsCollector`, which resolved to the `@Primary` async collector itself, so every processed event enqueued another one. Measured: 1.67 million self-produced events in 71 seconds, the `metrics-processor` thread burning ~75% of a core, and not a single `jairouter_requests_total` in `/actuator/prometheus` — business metrics were drowned by its own noise. The processor now injects the synchronous collector and has a fuse that keeps processor-thread work synchronous.
- **Disabling tracing failed startup (#849)**: beans such as `TracingService` required a `Tracer`, which is only provided under `@ConditionalOnProperty(tracing.enabled=true)`, so the `enabled: false` shown in the docs exited with `APPLICATION FAILED TO START`. A no-op `Tracer` is now supplied when tracing is off, and `TracingHealthIndicator` reports UP instead of DOWN for a disabled optional component (the Docker HEALTHCHECK uses the aggregate endpoint, so DOWN caused restart loops).

#### Request-path correctness

- **The fallback cache recomputed its write key from a cleared ThreadLocal (#850)**: the read key was built during assembly while the write key was rebuilt when the response arrived, after `AffinityContextHolder` had been cleared, so writes were keyed `anonymous` and `strategy: cache` never hit. Writes now reuse the assembly-time key.
- **Health decisions had no hysteresis (#855)**: one bad round marked a whole service 503. An instance is now removed only after `failure-threshold` (default 2) consecutive failures.
- **Generic 500s echoed the exception message (#856)**: `"系统异常: " + ex.getMessage()` leaked details such as `jdbc:...password=…` to clients. The body is now the fixed text 「系统异常，请稍后重试」 while the original goes to the log.
- **Hourly audit statistics bypassed the transaction proxy (#857)**: `this::flushHourlyStatsToDatabase` no longer goes through the Spring proxy, so `@Transactional` did not apply, `merge` threw `TransactionRequiredException`, and the exception was swallowed — statistics never reached the database. The call now goes through an `ObjectProvider` proxy.
- **Uploads had no size limit (#862)**: audio and image uploads were read fully into the heap before being forwarded (`spring.codec.multipart.max-in-memory-size` does not cover `FilePart.content()`); an 80 MiB upload was accepted end to end. The default limit is now 25 MiB (`jairouter.multipart.max-file-size-bytes`), and oversized uploads answer 413 after releasing the buffered `DataBuffer`s.
- **The health SSE stream created one timer per connection (#866)**: N console tabs meant 2N full-table scans every 5 seconds. One shared snapshot is now used (`share()` with ref counting) and the timer stops when nobody listens.
- **The half-open circuit breaker let all concurrent requests through (#870)**: after `OPEN → HALF_OPEN` it returned true for everyone, so the backlog after a 60-second open period hit a just-recovered instance at once. A single probe is now admitted; the rest fall back to the timeout rule.
- **Management endpoints blocked the event loop (#854 / #864)**: seven monitor controllers and other synchronous controllers returned `ResponseEntity` while doing JPA on a Netty thread. They were first offloaded by an allow-list (#854) and then by an inverse rule: everything under `/api/**` is offloaded except `/api/v1/**` (streaming), `/api/health-status/**` (SSE) and `/actuator/metrics`.

#### Data and configuration honesty

- **The audit event-type constraint allowed only 16 values (#868)**: `AuditEventType` has 26 constants but H2's `enum(...)` and PostgreSQL's `check` allowed 16, so ten event types could never be written and the hot paths swallow the failure — the audit trail silently lost those rows. Migration `V7` rewrites the constraint on both databases.
- **The fallback cache never honoured `cache-ttl` (#872)**: `ComponentFactory` only passed `cache-size`. TTL now applies and expired entries count as misses.
- **Fallback strategies were never rebuilt on config change (#873)**: they were cached per `serviceType`. A configuration fingerprint now decides whether to rebuild.
- **First-start initialization was not atomic (#874)**: the condition was "both tables are empty", so a failure after writing `config_data` skipped `service_config` forever. Each store is now checked independently and a failed attempt rolls back its own writes.
- **`store.type` and `spring.r2dbc.*` had no consumer (#875)**: `store.type` only ever selected JPA, and `spring.r2dbc.*` had no dependency behind it. Accepted values are now `jpa` / `h2`, the R2DBC block is gone, and other values log a warning.
- **Config versions were an in-process counter with no rollback (#876)**: versions are now derived from persisted history and rollback appends the old snapshot as a new version.
- **Routing statistics and client-IP limiters were unbounded or non-atomic (#877 / #878)**: the client map is capped (10,000 default) and evicts in insertion order; Caffeine's `get(key, loader)` loads atomically so concurrent first accesses share one token bucket.
- **Weak-secret detection did not say what matched (#879)**: a long passphrase that happens to contain `abcdef` was judged VERY_WEAK and refused startup. A fragment now has to dominate (15% or more) and the message names it with its share.
- **An ephemeral encryption key was used silently (#880)**: without `jairouter.security.encryption.key` the service generated a throwaway key, so backups written in that process could not be decrypted after a restart. Startup now warns, logs only a key fingerprint, and decryption failures name the configuration key to set.
- **A zero-capacity fallback cache had no limit and arbitrary eviction (#890)**: `cache-size <= 0` now disables caching and eviction follows insertion order.
- **Streaming responses were cached as fallback entries (#892)**: a `Flux` body was held as an ordinary response, and replaying it subscribed a second time, producing an empty stream. The write side now rejects `Publisher` bodies and the read side treats historical entries as misses.

#### Repository and dependency hygiene

- **`SECURITY.md` added (#894)**: reporting channel (private vulnerability reporting), supported versions, scope, the two accepted CodeQL findings, and a hardening checklist; both READMEs link to it.
- **`HttpRequestProcessor` removed (#896)**: a 170-line third "send layer" whose `getHttpRequestProcessor()` had zero callers.
- **Dependency bumps (#799 / #800)**: `vue-i18n`, `@intlify/shared` and `@intlify/core-base` to 11.4.16.

#### Upgrade notes

1. Health checks need `failure-threshold` consecutive failures (default 2) before marking an instance down; set it to 1 for the previous behavior.
2. Uploads above `jairouter.multipart.max-file-size-bytes` (25 MiB default) answer 413 instead of being read into the heap.
3. Flyway migration `V7__audit_event_type_values.sql` rewrites the `security_audit.event_type` constraint on H2 and PostgreSQL; compare with any manual change you made to that constraint.
4. `store.type` accepts only `jpa` / `h2`; `redis` / `memory` now fail at startup and `spring.r2dbc.*` is gone.
5. `fallback.cache-size <= 0` now disables caching, and the cache honours `cache-ttl` (300000 ms default).
6. Generic 500 responses are the fixed text 「系统异常，请稍后重试」 and no longer contain the exception message.

### [3.5.7] - 2026-10-31 - Five blocking P0s closed, plus four capability gaps (#801-#846)

A batch of fixes that followed an audit of the core request path: the five P0 defects that could block real usage are fixed, along with 16 P1-P3 items. **No API breaking changes**, but four items affect existing deployments — health-check mode, default upstream, JWT header name and the new key format (see "Upgrade notes").

#### The five blocking defects (P0)

- **API-key authentication was off under the default profile (#801)**: `security-base.yml` was imported after `config/auth/api-key.yml` and pinned `api-key.enabled: false`, so running without a profile rejected every API key with 401. The security base template no longer declares any `api-key.*` key, and a guard test keeps it that way.
- **The admin password printed at startup did not work after a restart (#802)**: the password only matches while the account row is first created, yet every start printed the current environment/random value. It is now printed only on the start that actually creates the account; later starts say so explicitly.
- **`--spring.profiles.active=legacy` could not start (#803)**: the profile file set `spring.profiles.active` on itself and blanked `jwt.secret`. Both are gone; the legacy profile starts normally.
- **Default services pointed at an internal example address (#804)**: all nine instances used `http://172.16.30.6:9090`, which together with the health gate produced 503 on every endpoint. They now use `${MODEL_UPSTREAM_BASE_URL:http://localhost:11434}`.
- **JWT header name contained an underscore (#805 / #846)**: nginx drops such headers by default (`underscores_in_headers off`), so login succeeded and every later call returned 401. The default is now `X-Jairouter-Token`, with the old name kept as a fallback (including the Java field default).

#### Core path correctness

- **Oversized responses pass through instead of being skipped or failing (#822)**: responses above the sanitization buffer are streamed through unchanged; chunked responses no longer end in 500.
- **Cross-origin preflight is accepted when configured (#818)**: new `jairouter.security.cors.allowed-origins`; CORS stays off by default.
- **Fallback cache is keyed per request (#823)**: `FallbackStrategy` now takes a `FallbackRequestKey` (service + model + caller + request hash); 2xx responses are cached, hits replay with `X-Fallback: cache` and are counted. Responses are never shared across callers.
- **Runtime configuration is replaced as a snapshot with rollback (#819)**: instance/adapter updates copy-modify-publish; a failed refresh rolls back all three references; derived components (load balancers, rate limiters) no longer fail silently.
- **Media services no longer retry after the request was sent (#827)**: `tts` / `stt` / `imgGen` / `imgEdit` retry only when the connection was never established.
- **staging/prod validate shared-state reachability at startup (#825)**: enabling a Redis-backed switch without Redis now fails fast with an actionable message (`OFF`/`WARN`/`FAIL`, staging/prod only).
- **JWT secret length is no longer enforced by Bean Validation (#821)**: the constraint failed before the startup gate, making `JAIRouter_SKIP_AUTH_WARNING=true` useless; strength checks stay in `SecurityConfigurationValidator` and `StartupSecretKeyChecker`.
- **API-key usage statistics write one record instead of the whole table (#811)**, and **YAML-provided keys normalize legacy permissions (#813)**.
- **The fallback strategy is evaluated once (#816)**.

#### Capability and observability gaps

- **`/v1` gained native audio and image endpoints (#835)**: `POST /v1/audio/speech`, `/v1/audio/transcriptions`, `/v1/images/generations`, `/v1/images/edits`; unmapped media paths still answer 501 with a `/api/v1/...` pointer (#830).
- **Keys embed their keyId (#826)**: new keys look like `sk-<keyId>.<secret>`, turning the per-request full-cache scan into a single indexed lookup; legacy keys keep working.
- **Health checks default to HTTP (#833)**: `mode: http` with `/v1/models`; 2xx/3xx/404/405 count as healthy, 5xx/timeouts/refused as unhealthy.
- **Shared service-level rate-limit buckets are announced (#824)**, and **auth exclusions match on a path boundary (#834)** so `/health` no longer makes `/healthz` anonymous.
- **Documentation header examples were unified (#820)**: 143 `Authorization: Bearer` examples became `X-API-Key` / `X-Jairouter-Token`; the 8 that genuinely describe downstream credentials were kept.

#### Upgrade notes

1. **Health checks default to HTTP**: the gateway now sends `GET <base-url>/v1/models`; a 5xx from upstream marks the instance unhealthy. Set `jairouter.health-check.mode: tcp` to keep the old behavior.
2. **JWT header name is `X-Jairouter-Token`**: the old name still works as a fallback, but migrate clients.
3. **Default upstream is `http://localhost:11434`**: set `MODEL_UPSTREAM_BASE_URL` for real deployments.
4. **New key format `sk-<keyId>.<secret>`**: treat keys as opaque strings; legacy keys keep working.
5. **staging/prod validate shared-state Redis reachability**: set `jairouter.cluster.shared-state-check.redis-reachability: OFF` if the check does not apply.

### [3.5.6] - 2026-10-30 - Bug fixes (the 14 issues left open when the v3.5.5 audit closed: #776-#789)

A follow-up patch to `v3.5.5`: every one of the 14 issues still open when the audit closed is now fixed — accounts and permissions, configuration writes that did not reach the runtime, the entry protocol surface, a console field that was never echoed back, configuration and test honesty, and three defects that needed a behavior decision before any code could change. **No API breaking changes**, but three behavior changes and one schema migration are worth reading before upgrading (see "Upgrade notes").

#### Accounts and permissions (#789 / #777)

- **JWT accounts resolve from the database (#789, P1)**: authentication looked at the `auth/jwt.yml` accounts first and, on a hit, never consulted the database — so an account deleted or disabled in the console could still sign in through its YAML twin (and a delete was undone at the next start by the seeding step). A database row is now authoritative whenever it exists: disabled means rejected, deleted means gone. The YAML accounts are reduced to first-start seed data (written only while the table is empty), and the file says so in a comment.
- **Console account deletion is a soft delete (#789)**: a hard delete let the seeding step resurrect the YAML twin after a restart — "deleted, then back again". Deletion now sets a `deleted` flag (migration `V6__jwt_account_soft_delete.sql`, one for H2 and one for PostgreSQL); listing and login both filter on it, and re-creating a deleted username revives the row instead of inserting a duplicate.
- **The API key view echoes the IP allowlist (#777, P3)**: `ApiKeyVO` gains a read-only `allowedIpAddresses` list (empty when there is no allowlist) and the console edit dialog seeds it — saving the dialog used to wipe the allowlist.

#### Console writes that reach the runtime (#776 / #778)

- **Service configuration writes refresh the runtime registry (#776, P2)**: saving, deleting or updating a service configuration persisted it and refreshed a local cache, but the per-service instance set cached by the router was untouched — the console reported success while routing kept the old instances until a restart. All six write paths now call `ModelServiceRegistry.refreshServiceConfig(serviceType)`; validation failures do not refresh.
- **Adapter load failures are no longer silent (#778, P2)**: a definition that failed to load was caught, logged, and then simply missing. Failures are now recorded in the registry (`loadFailures`) and surfaced by a new `/actuator/health` indicator `adapterLoad` (`jairouter.router.adapter.health.enabled` defaults to on; `fail-health` defaults to false, so it reports without turning the container unhealthy and dropping the replica out of rotation because of one bad definition).

#### Entry protocol surface (#779 / #781)

- **Empty bodies on `/v1/messages` answer 400 (#779, P2)**: an empty body used to end as an NPE-driven 500. It now behaves like `/v1/chat/completions` and returns 400.
- **413 on `/v1/messages` uses the Anthropic error type (#781, P3)**: an oversized body used to answer `invalid_request_error`, which Anthropic clients read as "your parameters are wrong". 413 now maps to `request_too_large` on the Anthropic surface; the OpenAI-native surface keeps `invalid_request_error`.

#### Configuration and test honesty (#787 / #788 / #783 / #784)

- **Three unreachable management endpoint switches removed (#787, P3)**: `jwt-tokens`, `jwt-blacklist` and `jwt-persistence-health` had no `@Endpoint` implementation anywhere in the repository — enabling them exposed nothing. Removed from three yml files.
- **Dead persistence property classes removed (#788, P3)**: the two `@ConfigurationProperties` classes and the two `@Bean` methods in `JwtPersistenceConfiguration` had no readers; the file is gone. The `jairouter.security.jwt.persistence.*` key tree itself is still live (several `@ConditionalOnProperty` consumers) and was left untouched.
- **`FILTER-012` now checks the contract it names (#783, P3)**: the test called "large body skips the cache" sent 15 bytes and asserted nothing about caching. It is renamed and now asserts that a small body is cached, re-wrapped, and read back byte-for-byte identically downstream (real oversize coverage lives in `CachedBodyWebFilterPayloadLimitTest`).
- **A comment pointing at a non-existent class (#784, P3)**: it now points at `AdapterConfigRequestBodyEndToEndTest`, which really does start Netty with the real controller and the central exception handler for the 400 path.

#### Behavior decisions (#780 / #782 / #785)

- **The reset backup message tells the truth (#780, P3)**: the backup is a single overwritten slot and there is no restore endpoint, yet the response said "backed up to key xxx". It now states that there is no one-click restore, that restoring requires manual work in the configuration store, and that each reset overwrites the previous backup.
- **Adapters with no service capability are rejected before being written (#782, P2)**: a definition whose `capabilities` were all false (or absent) used to persist and register, while no service type would ever route to it. It is now validated up front and answered with 400.
- **Security notification error bodies carry the same request id (#785, P3)**: the response header and the structured log used `resolveRequestId(exchange)` while the error body's `requestId` stayed null. The same value is now written into `requestId` / `request_id`, so the three can be correlated.

#### Upgrade notes

- **JWT account precedence changed**: `accounts` in `auth/jwt.yml` is now first-start seed data only. When a row with the same username already exists, editing the yml **does not** change that account's password, roles or enabled state — use the console instead.
- **Schema migration**: `V6__jwt_account_soft_delete.sql` adds a `deleted` column (default false) to `jwt_accounts`. Flyway runs it at startup.
- **Console deletion is a soft delete**: the row stays in the table with `deleted=true`; it disappears from the list and from login checks. Delete the row in the database if you need a hard delete.
- **Adapters with no service capability are rejected**: a script or template that submits all-false `capabilities` now gets 400; enable at least one of chat / embedding / rerank / tts / stt / imgGen / imgEdit (`streaming` alone does not count).
- **The 413 error type on `/v1/messages` changed** from `invalid_request_error` to `request_too_large`; clients that branch on `error.type` should accept the new value.

### [3.5.5] - 2026-10-29 - Bug fixes (eight-stage request-lifecycle audit: entry protocol / authentication / routing / outbound / response / accounting / console writes / failure semantics)

This release lands one audit that followed a single request from the moment it arrives to the moment the response leaves, split into eight stages. Every finding that affects whether a call succeeds or whether the response is correct has been fixed; the rest stay tracked as issues.

#### Entry protocol and error semantics (#681 / #682 / #683 / #685 / #686 / #717)

- **Oversized request bodies terminate with 413 (#681, P1)**: previously the body was consumed and dropped, and the client received a "successful" empty response. Now the gateway answers `413 PAYLOAD_TOO_LARGE`.
- **Missing chat-completions body returns 400 (#683, P1)**: an empty body used to NPE into a 500; it now returns 400 with "Request body is required".
- **Authentication failures carry `Content-Type` (#686, P2)**: the 401 body was JSON without the header, so some clients failed to parse it.
- **Downstream connection failures and timeouts return 502 / 504 (#682, P1)**: previously both became 500 with the upstream address and the raw "Connection refused" text echoed to the caller. They now return fixed messages without internal details.
- **Non-streaming paths read the downstream error body (#717, P1)**: upstream 4xx/5xx bodies were discarded. The gateway now parses `error.message` / `error.code` / `Retry-After`, keeps the upstream status code and surfaces the upstream semantics.
- **Anthropic error types follow the status code (#685, P2)**: 502 responses no longer claim `invalid_request_error`; 4xx maps to `invalid_request_error`, 5xx to `api_error`, and downstream bodies are translated.

#### Authentication and authorization (#693 / #694 / #695 / #696 / #697 / #698 / #704 / #705 / #706)

- **API Key IP allowlists actually work (#693, P1)**: the authentication chain never passed the client IP, so `ipAllowlist.contains(null)` was always false - **any key with an allowlist was rejected with 401**. The real client IP is now matched against CIDR ranges, and `unknown` fails closed.
- **Refresh checks the blacklist (#694, P1)**: `/refresh` skipped the blacklist, so a revoked-but-unexpired token could be exchanged for a new one; the same change stops copying the old `jti`, which previously made a freshly issued token already blacklisted.
- **Credentials no longer land in logs or spans (#695, P2)**: query strings are redacted everywhere except the WebSocket handshake path, which genuinely needs them.
- **Self-service revocation is bound to the token owner (#696, P2)**: the check compared the `userId` in the request body instead of the token's real owner.
- **Login failures are counted per user and IP (#697, P2)**: the login endpoint had no throttling and the only producer of `BRUTE_FORCE_ATTEMPT` audit events was a test endpoint. Failures now lock the account and emit real audit events.
- **Call-history ingestion verifies ownership (#698, P2)**: `/api/call-history/record` accepted any `apiKeyId`; writes are now checked against the calling principal.
- **Deleted or disabled accounts invalidate issued tokens (#704, P1)**: tokens stayed usable until expiry; both actions now blacklist the account's active tokens.
- **Resetting an API Key keeps its settings (#705, P1)**: reset used to delete and recreate with only six fields, dropping IP allowlists, quotas and rate limits. It now reads the old settings and replaces atomically.
- **Configuration reset requires explicit confirmation (#706, P1)**: the irreversible reset needed no confirmation and reported success even when it failed. It now requires confirmation, backs up first, and reports failures truthfully.

#### Routing and load balancing (#687 / #688 / #689 / #690 / #691 / #692)

- **Consistent-hash rings are immutable after construction (#687, P1)**: the ring was a class-level `TreeMap` mutated on every request, so concurrent selections could observe a half-updated structure. Rings are now cached immutable snapshots built with `computeIfAbsent` (bounded at 128).
- **In-flight call accounting lands on the same balancer (#688, P1)**: increments went to the pool/sticky balancer while decrements went to the service-type default, so least-connections counters only grew. Both ends now use the same instance.
- **Affinity context is cleared in one place (#689, P1)**: three early returns skipped cleanup, and `boundedElastic` thread reuse leaked the previous request's `apiKeyId` into the next one. Cleanup now happens in a single `try/finally`, and `set(null)` clears stale values.
- **Sticky wrappers are reused per delegate (#690, P2)**: a new wrapper per selection meant its ring snapshot never hit. Wrappers are now cached per delegate.
- **Virtual-node keys fall back to the instance identifier (#691, P2)**: with no `instanceId`, keys degenerated to `null#i` and instances overwrote each other. Keys now fall back through `instanceId -> baseUrl -> name`.
- **ip-hash rings are cached per candidate set (#692, P3)**: rings were rebuilt per request and each node created a fresh `MessageDigest`; both are now cached or reused per thread.

#### Outbound (#699 / #700 / #701 / #702 / #703)

- **WebClient cache keys use a stable variant name (#699, P1)**: keys embedded a `Consumer` identity hash, so the tracing path missed every time and the cache grew unbounded. Keys are now `URL + variant`, with a size cap.
- **Outbound response size limit is configurable (#700, P1)**: without `ExchangeStrategies` the default 256KB applied, so long responses, inline images and TTS audio failed with 500 (and the upstream call was still billed). The limit now defaults to 10MB, is configurable, and oversize bodies map to 502.
- **Streaming uses its own transport timeout (#701, P1)**: `responseTimeout` bounds the gap between network reads, so 60 seconds of SSE silence was killed by the transport while the five-minute application watchdog never fired. Streaming variants now allow 10 minutes by default.
- **The adapter test endpoint regains connect-time SSRF protection (#702, P2)**: it built its own `WebClient` behind a resolve-once check, so DNS rebinding could bypass it. It now goes through the shared pool and the connect-time resolver.
- **URL normalization keeps the query string (#703, P3)**: upstream base URLs carrying `?api-version=` were truncated to a bare path. The query is preserved; fragments are still dropped but now logged.

#### Accounting and quotas (#710 / #711 / #712 / #713 / #714 / #715 / #716 / #719)

- **Interrupted streams are accounted (#710, P1)**: a client disconnect recorded no usage and rolled the whole reservation back, so "read a few chunks and hang up" could repeatedly bypass the daily token quota. Consumption is now settled and the failed call recorded.
- **Today's request count is no longer double-incremented (#711, P2)**: one authentication incremented it twice, doubling daily quota and overview reads.
- **Non-streaming responses without `usage` are estimated (#712, P2)**: nothing was recorded, leaving quotas at the estimate. Usage is now estimated from the request and response text, matching the streaming heuristic.
- **TokenUsage records carry the API key id (#713, P1)**: the field was never set, so per-key token statistics were always empty.
- **Success-rate denominator uses the same window (#714, P2)**: an all-time total mixed with a range numerator diluted the rate.
- **Usage statistics are concurrency-safe (#715, P2)**: a plain `HashMap` with whole-store saves lost updates and amplified writes; the store now uses concurrent maps and persists only the updated key.
- **Stream outcomes are recorded at the stream terminal (#716, P1)**: a streaming response counted as a success as soon as it was constructed, so failures looked like 200s and circuit breakers never acted.
- **Quota settlements happen once, for the final outcome (#719, P2)**: the first failed attempt consumed the settlement CAS, so a later successful retry could no longer settle; settlement is now deferred until retries are exhausted, while cancellation still settles immediately.

#### Response side and cache (#684 / #720 / #721 / #722 / #723 / #724 / #725)

- **SSE sanitization decodes on UTF-8 character boundaries (#684, P2)**: multi-byte characters split across chunks turned into U+FFFD, garbling Chinese text and emoji.
- **`stream_options.include_usage` is supported (#720, P1)**: the parameter was silently dropped, so clients never received a usage frame. A `usage` frame is now emitted before `[DONE]` when requested.
- **Truncated streams are not cached (#721, P1)**: when the upstream ended abnormally, the partial response was cached for an hour. Only streams carrying a terminator (`[DONE]`, `finish_reason`, `message_stop`) are cached now.
- **Two output-affecting parameters join the cache key (#722, P2)**: `include_stop_str_in_output` and `ignore_eos` were missing, so requests differing in them collided.
- **Absent temperature no longer means deterministic (#723, P2)**: `temperature == null` means "use the upstream default", not determinism; such requests were cached and replayed for an hour.
- **Responses carry `X-Request-Id` (#724, P3)**: `extractRequestId` had no caller, leaving clients without a traceable request identifier.
- **Body-parse failures log a digest, not the body (#725, P3)**: user content and upstream details no longer reach the error log.

#### Retry and failure semantics (#718)

- **Client errors are not retried (#718, P1)**: the non-retryable list only recognized Spring's blocking exceptions and the gateway's own `DownstreamServiceException` was explicitly retryable, so an upstream 400/422 was replayed three times. The policy now also honours `Retry-After` when the exception carries it.

#### Configuration and operations (#674 / #676 / #677 / #678 / #679)

- **Credential environment variables use single names (#674, P2)**: `DEV_JWT_SECRET` / `STAGING_JWT_SECRET` / `PROD_JWT_SECRET` / `ADMIN_PASSWORD` were read by different consumers than the ones configuration binding uses - at worst the startup gate validated a strong key while binding used a weak one. Only `JWT_SECRET` and `INITIAL_ADMIN_PASSWORD` are honoured now; the old names only warn.
- **JWT persistence configuration has one definition (#676, P2)**: the same tree existed in two YAML files and the later import won, so editing `config/auth/jwt.yml` had no effect. It now lives only in `config/security/persistence-base.yml`.
- **JWT knobs exported by the image take effect (#677, P3)**: `JWT_ALGORITHM` and `JWT_EXPIRATION_MINUTES` had no binding; three never-read variables were removed.
- **Blacklist storage checks only probe Redis when Redis is used (#678, P3)**: default deployments warned on every start that the blacklist store was unreachable and revocations would not be blocked, while the blacklist actually used local storage.
- **New environment variable reference (#679)**: no page listed the complete set before; the same batch fixed two non-existent variables and a non-existent CLI flag in the configuration pages.

#### Console and configuration writes (#707 / #708 / #709)

- **Service-type writes refresh the local cache immediately (#707, P2)**: writes persisted and broadcast, but the local `ModelServiceRegistry` cache never invalidated, so that replica needed a restart (on multiple replicas some picked up the change and some did not). The cache is now rebuilt per service key, reloading load balancers and rate limits, and removed services are dropped.
- **YAML-defined rules and pools no longer report a delete that did not happen (#708, P2)**: `remove` returned `void` and used `removeIf` silently, so entries that could not be deleted kept routing while the API answered 200. `remove` now reports whether it deleted anything, YAML-defined read-only entries and missing persisted entries return 409 with a reason, and successful deletes still return 200 with `yamlRuleActive` / `yamlPoolActive` flags warning that the YAML entry reappears once the same-id override is removed.
- **Adapter creation validates before persisting (#709, P2)**: an explicit `null` inside `capabilities` NPE'd during construction, and `type=extend` without a parent was wrapped into 500 - after the definition had already been persisted, so retries always hit 409. Value- and field-level validation now run before construction, return 400 naming the field, and the order is validate -> construct -> persist -> publish. **Behavior tightening**: omitting `auth` / `capabilities` now returns 400 instead of 201 (the console wizard always sends them; direct API clients will notice).

#### Upgrade notes

- **Gateway endpoints still use the `X-Jairouter-Token` header** (`Authorization` is reserved for downstream services) - unchanged from 3.5.4.
- **`jwt.persistence.enabled` semantics are now documented**: it controls the lifecycle service, expiration scheduler, health probe and two configuration properties, and does **not** control whether tokens are persisted.
- **Configuration reset now requires explicit confirmation**; scripted callers must pass it or receive a parameter error.
- **Streaming transport timeout and the idle watchdog remain two settings**: `jairouter.webclient.streaming-response-timeout-seconds` (default 600) and `jairouter.streaming.idle-timeout` (default 5 minutes); whichever comes first applies.


### [3.5.4] - 2026-10-27 - Bug-fix release (routing and circuit accounting / health checks / default credentials and startup profile)

#### Routing and circuit-breaker accounting (#647 / #648 / #649 / #653 / #654 / #655)

- **4xx responses no longer count as instance failures (#647, P1)**: upstream 400/401/404/429 used to be recorded exactly like 5xx, so a client sending malformed requests could trip a healthy instance's circuit breaker. Call outcomes are now three-way (`SUCCESS` / `CLIENT_ERROR` / `INSTANCE_FAILURE`): 4xx (including upstream 429) only settles the in-flight counter, while 5xx, timeouts and connection failures still count. `ModelServiceRegistry.recordCallComplete` now honors its `success` argument (it previously recorded success unconditionally).
- **Instance-level rate limiting no longer gives up after three candidates (#654, P1)**: the attempt cap in `selectWithRateLimit` moved from `min(size, 3)` to the whole candidate list, so a few rate-limited instances no longer produce a bogus 503 "All instances rate limited" while idle instances remain.
- **The random load balancer no longer carries its own circuit breakers (#648, P2)**: its private `Map<String, CircuitBreaker>` and hard-coded 5-failure / 60 s / 2-half-open thresholds are gone; availability is decided by `CircuitBreakerManager` upstream ⇒ per-instance `circuit-breaker.enabled=false` is now honored. Empty candidate lists raise `IllegalArgumentException`, and `SecureRandom.getInstanceStrong()` is no longer called per request.
- **Load balancers are cached per strategy name (#649, P2)**: under pool routing, round-robin used to build a fresh balancer per request ⇒ it always picked the first instance. Balancers are now cached with `computeIfAbsent` so counters accumulate across requests.
- **Adaptive thresholds are actually applied (#653, P2)**: `AdaptiveThresholdManager.updateCircuitBreakerThreshold` previously only logged the new threshold, and every adaptive cycle reset the instance's breaker state. Thresholds now land in `CircuitBreakerManager.updateFailureThreshold(...)` (per-instance override table), and an unchanged threshold leaves existing state alone.
- **Failed requests release their in-flight count (#655, P2)**: least-connections `recordCallFailure` only ever incremented ⇒ the counter drifted upwards and pushed the instance to the back of the queue forever; failures now release too and clamp at 0. `LoadBalancerManager` uses `ConcurrentHashMap` + `computeIfAbsent`, the round-robin index uses `Math.floorMod`, and `isInstanceHealthy` reuses `InstanceKeys.healthKey`.

#### Health checks (#650 / #651 / #652)

- **One instance no longer drags the others down (#650)**: an invalid or missing `base-url` is reported as unhealthy with a reason, and a single instance's exception no longer aborts the batch for its siblings.
- **Probe settings are configurable (#651)**: new `jairouter.health-check.*` (probe mode / interval / timeout / concurrency); the batch runs off the default single-threaded scheduler, a still-running round is skipped, and the interval is measured from the previous round's end. The never-bound `model.load-balance.health-check.*` keys in the docs are corrected.
- **State persistence matches replicas (#652)**: without `instance-id`, health state is matched by `base-url`, and unchanged state is not written back.

#### Default credentials and the startup profile (#663 / #664 / #666)

- **The built-in test API key left the base configuration (#663, P1)**: `config/auth/api-key.yml` no longer ships `sk-test-api-key-12345678`; it now lives in `application-dev.yml`. The key used to work under `prod` too (`/v1/**` only requires "authenticated"), i.e. everyone had a working call credential.
- **The JWT secret and admin password no longer have public fallbacks (#664, P1)**: the base configuration falls back to `${random.uuid}` instead of a known literal, printing the generated value once in the startup log; `prod` still refuses to boot. The admin-password warning text is corrected as well (it claimed a random password would be generated while none was).
- **No more implicit dev startup (#666, P1)**: `spring.profiles.active: dev` is gone from `config/common/server.yml` — it shipped with the artifact, so every startup that did not name a profile ran as dev with the public test credentials live. Not naming a profile now means `default`.

#### Logging (#669)

- **Logging is no longer lost on other profiles**: every `<root>` in `logback-spring.xml` lived inside a `<springProfile>` block, and only dev/default, test, prod and json-logs matched — the real `staging` profile fell outside, so every log destination was "not referenced" and neither application logs nor the startup failure stack appeared (measured: five logback warnings, then exit code 1). A fallback root keyed on `name="!(dev | default | test | prod | json-logs)"` (CONSOLE + ASYNC_FILE + ASYNC_ERROR) now covers every other profile.

#### Dependencies (#612 / #613)

- `frontend`: happy-dom 20.14.5 → 21.0.4 (GitHub advisory GHSA-834v-8h66-3h79) and vitest / @vitest/mocker → 5.0.5 (two advisories on the same package, both patched at 5.0.3); both Dependabot alerts are cleared.

#### Upgrade notes

- **Running without a profile no longer means dev**: `java -jar …` or `./mvnw spring-boot:run` starts with `default` — no built-in test key, no fixed password (a random one is printed in the startup log). Ask for dev explicitly with `--spring.profiles.active=dev` (or `-Dspring-boot.run.profiles=dev`); the docs follow suit.
- **The built-in test API key only exists under dev**: `sk-test-api-key-12345678` is no longer part of the shipped package. Scripts that rely on it must enable the dev profile or bring their own key.
- **Outside `prod`, a missing `JWT_SECRET` yields a fresh random secret per start** ⇒ tokens issued before a restart stop working. Set the variable explicitly for shared or multi-replica deployments.
- **`staging` requires `JWT_SECRET`** (legacy alias `STAGING_JWT_SECRET`): without it startup fails during binding (`@Size(min = 32)`). The docs gained a "required environment variables per profile" table.
- **Health-check configuration moved**: read `jairouter.health-check.*`; the old `model.load-balance.health-check.*` keys were never bound.
- **Only previously mis-accounted or mis-routed cases change**: #647 (4xx no longer counts), #654 (keep trying after rate limiting), #655 (failures release in-flight counts), #649 (pool round-robin actually rotates), #653 (adaptive thresholds take effect — they used to appear only in logs). No API contract changes.

### [3.5.3] - 2026-10-25 - Bug-fix release (main-flow audit: config precedence / image edits / health keys / outbound path / adapter checks)

#### Main-flow audit and five fixes (#634 / #635 / #636 / #637 / #638)

- **External mounted configuration now actually overrides (#634, P1)**: `spring.config.import` resolves later entries with higher precedence, but `application.yml` listed the three `/app/config` imports **first** ⇒ same-named keys in mounted files were silently overridden by classpath defaults, contradicting both the docs and the k8s ConfigMap comment. The three external imports now sit at the end of the list, and the new `ExternalConfigReporter` logs `外部配置已生效（按后导入者优先覆盖 classpath 同名键）: …` on startup (WARN when the mount directory exists but no known file was read).
- **Image edits now use multipart (#637, P2)**: `/api/v1/images/edits` declared `@RequestBody ImageEditDTO.Request`, but that DTO carries `List<FilePart>` — impossible to deserialize from JSON — while the console sent multipart ⇒ the endpoint worked for neither side. It now mirrors STT (`image` / `image[]` / `mask` + text parts), and outbound parts are read into in-memory resources before assembly (the old `MultipartBodyBuilder` fed `FilePart` straight in, which would also fail outbound).
- **Health keys no longer collapse (#636, P2)**: instances without `instance-id` shared the key `serviceType:null` in `ServiceStateManager` and `ServerChecker`, so one unhealthy instance dragged the others down. New `InstanceKeys` resolves `instance-id` → `baseUrl` → `name` → `unknown`.
- **Outbound path comes from the selected instance (#635, P2)**: `BaseAdapter` used to look the path up by model name; pool names, `auto-model` and aliases are not instance names ⇒ empty path, request sent to the upstream root; with same-named replicas it could also use another instance's path. It now prefers the selected instance's own `path` and only falls back to the lookup when absent.
- **Adapter names validated at startup (#638, P3)**: an unregistered adapter name used to surface only on the first request. New `AdapterReferenceValidator` (`ApplicationReadyEvent`) scans global / service-level / instance-level references, logs `ERROR` without blocking by default, and blocks only when `jairouter.config.validation.strict-mode=true`; request-time errors now include `registered=[…]`.

#### Single-source service definitions (#643)

- `model.services` was defined in both `config/router/services.yml` and `config/base/model-services-base.yml`; because base was imported later it silently won — the router copy was dead configuration. It is now single-sourced in `config/router/services.yml` (carrying the **currently effective** instance definitions), while base keeps only the global policies (`load-balance` / `adapter` / `rate-limit` / `circuit-breaker` / `fallback`).
- New `ServiceDefinitionSingleSourceTest` guards both directions: exactly one definition of `model.services` (with an anti-vacuous scan assertion), and unchanged default instance values after the move.

#### Upgrade notes

- **#634 changes behavior**: same-named keys that were written under `/app/config` but never took effect will now apply. Review your mounted files before upgrading; the startup log line above confirms the mount was read. Keys absent from the mount still come from classpath (no tree replacement).
- **#637 is a contract change**: `/api/v1/images/edits` accepts `multipart/form-data` only (e.g. `-F "image[]=@body-lotion.png" -F "mask=@mask.png" -F "prompt=…"`); JSON callers now get 415.
- **#636 resets health state once**: keys for instances with `instance-id` are unchanged; ones without move from `chat:null` to `chat:<baseUrl>`.
- **#635 only affects previously mis-routed requests** (pool routing / `auto-model` / same-named replicas); **#638 logs by default and does not block startup**; **#643 keeps effective values unchanged** (default instance remains `qwen3:4b` / `gpustack`).

### [3.5.2] - 2026-10-24 - Feature Release (end-user rate limiting + client-dimension wiring)

#### End-user rate limiting (#627 / #628 / #629)

- **New capability**: a per-minute allowance counted per `(caller API key × end user)`. This is the only way to limit several people who share one API key without issuing one key per person — a shared key could previously only be limited "per IP" or not at all.
- **Identity order**: header `X-End-User-Id` → request body `user` (`ChatDTO.Request` / `EmbeddingDTO.Request` / `ImageGenerateDTO.Request` / `ImageEditDTO.Request`) → Anthropic `metadata.user_id`. Only `[A-Za-z0-9._:@/-]` with ≤64 characters is accepted; anything else becomes the first 16 hex chars of SHA-256. **The raw identifier never enters Redis keys, logs or error responses** (logs carry an 8-char fingerprint only).
- **Counting**: fixed minute windows aligned to the clock. Key = first 16 hex chars of `sha256(apiKeyId|userId)`. By default a bounded in-process Caffeine counter (`local-cache-size`, default 50000); with `jairouter.ratelimit.distributed.enabled` it becomes a single-script atomic Redis counter (`INCR` → set TTL on first write → `DECR` rollback on overflow), failing open and reporting `degraded` when Redis is unavailable.
- **Over-limit response**: 429 with `Retry-After` / `X-RateLimit-Limit` / `X-RateLimit-Remaining` / `X-RateLimit-Reset`; the body goes through the central exception handler and `V1ErrorBodyMapper` (`rate_limit_error` under `/v1/**`), with no new error code and no user identifier in the message.
- **Configuration**: `jairouter.ratelimit.end-user.*` — `enabled` (default `false`), `requests-per-minute` (default 60), `header-enabled`, `missing-identity` (`skip` / `reject`), `local-cache-size`, `fingerprint-length`.
- **Not a security boundary**: the identity is self-reported and can be forged. Preventing impersonation needs authentication at the gateway; this layer only provides fair sharing within one key.

#### Client-dimension wiring and retry hints (#623 / #624 / #625)

- **Wiring (#623)**: `RateLimitManager.tryAcquireClientIp` was "fully implemented but never called from the request path", which is why the switches and docs read as if they worked. It is now invoked by the main path (after authentication, before the service-level pre-deduct and the cache read), rejecting with 429.
- **Default flipped (16 yml entries)**: every bundled `client-ip-enable` became `false` — behind a cluster without an L7 proxy, `remoteAddress` is the node IP and counting by IP merges different clients into one bucket. **The switch did nothing before, so this default change alters no actual admission behavior**; enabling IP/key-based limiting is now an explicit operator decision.
- **Retry hints (#624)**: service-level 429 and all-instances-limited 503 now carry `Retry-After: 1` (the sliding-window pane is 1 second, which is a safe upper bound for token buckets too). `X-RateLimit-*` is still not emitted — that layer's limiter does not expose remaining capacity, and a hard-coded value would mislead clients.
- **Bounded window table (#625)**: `auth/security/service/TokenBucketRateLimiter` moved from an unbounded `ConcurrentHashMap` to a bounded Caffeine cache (10,000 entries, 2× window expiry). The cost is that an evicted key restarts its window and may allow one extra burst; strict counting belongs to `jairouter.quota.*` (documented in the javadoc).

#### Documentation and gates

- Rewritten symmetrically (zh/en): `configuration/rate-limiting.md` (a new "End-User Rate Limiting" section and a rewritten implementation status for client IP limiting), `deployment/multi-replica.md` (the two Redis counting paths and the switch semantics), `deployment/kubernetes.md` (the rate-limit row) and `reference/roadmap.md` (the v3.5.2 block plus a "wiring landed" correction).
- `scripts/docs/check-capability-claims.py`: rate-limit display names and `EXTRA_ANCHORS` updated so the roadmap ↔ code cross-check keeps holding.
- Two new guard tests: `DimensionRateLimitDefaultGuardTest` (no `client-ip-enable: true` may reappear in bundled yml, with an anti-vacuity assertion) and `ServiceRequestHandlerDimensionRateLimitTest` (429 and retry header on the wiring path).

#### Upgrade notes

- **No breaking changes**: end-user rate limiting is off by default, and the `client-ip-enable` default change does not alter admission behavior (the switch was inert before).
- If you **assumed** `client-ip-enable: true` was in effect, keep the value explicitly after upgrading to get IP/key-based limiting — and make sure the topology actually lets real client IPs reach the pod; otherwise use `key-dimension: api-key` or end-user rate limiting.
- To limit per end user: set `jairouter.ratelimit.end-user.enabled=true` and have clients send a stable identifier in `X-End-User-Id` (or the OpenAI-compatible `user` field).

### [3.5.1] - 2026-10-24 - Patch Release (record-governance page + live config snapshot + tech-debt batches A–D)

#### Record governance and call-history key source (#617 / #618)

- **Fixed a setting that could be configured, echoed back, and still never apply**: `jairouter.call-history.encryption-key-source` did nothing when set to `env` — `RecordContentCipher` is a `@Component` but only exposed a no-arg constructor, which is exactly what Spring used (it hard-coded `auto` and read only the local key file). It now takes `@Autowired RecordContentCipher(CallHistoryProperties)` and resolves the key source from configuration; when the environment variable is unavailable it **falls back to `auto` and records that faithfully** (requested source / effective source / whether the environment key is present) instead of staying silent.
- New read-only observations: `keySourceRequested()`, `keySourceEffective()`, `environmentKeyPresent()`, `keyFingerprint()` (first 8 hex chars of SHA-256, never the key itself) and `algorithm()`.
- `GET /api/config/call-history` gains `encryptionKeySourceRequested`, `encryptionKeySourceEffective`, `encryptionKeySourceHonored`, `environmentKeyPresent`, `encryptionAlgorithm`, `encryptionKeyFingerprint`, `contentStoredEncrypted` and `maxRecords` (all read-only).
- New console page "Record Governance" at `/security/record-governance` (6th item of the Security group): the three record levels (`FULL` requires a second confirmation), a read-only encryption & storage card (configured source vs effective source, fallback warning, key fingerprint, content limit, retention, max records) and an entry point to the decryption audit. The menu grows 28 → 29 items (29 tabs + 12 = 41 in total); `menu.spec.ts`, `usePermission.spec.ts` and the E2E route lists are updated.

#### Config snapshot and API path wording (#605 / #619, #606 / #620)

- `gatewayResponseFilter` in `GET /api/config/sanitization` no longer returns a hard-coded legacy string; it is composed live as `enabled=…;scopeMode=…;sanitizeSse=…;failOnError=…` (#605) — previously the description disagreed with the actual behavior once the configuration had been changed.
- Docs now use the real prefix `/api/v1/*` for the gateway entry surface and state that `/v1/*` exposes only the 4 OpenAI-native endpoints (#606). The "default paths" table in `configuration/index.md` and `instances[].path` in `first-steps.md` describe **upstream service paths** and were intentionally left unchanged.

#### Tech-debt batches A–D (#604 / #611 / #614 / #615 / #616)

- **A (#611)**: added an end-to-end case that drives the real HTTP stack (controller → `ReactiveGlobalExceptionHandler` → 400) for a missing request body, with a 500 control case, plus the bare-catch baseline `src/test/resources/techdebt/bare-catch-baseline.txt` (835 occurrences / 257 files) and `BareCatchCeilingTest`, which turns red as soon as a new bare catch appears.
- **B (#614)**: `QuotaLedgerService` 1268 → 1094 lines, with `QuotaUsageMapper`, `QuotaLedgerRepositoryGateway`, `QuotaDegradationState` and `QuotaDistributedWriter` extracted; behavior unchanged.
- **C (#615)**: `ServiceRequestHandler` 1027 → 785 lines, with the cache read path extracted into `router/handler/ResponseCacheResolver` (220 lines).
- **D (#616)**: only the two hottest files — bare catches in `AsyncMetricsCollector` 29 → 0 and `MetricsManagementController` 20 → 0 (the metrics/monitoring boundary now catches checked exceptions only), baseline 835 → **786**; the **remaining 786 stay parked** for later batches.

#### Docs gates and assets (#607 / #621, #609 / #610)

- `scripts/docs/check-fence-parity.py` is wired into `docs-quality.yml` (4 self-test cases + full scan); the same change fixes a `ValueError` from `os.path.relpath` when paths cross drives (#607). The script existed before but had never run in CI.
- Re-shot the 10 console screenshots (v3.5.0 light theme, one zh-CN and one en-US set) (#609 / #610).

#### Upgrade notes

- **No breaking changes** relative to `3.5.0`: no endpoints removed, no config keys removed, no schema migration; every new `GET /api/config/call-history` field is read-only.
- `encryption-key-source: env` now **actually takes effect** (before, setting it was a no-op): before switching from `auto` to `env`, make sure `JAIR_CALL_HISTORY_KEY` is set and holds the key your stored records were encrypted with, otherwise existing records cannot be decrypted. When a fallback happens, both the API and the page show "requested ≠ effective".

### [3.5.0] - 2026-10-24 - Feature Release (response sanitization coverage + circuit-breaker governance + request-side config surface removed)

> **Version-semantics note (recorded 2026-10-24, together with 3.5.1)**: this release contains breaking changes (the request-side sanitization config surface was removed and Flyway `V5` deletes historical data), which under strict semver would be `4.0.0`. It shipped as `3.5.0` to avoid interrupting the 3.x line; the **tag and Release are left as-is and will not be rewritten**.

#### Response sanitization coverage (#560 series)

- **Non-streaming JSON** responses under `/v1/**` are now sanitized (#593): the `/v1/` and `/v1/**` entries are removed from `ExcludedPathsConfig`, while `/api/**` (including `/api/v1/**`), `/actuator/**`, `/health`, `/metrics`, Swagger and static resources stay excluded. Only the exclusion table changed; no filter branch was touched, so streaming behavior was unchanged at that point.
- The effective scope is configurable (#595, tier A): new `jairouter.security.sanitization.response.scope.{mode,patterns}`. With `mode=exclude` (the default) `patterns` lists the paths that are **not** sanitized and an empty list falls back to the built-in set (behavior identical to before); with `mode=include` only matching paths are sanitized and an empty list means **nothing** is sanitized (server logs a WARN and the console shows a red banner). Matching: entries without wildcards match by prefix (`/actuator` covers `/actuator/health`), entries with `*`/`**` use Ant matching (`/v1/**` also matches `/v1` itself). The scope applies **only to the HTTP response filter**; record-side sanitization is unaffected.
- Console and API: `GET /api/config/sanitization` exposes `scope` (with `usingBuiltInDefaults` and `warning`) under `response` plus a top-level `scopeSource`; new `POST /api/config/sanitization/scope/preview` previews path decisions; the PII masking page gains a read-only card. Scope is read-only for now — changing it requires a restart.
- Response buffer limit (#594 / #597): new `jairouter.security.sanitization.response.max-buffered-bytes`, default **1 MiB**, minimum 1 KiB (a smaller value fails startup). Over-limit behavior is twofold: with a `Content-Length` the response is passed through **without sanitization** (WARN plus an audit event); for chunked responses the bytes have already been consumed and cannot be replayed, so the request is terminated as a sanitization failure (the central error handler renders the body) and **no truncated body is emitted**. The same patch removes a double `DataBuffer` release in `finally` (Netty pooled buffers could raise `IllegalReferenceCountException`) and a double write of an already-consumed body via `switchIfEmpty`.
- SSE per-frame sanitization (#560 phase two / #598): new `SseResponseSanitizer` splits the SSE stream per line and sanitizes only `data:` payloads via `sanitizeResponse(payload, "application/json")`; `event:` / `id:` / comments / blank lines / `[DONE]` pass through untouched, partial lines are carried across chunks, an over-limit line passes through and is warned about once, and a single frame failure only rolls back that frame instead of tearing down the stream. `ResponseSanitizationFilter` now overrides `writeAndFlushWith`; the previous fallback to `application/octet-stream` when the response header carried no type (which silently let SSE through) is replaced by `null` plus an `Accept: text/event-stream` fallback. New setting `jairouter.security.sanitization.response.sanitize-sse`, default `true`.
- Default PII rules fixed (#561 / #591): the shipped `pii-patterns` become five bounded patterns — 18-digit ID cards `(?<!\d)\d{17}[\dXx](?!\d)`, 16/19-digit cards without separators, 4-group card numbers, mobile numbers `(?<!\d)1[3-9]\d{9}(?!\d)`, and email. **List order is execution order**: longer numbers must precede the mobile rule (otherwise the first 11 digits are consumed and the tail leaks), and a test pins that order. The sensitive-word list drops `key` (it masked ordinary text such as `press any key`). JSON keys `traceId` / `spanId` / `requestId` / `traceparent` / `tracestate` keep their values verbatim by default (key match is case-insensitive); every other key is still masked.
- A "tests green, production unchanged" gap was closed in the same batch (#591): the default-wired `OptimizedSanitizationRuleEngine` (`@Primary`) had no JSON key-exemption branch while the corpus test instantiated `DefaultSanitizationRuleEngine` ⇒ `traceId` was still masked in production. `JsonKeyExemption` is now shared by both engines, `SanitizationRuleEngineWiringTest` asserts that Optimized is the default wiring, and the 28-case corpus is replayed on the Optimized engine.
- Performance warning (#591): enabling sanitization in the console now asks for confirmation (disabling does not), the cards keep a persistent notice while it is on, and `security/data-sanitization.md` gains a performance and capacity section (the response side only covers `application/json`; cost grows with body size, rule count and QPS; `SafeRegexValidator` rejects dangerous patterns but does not guarantee speed).

#### Breaking: request-side sanitization configuration removed (#601 / #602)

- The request-side switch and whitelist were configurable but the inbound path never called them (`sanitizeRequest` had zero callers, see #592 / #600). This release removes the request-side configuration surface entirely and keeps only the response side and the record side (`sanitizeForStorage`) that actually run: `SanitizationConfig` loses the `request` field and its nested class, `SanitizationService` loses `sanitizeRequest` / `isUserWhitelisted`, and `SanitizationConfigStore` / `SanitizationConfigEntity` become response-only.
- `GET /api/config/sanitization` no longer returns `request`; `PUT` accepts `response` only, and a payload carrying just `request` is rejected with 400 (the error message asks for the `response` sub-configuration). Saving preserves `scope` / `maxBufferedBytes` / `sanitizeSse`, so one save cannot reset the #560 and #594 configuration to defaults.
- New Flyway migration `V5__remove_request_sanitization_scope.sql` (H2 and PostgreSQL): deletes historical `request` configuration rows and the `whitelist_users` column that only served the request-side whitelist.
- The console drops the request-side card and the `requestEnabled` indicator, renders the response side full width, and submits `response` only.

#### Circuit-breaker governance (#551 / #554 / #555 / #599)

- `POST /api/config/instance/circuit-breaker/clear-all` now performs a full reset: new `CircuitBreakerAdminService.resetAll(reason)` resets every instance in the registry (in-memory state to CLOSED, persisted state deleted, a `MANUAL_RESET` history entry written, adaptive thresholds cleared) and returns `matched=0` for an empty registry. The endpoint is `@Deprecated` in favor of `POST /api/v1/circuit-breaker-monitor/instances/reset`, which accepts `serviceType` / `states` / `instanceIds`.
- The scope of force-open / force-close is now explicit (#555): these endpoints operate on the **metrics-pipeline** singleton breaker, which is not the instance-routing breaker. Canonical paths `GET/POST /api/monitoring/metrics-pipeline/circuit-breaker/{stats,force-open,force-close}` are added (the `/actuator` side mirrors them), the old paths remain as `@Deprecated` aliases, and the response text states that only metrics processing is affected.
- `stateSyncIntervalMinutes` is removed (#554): it could be set and echoed back, but no scheduled task ever read it. The DTO, service, repository default and the console "sync" group are gone; the entity field stays and is marked `@Deprecated` (`h2/V1__baseline.sql` is published and immutable — dropping the column would trip the baseline drift check).

#### Console fixes (#584 / #585 / #586 / #589 / #590)

- The exception management and exception statistics pages drop their decorative gradients (`MetricStrip` / `ChartCard` / `useChartSkin`); the JWT token filters are inline; the load-balancer monitoring header moves pause/resume and policy configuration into a "more" dropdown (the clear-history button stays a real button because the `05-traffic-governance` E2E spec depends on it).
- The service-type tabs of the overview "service configuration" panel are plain text again (they had been treated as a filter, which broke tab switching), with `instanceTotal` / `viewInstances` copy and a tab-switching case in `03-overview`.
- Acceptance-batch UI fixes: filter spacing, list-page card surface, light-theme contrast, menu grouping, and permission semantics (`api/permission.ts` plus a new unit test).
- Cleanup (#590): the two environment variables with no consumer and several non-existent persistence / blacklist keys in `jwt-authentication.md` are replaced with the real keys; Chinese capability labels are unified; the embedded Dockerfile example in `china-optimization.md` loses its stale version label and gains a note that prod fails fast without secrets and that `JWT_SECRET` / `INITIAL_ADMIN_PASSWORD` must be injected at `docker run`.

#### Security and CI

- `.github/workflows/frontend-tests.yml` is restricted to `permissions: contents: read` (CodeQL `actions/missing-workflow-permissions` alerts #82 / #84).
- Dependency updates: `vite` 8.0.16 → 8.3.5; `follow-redirects` 1.16.0 → 1.16.1.

#### Upgrade notes

- **Breaking API change**: `GET/PUT /api/config/sanitization` handles `response` only (see above).
- **Database change**: Flyway `V5__remove_request_sanitization_scope.sql` **deletes** historical `request` configuration rows and the `whitelist_users` column, and cannot be rolled back automatically. Deployments that once saved request-side rules used them for record-side masking through `sanitizeForStorage`; those rules stop applying after the upgrade — migrate anything you want to keep into the `response` configuration (response rules are used for record-side masking as well).
- **Behavior change**: SSE streaming responses are sanitized frame by frame by default (`sanitize-sse: true`), which adds CPU cost on long streams; set it to `false` to pass them through untouched.
- **Already on in production**: `sanitization.response.enabled` is `true` in `application-prod.yml` / `application-staging.yml`, so after the upgrade non-streaming JSON under `/v1/**` and SSE frames **start being masked immediately** (visible to clients). Deployments that must return content verbatim should add the paths to `response.scope.patterns` (`mode=exclude`) or turn the switch off.
- **Behavior change**: the default PII rules and JSON key exemptions changed — identifiers such as `traceId` that used to be masked are now preserved, while ID-card tails and long card numbers that used to leak are now masked in full.
- **Removed setting**: `stateSyncIntervalMinutes` can no longer be set (it never had any effect).

### [3.4.0] - 2026-10-21 - Feature Release (console overhaul + permission semantics + persisted sanitization config + hourly/monthly quota limits)

#### Permission semantics: eight read-only codes (TA4 / #567)

- Eight read-only permission codes are added (`lb:config:read`, `tracing:config:read`, `security:apikeys:read`, `security:sanitization:read`, `security:jwttokens:read`, `security:blacklist:read`, `system:accounts:read`, `system:permissions:read`), taking the total from **55 to 63**.
- The URL rule table grows from 68 to 75 entries: the seven rules that used `any()` to bind GET requests to a write code are split into "GET → read code / write → manage code", and a narrow `GET /api/loadbalancer/config/** → lb:config:read` rule is inserted ahead of the `/api/loadbalancer/**` wildcard.
- Read-only roles no longer need a write code to list data: the incremental convergence in `RolePermissionSeeder` now enforces one invariant — **if a role template holds `:write`/`:manage` for a resource it must also hold the matching `:read`** (no built-in role loses visibility after the upgrade: admin 63 codes, operator 46, user 29, viewer 27).
- Nine console menu entries that only carried write codes now show up when *either* the read or the write code is held; the router guard changed from "all required" to "any required" and seven route declarations were widened to `[read, manage]`.

#### Persisted sanitization configuration (TA2)

- Rules, sensitive words and PII patterns edited in the console are now **persisted** (new `sanitization_config` table keyed by `config_scope` (request / response), Flyway `V4` for both dialects) and loaded from the database on startup, falling back to yml when the table is empty. Previously these edits lived only in memory, so they vanished on restart and rule IDs were reused.
- Saving is now "persist first, rebuild rules second": if persisting fails the in-memory configuration is rolled back to its pre-update snapshot and the request returns 500, so the running state can no longer diverge from the persisted state.
- `updated_at` / `updated_by` record the last writer (an absent authentication context is stored as `system`).

#### Hourly and monthly quota limits (TA3)

- API keys gain four limits: `hourlyRequestLimit`, `hourlyTokenLimit`, `monthlyRequestLimit`, `monthlyTokenLimit` (`0` means unlimited). The `QuotaWindow` enum already supported MINUTE/HOUR/DAY/MONTH; this release completes the limit model, enforcement, ledger writes and detail responses.
- Enforcement order is HOUR → DAY → MONTH → MINUTE; the first exhausted window rejects the request with a dimension-specific violation. Resetting a key's quota still clears every window.
- The console's API key "Quota" drawer and create/edit form expose the four new inputs (hourly requests/tokens, monthly requests/tokens); window percentages stay empty when the ledger has no data instead of showing 0%.

#### Console overhaul (P0-1 to P3, 33 pages + sign-in page + navigation)

#### Console navigation information architecture (P0-3)

- The sidebar menu shrinks from **9 groups / 40 entries** to **7 groups / 28 items** (Overview / Observability / Traffic Governance / Model & Instances / Security / System / Developer Tools). Twelve pages became tabs of a sibling item; **every URL is unchanged**, so deep links, bookmarks, and older paths in the docs keep working. No backend or API change and no data migration.
- The 12 folded entries: Call History Dashboard, Tracing Dashboard, Exception Statistics, Slow Query Analysis, Quota Usage Monitoring, Load Balancer Strategy, Circuit Breaker History, Circuit Breaker Global Config, and the playground's Embedding / Rerank / Audio / Image pages.
- `MenuItem.permission` in `menu.ts` now accepts `string | string[]` (**an array means OR**); every tab carries its own permission and is gated separately, and clicking a menu item lands on the first tab the user may open.
- Sidebar highlighting is driven by a `ROUTE_TO_MENU` lookup derived from the tabs (never hand-written), with unmapped routes falling back to their own path; group expansion is derived from the current route, and the hard-coded prefix table is gone.
- The breadcrumb is now "group to menu item to current tab", with the last segment not clickable; detail pages (such as `/exceptions/detail/:id`) append `#id` to the last segment.
- Documentation correction: exception management is in fact gated by `monitoring:exceptions:read` (it used to be documented as having no permission code).

#### Brand assets and first paint (P0-1)

- New brand asset folder `frontend/src/assets/brand/` (`logo-mark-64.png`, `logo-badge-256.png`, `favicon-32.png`, `favicon-180.png`); `frontend/index.html` now declares `<link rel="icon">` and `<link rel="apple-touch-icon">`; the sidebar badge replaces the placeholder icon (the image keeps an empty `alt`, since the adjacent `JAiRouter` text carries the name).
- New neutral-scale and accent tokens (`--ja-paper`, `--ja-surface`, `--ja-surface-2`, `--ja-ink`, `--ja-ink-2`, `--ja-ink-3`, `--ja-accent`, `--ja-accent-soft`). **The primary color `#409eff` is unchanged**, and `--ja-border` is unchanged too (the dark border correction is deferred).
- The boot animation drops the purple gradient for a neutral background, the badge, and a cyan progress ring, with a dark-mode branch.

#### Sign-in page (P0-2)

- The sign-in page is now a two-column layout: a brand wall on the left (badge, one-line summary, three facts, footer version) and the form on the right, over a Canvas topology animation.
- Two escape hatches: `?static` in the URL, or the system `prefers-reduced-motion: reduce` setting, renders a single static frame with no animation or parallax.
- The form contract is unchanged: still a `.login-form` container, two inputs (username then password), and a `button.login-button` with `type=submit`; a failed sign-in shows an inline message and no longer raises an extra toast.

#### Observability list pages (P1-1)

- Call History, Slow Requests, Token Usage, Tracing Search, and Exceptions now share the list-page skeleton (title and description, actions, filters, toolbar, table, pagination, drawer).
- The relative-time component `TimeText` follows the interface language (new `common.justNow`); the exception list no longer renders an empty pagination bar when there are zero rows.

#### Heavy pages and chart skin (P1-2)

- Three shared pieces: the metric strip `MetricStrip`, the chart card `ChartCard` (built-in loading and empty states, with the default slot always mounted so an ECharts instance is never lost), and the chart skin `useChartSkin` (palette, axes, grid, and tooltip all read design tokens and follow dark mode).
- API Key page: the four metric cards become a metric strip; the quota-alert card collapses into a one-line summary when nothing is alerting; a permission column with more than three entries folds into "N items" with a popover; the row actions keep "Quota" and move the rest into "More".
- Audit Log page: the four gradient cards become a metric strip; the event-type donut becomes a horizontal Top 5; localization is added for the 12 audit event types that were missing.

#### Collapsible sidebar, dark semantic colors, narrow screens (P1-3)

- The sidebar collapses between 200px and 64px, remembered in `localStorage['ja-sidebar-collapsed']`; below 768px it is forced collapsed and the user preference is not overwritten.
- The dark theme now has proper elevation (page darker than cards) and two chart-only colors (`--ja-chart-series-neutral`, `--ja-chart-axis`), fixing the case where a divider color had been reused as a data-series color and became invisible in dark mode.
- Three list pages switch to card lists below 768px (`TableCards`); between 768 and 1024px secondary columns are hidden so the table does not scroll sideways.

#### Neutral palette across the console (P2-1, three batches, 33 pages)

- KPI cards become metric strips, charts become chart cards with the shared skin, and decorative gradients and multi-color tags collapse into neutrals; semantic colors are reserved for real semantics (failure, over-quota, danger, in progress).
- The API Key page is split from a single 1696-line file into nine sub-components (table, cards, form dialog, quota drawer, import dialog, alert card, permission tags, and helpers), with behavior and wording unchanged.

#### Global search and status bar (P3)

- `⌘K` or `Ctrl+K` opens global search across menus, service types, instances, API keys, trace IDs, and exceptions; arrow keys move, Enter opens, Esc closes.
- The header status bar shows the number of open circuit breakers and the 24-hour exception count, and both link to the matching monitoring page.

#### Configuration and API fix (#575)

- `GET /api/loadbalancer/config/{serviceType}` now returns **200 with the global defaults** (`isGlobal: true`) when a service type has no dedicated load-balancer configuration, instead of 500. The strategy page no longer drops rows for service types such as Image Generation and Image Editing, and the browser console no longer logs 500s. The front end still tolerates 404 for older backends.

#### Tests and code hygiene (TA1 / TA5)

- New sanitization corpus regression suite (20 cases covering masked, missed, false-positive, and pass-through behavior) plus response-sanitization coverage tests.
- Ten backend classes with no callers are marked `@Deprecated(forRemoval = true)` with their replacement noted; two Logback converter registrations that never took effect were removed (the `conversionRule` entries pointed at a non-existent package and the patterns never used `%traceId`).

#### Upgrade notes

- **One schema change**: Flyway `V4__sanitization_config.sql` (one script per dialect; it only adds the `sanitization_config` table and touches no existing table). The normal startup migration path applies it; no manual step.
- **One authorization semantics change**: a write code no longer doubles as a read path — read endpoints are gated by their `:read` code. On upgrade `RolePermissionSeeder` adds the matching read code to built-in roles that hold a write code; custom roles that only carry write codes and need to list data must be granted the read code in role management.
- No breaking API change; every old URL still works and the menu restructure does not affect deep links.
- Automation that depends on the menu structure should switch to URL- or permission-based checks: the menu went from 9 groups / 40 entries to 7 groups / 28 items.

### [3.3.6] - 2026-10-19 - Patch Release (schema migration + two authorization restrictions + in-page write gating and contract slimming)

> ⚠️ **Behavior changes to check** (one by one, for clients and operators):
>
> | # | Change | Who is affected |
> |---|---|---|
> | 1 | **Flyway V3** rewrites the seven historic Chinese blacklist "reason" presets into stable codes (`MALICIOUS_LOGIN`, …); the console translates them per language | Deployments that already hold data; the field's value shape changes (free text is untouched) |
> | 2 | **Permission codes 54 → 55**: `monitoring:metrics:write` and `monitoring:slowquery:write` are new | Custom roles must be granted explicitly; the built-in `OPERATOR` picks both up by its "every `:read` + `:write`" template |
> | 3 | `callhistory:view` **no longer** authorizes `POST /api/call-history/record` and `DELETE /api/call-history/cleanup` | Non-ADMIN roles holding only `callhistory:view`: these two calls turn from allowed into 403 |
> | 4 | `POST /api/state-persistence/test/save-circuit-breaker/{id}` is **not registered** under `prod` | Anything in production that relied on this test endpoint (nothing should) |
> | 5 | Always-empty fields deleted: `PerformanceIssue` / `activeIssues`, and `ModelCallStats.p95ResponseTime` / `p99ResponseTime` / `peakQps` | Clients and scripts that read those fields |
> | 6 | Prometheus loses ten series (`sanitization.rule.matches` plus the nine from `SanitizationMetrics`) | Dashboards built on them — they were permanently 0 |

#### Data: blacklist reasons become stable codes with Flyway V3 (#455)

- Root cause: `security_blacklist.reason` is free text and the console submitted **the Chinese label itself** as the value, so
  historic reasons stayed Chinese after switching to English.
- Fix: the seven presets are language-neutral codes translated at render time; existing rows are rewritten by the idempotent
  `V3__blacklist_reason_codes.sql` (one copy per dialect, H2 and PostgreSQL; the `WHERE` matches the old Chinese literals, so a
  rerun does not hit twice; user-typed text is untouched). Rollback statements are in PR `#533`.

#### Authorization: two restrictions (#514 / #483 / #487)

- `callhistory:view` used to be an `any(...)` rule (empty method set = every method), so **"view" also authorized writes and
  deletes**. It is now a `GET`-only rule; writes and deletes match nothing and fall to the `DENY_ALL` default (ADMIN only).
- The state-persistence **test write endpoint** moved out of the management controller into its own `@Profile("!prod")` class,
  so it does not exist in the production contract.
- The quota-cleanup scheduler read `app.quota.cleanup.enabled` — an odd one out that no YAML ever set — so operators could not
  turn it off. It now reads `jairouter.security.quota.cleanup.enabled`, and `security-base.yml` declares the key (default
  `true`, same behavior as before).

#### Permissions and console gating (#454 / #468)

- `monitoring:metrics:write`: the ten write endpoints under `/api/monitoring/metrics/**` had **no rule at all** and were only
  caught by the default deny; they are now an explicit, grantable permission.
- `monitoring:slowquery:write`: same for `DELETE /api/monitoring/slow-queries/stats` (the "reset statistics" button).
- A new `v-permission` directive hides 33 write controls across 9 pages (including drag-to-reorder in `RuleManagement`) unless
  the user holds the matching write code. **The frontend only hides; authorization is still enforced server-side** — a limited
  role calling anyway still gets 403, asserted end-to-end.

#### Contract slimming: deleting fields that were always empty (#501)

- `PerformanceIssue` / `activeIssues`: `activeIssues` was never populated (zero `activeIssues.add` sites) so it was always `[]`;
  removed.
- `ModelCallStats.p95ResponseTime` / `p99ResponseTime` / `peakQps`: percentiles cannot be derived from aggregates and
  `currentQps` was never computed; removed.
- Five always-empty blacklist statistics fields are now computed for real; the exception event `lineNumber` is taken from the
  application frame of the stack trace.

#### Observability (#456 / #495)

- Ten security meters wired to real call sites: authentication 4 (attempts / successes / failures / duration), JWT 4
  (validations / refreshes / expired / validation duration), sanitization 2 (operations / duration).
- The never-incremented `jairouter.security.sanitization.rule.matches` counter and the zero-caller `SanitizationMetrics` class
  (nine more always-zero series) were removed, and a registration-surface guard test prevents "registered but never written"
  meters from coming back.

#### Docs and gates (#457 / #547)

- `/v3/api-docs` used to be an **empty document** (springdoc scanned a package that does not exist); the scan scope was fixed
  and pinned by a guard.
- Eighteen stale documents were reviewed one by one: the release version pinned at v3.1.2, the `docker pull` example pinned at
  v3.1.1 and a `v3.1.1x+` typo were fixed; the rest are recorded as reviewed (ReviewedAt).
- The contribution guide now documents the release cadence and how to read the CI gates correctly.

### [3.3.5] - 2026-10-16 - Patch Release (store contract and health semantics fixed; error-body shapes corrected in docs)

> ⚠️ **One client-visible change** (please check your client): **on the `/api/**` surface the error-body shape depends on who writes it** —
> the authentication filter's own responses (401 `AUTH_MISSING`, 429 `RATE_LIMITED_API_KEY`) are protocol-shaped
> `{"error":{"message":…,"type":…,"code":…}}`, an authorization-layer 403 is `text/plain` `Access Denied`, and only
> controller-thrown errors are `RouterResponse`. **The client rule is: is there a top-level `error` field?**
> This release **changes no runtime behavior and no status code** — that item documents the existing implementation as measured (#448).
>
> **Released as GitHub Release `v3.3.5` (2026-10-17)** with multi-arch images (`v3.3.5` / `3.3.5` / `latest`); this release also ships the content of `v3.3.2`–`v3.3.4`.
> This entry covers everything merged after `v3.3.4`.

#### Store contract: deleting the last entry is no longer a silent no-op (#446)

- **Symptom**: deleting the only remaining entry of a collection answered `200 {"success":true}` without deleting it.
  Pools came straight back (the controller re-reads persistence via `reloadActivePools()` after deleting); a configurable
  adapter looked deleted until the **process restarted**.
- **Root cause**: `JpaStoreManager.saveConfig` returned early on an empty map (`config.isEmpty()` → `return`), while
  `PoolPersistenceService` / `AdapterDefinitionPersistenceService` / `RuleDefinitionPersistenceService` all do
  "`loadAll()` → `removeIf()` → `saveAll()`", so removing the final entry passes exactly that empty map — the write was
  skipped and the old value stayed in the database.
- **This was not a convention but a one-sided divergence**: `BaseStoreManager`, `MemoryStoreManager` and
  `FileStoreManager.doSaveConfig` all persist the map as given, empty maps included; only `JpaStoreManager` bailed out.
- **Fix**: the early return is gone (only the `null` guard remains, now with a warn), and "an empty map is a legal payload"
  is part of the `StoreManager.saveConfig` contract (use `deleteConfig` to clear a key).
- **Regression guards**: a new `JpaStoreManagerTest` drives the real implementation (only the JPA repository is replaced by
  a stateful stand-in) and asserts *what is left in the store*, not *that a method was called*; the three
  `*PersistenceServiceTest` deletion assertions now check the payload, each with an added "delete to empty → read back
  empty" round trip over a real `MemoryStoreManager`. The old tests missed all of this because they **mocked
  `StoreManager`** — the mock has no such early return, so "`saveConfig` was called" was vacuously true.
- Present since `c86fe199` (2026-04-28, v2.7.6) — **not a regression introduced after v3.3.1**.

#### Health semantics: the span drop rate no longer makes `/actuator/health` answer 503 (#447)

- **Symptom**: once the **lifetime-cumulative** span drop rate passed 10%, the aggregate `/actuator/health` answered `503`,
  and it could only return below the threshold after a restart. All three `docker-compose*.yml` files use that endpoint as
  the container healthcheck ⇒ the container was permanently unhealthy, while restarting does not stop spans from being
  dropped. Measured: `tracing=DOWN` (`issue=数据丢弃率过高: 50.44%`) with every other component `UP`.
- **Fix**: an over-threshold drop rate now reports `WARNING` (HTTP stays 200, the numbers stay in the details for alert
  rules); only "async processor not running", "CRITICAL memory pressure" and "performance monitor itself DOWN" still
  answer `DOWN`. The same block also lost issues because each check overwrote the previous builder
  (`healthBuilder = Health.down()...`), discarding the earlier status *and* its details; it now collects `downIssues` and
  `warnings` separately and decides once.
- **Regression guards**: a new `TracingHealthIndicatorTest` (that class had **zero** coverage) with 8 cases, including
  "an over-threshold drop rate must not be DOWN" and "multiple DOWN-level issues must not overwrite each other".
- The Kubernetes probe surface is unaffected (`liveness` includes only `livenessState,ping`; `readiness` only
  `readinessState`). Present since `deffede2` (2026-04-28, v2.7.5) — not a regression after v3.3.1.

#### Docs: `/api/**` error-body shapes corrected against measurement (#448)

- The authentication filter is the **single render point** for authentication-chain state
  (`SpringSecurityAuthenticationFilter:287-319`, `:339-383`) and takes a hard-coded shape branch on non-`/v1` paths, so
  `/api/**` 401/429 are protocol-shaped; an authorization-layer 403 is written as `text/plain` by Spring Security's
  default handler. A controller-thrown 403 (for example `BUILTIN_READONLY`) *is* `RouterResponse`.
- Corrected in `api-reference/{error-codes,universal-api,index}.md` and `getting-started/claude-code.md` (zh/en
  symmetrical); the latter claimed gateway errors use `RouterResponse` on **both** `/v1` and `/api`, which is wrong for
  `/v1` as well.

#### Other

- **Client-visible status fix (#432)**: a missing request body no longer becomes `500 + INTERNAL_ERROR`; three
  `@RequestBody` endpoints pre-validate and answer **400**. Constraint: the check must sit **outside** the method's own
  `try`, or the blanket `catch (Exception)` swallows it and re-wraps it as 500.
- **Documentation↔code contract (#436)**: the en TTS/STT endpoint prefixes were corrected to `/api/v1/audio/*`
  (`/v1/audio/*` has no mapping at all — the en side was wrong).
- **Gates**: `快闸` also triggers on `src/main/resources/config/**` and `.github/workflows/**`; the workflow-syntax
  validator was repaired and wired into the gate with a self-test that includes refutation cases.
- **Tooling**: the branch-cleanup scripts landed (content criteria instead of ancestry under squash merges, with a
  synthetic-repo self-test).

#### Local verification before this release

Cold start on a fresh H2 database → frontend build → package → run on 8080: **frontend E2E 414/414** (14 specs;
404/407 before the fixes); **API smoke 51/51** (covering every client-visible change since v3.3.1: #404 / #405 / #432 /
both `/v1` error shapes / the #340 `/actuator` auth surface).

### [3.3.4] - 2026-10-16 - Patch Release (error-code rulings landed, close-out and docs relocation)

> ⚠️ **Two client-visible changes** (please check your client):
> ① **`PUT`/`DELETE /api/config/adapter/{name}` on a built-in adapter changed from `400` to `403`** (`errorCode` stays `BUILTIN_READONLY`) — authorization semantics should answer 403 (#405);
> ② **API-key per-minute rate limiting changed from `401` to `429`**, and a **new code `RATE_LIMITED_API_KEY`** was added (the `/v1/**` protocol `type` therefore changes from `authentication_error` to `rate_limit_error`) — clients no longer have to treat 401 as a rate limit (#404).
> Apart from those two, this release **changes no other client-visible status code**: the registry went 62 → 63 (one addition) and both error-code tables are reconciled **both ways** by the docs gate.
>
> **Tagged `v3.3.4`**; its content ships with the `v3.3.5` GitHub Release (2026-10-17).
> This entry covers everything merged after `v3.3.3`.

#### Error codes: rulings landed and close-out

- **Rate-limit code split (#404)**: per the "429 plus a new code" ruling the two real paths are split — the admin rate limiter
  keeps `RATE_LIMIT_EXCEEDED` (flat 429 body) while the API-key validation chain uses the new `RATE_LIMITED_API_KEY` (registered as 429);
  the authentication filter no longer hardcodes 401 but **passes through the status carried by the exception**, and all three error
  `type` fields are derived from that status via `V1ErrorBodyMapper.errorTypeOf` (same source as the mapper). `RATE_LIMIT_EXCEEDED`'s
  render path became `ERROR_BODY` (it is only written as a flat body by the admin limiter now). **The 401 shapes are byte-identical**
  (three legacy paths carry byte-level assertions that were checked against the pre-change implementation).
- **Status alignment (#405)**: `BUILTIN_READONLY` answers 403 everywhere (the endpoint used to answer 400) and `RESTART_REQUIRED`
  answers 400 everywhere (the rule chain used to derive 403); two `@ApiResponse` annotations were synced (they contradicted the implementation).
- **Dead codes deleted and docs corrected (#406 / #412 / #414)**: seven codes that existed only as constants plus never-called
  factories with no emission site were deleted; the docs now separate the internal `RESOURCE_FORBIDDEN` → `FORBIDDEN_RESOURCE`
  constant rename from the real client-visible rename; four never-emitted codes in the two `management-api` tables were replaced
  with registry names.

#### Repository and documentation hygiene

- **Internal docs relocated (#418)**: the session memory (`mimo-memory/`, 393 files; `session-digests/`) and two internal process
  SOPs (`development/{doc-maintenance,knowledge-base-governance}.md`, one pair per language) moved out of the published docs site
  into `innerdoc/`; this also removed 10 false positives from the local docs scanner and two orphan nav entries from `mkdocs`.
- **Version and ledger (#417)**: version 3.3.3 → 3.3.4; the README / roadmap "unreleased" ledger was synced.

#### Known open items (ledger)

- #413 (30 failure responses carry no `errorCode`, single-argument `RouterResponse.error`) · #419 (the error-code docs gate only
  covers the two main tables) · #420 (two places on the authentication chain still follow the old semantics: the entry point's
  hardcoded 401 and the "rate limit logged as an authentication failure" wording).

### [3.3.3] - 2026-10-15 - Patch Release (error-code registry wired through code and docs, frontend artifact hygiene; ships the `v3.3.2` content too)

> ⚠️ **External contract change (#403)**: `TOKEN_USAGE_FORBIDDEN` → **`FORBIDDEN_TOKEN_USAGE`** — that code is written
> into the token-usage response body, so clients do see it; the category always lives in the **prefix** position
> (the only historical suffix exception is `*_NOT_FOUND`), so clients that hard-coded the old name must be updated.
> Separately, `RESOURCE_FORBIDDEN` → **`FORBIDDEN_RESOURCE`** is only an **internal constant rename** inside
> `AuthorizationException`: that code has no emission site anywhere in the repository (its factory method is called
> only by unit tests), so no client can ever receive it ⇒ it is **not** an external contract change (recorded as #406).
> Apart from that one renamed code this release **changes no status code and no error-code set**: stage 3's migration
> was re-verified — "codes resolved at emission sites = the registry's 62 codes, one by one".
>
> **Tagged `v3.3.3`**; its content ships with the `v3.3.5` GitHub Release (2026-10-17).
> This entry covers everything merged after `v3.3.1` — `v3.3.2` was tagged but **never released on its own**, and is
> superseded by this version (its content is the next entry).

#### Error-code governance: the registry is now the single source of truth (issue #370, plan A)

- **Stage 1 (#402)**: added the `common/constants/ErrorCode` registry and made `ApiException.resolveStatus` consult it
  first, with the original rule chain extracted verbatim as `legacyResolveStatus` (**zero behavior change**, pinned by
  invariant tests).
- **Stage 2 (#407)**: the registry was completed to **62 codes that are actually emitted**, each carrying
  "code + client-visible status + **render path** + description"; `resolveStatus` now consults the registry **only for
  rule-chain (`API_EXCEPTION`) codes** (the authentication, sanitization, response-body and error-body paths keep their
  own status source, so behavior is unchanged). The zh/en error-code tables were rewritten against the registry
  (0 differences both ways: 33 missing codes added, 7 "constant + never-called factory only" codes removed,
  `DOWNSTREAM_SERVICE_ERROR` registered), and `scripts/docs/check-error-codes.py` now takes the registry as its
  authority and **fails in both directions** (a registry code missing from the docs, or a documented code that can never
  be emitted); its 11 self-tests include three counter-proofs.
- **Stage 3 (#410)**: **no bare code literals remain in `src/main/java`** — roughly 175 emission sites now read
  `ErrorCode.X.code()` (exception-class constants derive from the registry, the duplicated constant in
  `SecurityExceptionHandler` is gone, the admin rate limiter's hand-written JSON body and the authentication filter's
  variable-carried codes are migrated too). A new `ErrorCodeLiteralGuardTest` fails if a registry code ever appears as a
  bare literal again (the exemption list must match **exactly**, each entry carrying its reason).
- Three pre-existing semantic problems the registry surfaced on the spot are recorded as their own ledger entries
  (this release only registers them, it **changes no behavior**): `RATE_LIMIT_EXCEEDED` has two statuses on two real
  paths (429 from the admin limiter, 401 on the API Key validation chain — #404); `BUILTIN_READONLY` /
  `RESTART_REQUIRED` are returned with 400 by their endpoints while name resolution derives 403 (#405); seven codes
  exist only as constants and never-called factories with no emission site anywhere (#406).
- Also fixed in the error-code reference: the zh table that a blockquote had **truncated**, and the invented
  "`5xx`/`502`/`503`/`504` patterns" replaced by the real `DOWNSTREAM_SERVICE_ERROR`.

#### Repository hygiene

- **Frontend build artifacts no longer dirty the working tree (#408 / #409)**: committed the npm-11.2.0-normalized
  `frontend/package-lock.json` and added `.gitattributes -text` for `auto-imports.d.ts` / `components.d.ts`
  (disabling line-ending conversion) ⇒ after a frontend-including build (`npm install` + `vue-tsc && vite build`),
  `git status` stays empty.

#### Shipped together: the `v3.3.2` content (tagged, never released on its own)

> See the next entry — the `/v1` empty-stream fix, the alert/audit close-out, config-honesty pass 3, dead-code and
> shape clean-up, CI and documentation gates, and the dependency fix (Vue 3.5.21 → 3.5.44), 40 items in total.

### [3.3.2] - 2026-10-14 - Patch Release (Empty `/v1` stream fixed, alert/audit close-out, config honesty pass 3, docs and gates)

> This entry covers the **40 changes** merged after `v3.3.1` (the 2026-10-10 → 10-11 slice), i.e. 2026-10-12 → 2026-10-14.
> **Tagged `v3.3.2` but never released on its own**; its content ships with `v3.3.3` (see the entry above).

#### `/v1` streaming empty body fixed (the most important availability fix here)

- **Fixed: `/v1` normal streaming answered `200` + `text/event-stream` with a zero-byte body** (#356).
  The `/v1` branch used `exchangeToMono` and handed `clientResponse.bodyToFlux(...)` back out of the exchange
  scope; `Mono.just(ResponseEntity)` terminates immediately, so WebClient released and drained the body and the
  framework subscribed to nothing. It now uses `retrieve()` with a status-preserving `onStatus`, so the normal
  stream takes the same `bodyToFlux` path as the legacy surface
- **Protocol error frames are emitted only after the first chunk**: before the first chunk the status is not
  committed yet, so the exception propagates unchanged and the client keeps the downstream's real status
  (429 stays 429); after the first chunk the error frame is still emitted before terminating (never `[DONE]`)
- **Regression pin**: `StreamingErrorPathRuntimeTest` now drives **both** surfaces (legacy and `/v1`, plus the
  Anthropic surface). It previously hardcoded the client path to `/gateway/stream`, so it **never covered the
  `/v1` branch** — which is exactly why this defect escaped the suite
- Knock-on: `/v1/messages` (Anthropic surface) shares that branch and was equally empty before

#### Streaming and protocol baseline

- Client-visible baseline for streaming failures pinned by probe classes as the basis and regression pin for #257 (#298)
- `/v1` mid-stream failures emit a protocol-shaped error frame and still terminate with the exception, **never `[DONE]`** (#299)
- `/v1` ends with the downstream's real status before the response commits; legacy semantics unchanged (#305)

#### Alerts and audit semantics

- Security-alert cooldown is now **exclusive across replicas**, removing duplicate alerts and inflated counts (#306)
- Audit event types are always **enum names**; `parseEventType` no longer silently falls back to `SYSTEM_MAINTENANCE`
  (enum 17 → 26; ⚠️ rows written before this release mixed several sources and **cannot be split retroactively**) (#309)
- Dead alert-threshold and outlet config removed (#313)

#### Config honesty (third pass — same rule: wire it up or delete it)

- Seven unbound sub-blocks plus two unread keys under `jairouter.security.audit` deleted (#319)
- The whole `jairouter.security.performance` tree (no binding class) deleted (#322)
- Fourteen zero-consumer keys under `audit.extended` deleted (`extended.enabled` is live and kept) (#323)
- Sanitization failures now **only terminate** — the error body belongs to the central handler, pinned by tests (#329)
- The startup validator no longer claims a random password gets generated; it describes the real fallback and its consequences (#331)

#### Dead code and shapes

- `SecurityAuditApi` removed (no implementation, no caller) (#328)
- The whole `common/api` module-boundary layer removed (16 files, no implementation and no caller anywhere) (#332)
- The producer-less `SecurityStatisticsResponse` DTO removed (#311)
- Console `DashboardOverview` typed to the real payload; dead write-only store and variables removed (#333)
- The response-sanitization test now actually drives the response write path (its `setUp()` never stubbed
  `isEnabled()`, so the entire class was a no-op) (#316)

#### Documentation and governance

- README rewritten as a facts-first document, with the production startup secrets requirement (#315); the ledger
  became "links plus classified prose" (#330)
- Documentation realigned with code for the two deleted config trees (16 files carried never-working examples) (#325)
- Contribution guide gained "Before merging: read the CI gates correctly" (#326) and later a release-cadence rule
  plus an executable release checklist (#362)
- The error-code table was rebuilt from code: the English side aligned with Chinese, and both quick-reference tables
  re-checked against real literals (#348)
- `dynamic-config`'s instance-management and file-configuration sections rewritten against real endpoints
  (nine non-existent endpoints removed) (#349 / #351 / #353)
- The quick-start instance example made genuinely runnable (path corrected, auth added) and executed line by line (#341)
- The `"status": "HEALTHY"` example removed from the docs — that value takes the instance out of routing (#355)
- Documentation review batch: 3 pages corrected, 1 defect spun off, 2 pages recorded as `ReviewedAt` (#343 / #346)
- Six files / ten markdown fence typos fixed, plus a reusable fence-parity checker (#337)

#### Engineering and gates

- Local substitute gates for the month CI minutes ran out (scripts + protocol + dependency/ignore fixes) (#336)
- The image smoke test polls container health instead of racing it (#338)
- End-to-end fixture for the streaming error path, putting the **production processor** in the chain (#347; it found
  #354 and #356 the same day)
- The docs-version script's console wording is now a single source of truth, its self-test no longer asserts a copy of
  that wording, and the workflow's path filter now includes `scripts/docs/**` (previously changing the script did not
  trigger it at all — the second reason #352 slipped through) (#359)
- Regression pin for "repeating `--mark-reviewed` must not silently drop arguments" (#360)
- The `v3.3.1` back-cut entries were added to master's changelog/roadmap (#364)

> **Breaking changes**: none to public APIs or routes. **Behavior changes to note**:
> (1) `/v1` pre-commit failures now end with the downstream's real status (previously an empty body / forced 500);
> (2) unknown audit event names no longer fall back silently; (3) on sanitization failure the client receives the
> exception with the error body rendered by the central handler.

### [3.3.1] - 2026-10-14 - Patch Release (Audit Remediation: Event-Loop Blocking, SSRF Connect-Time Pinning, Usage Ownership, Alert Wiring)

> **This is a back-cut release**: its content is the **2026-10-10 to 10-11 batch** that landed after
> `v3.3.0` (cut point `ea2b7bc2`), i.e. **24 substantive changes** (4 frontend dependency bumps,
> 1 documentation comment fix and 19 audit-remediation items). Everything that landed after that batch
> (streaming error semantics fidelity, config honesty close-out, docs and tooling batch) ships in **`v3.3.2`**.
> It therefore does **not** represent the state of `master` at release time.

#### Event loop and blocking (availability)

- API key usage accounting no longer blocks the event loop when writing to the database (#267)
- Error reporting persistence no longer blocks the event loop (#268), so an incident no longer amplifies latency
- JWT blacklist cache synchronization now performs **batched checks outside the lock** instead of blocking Redis per entry (#273)
- The tracing `TRACING_APPENDER` is now attached through an `AsyncAppender` (#279)

#### Security

- Outbound validation now **pins the resolved address to the connection**, closing the DNS-rebinding bypass (#282)
- Two services that built their own `WebClient` now share `WebClientPool`, so the outbound guard covers them too (#284)
- `/api/token-usage/record` now **enforces ownership** on writes and rejects cross-subject reports (#280)
- `SecurityAlertService` is wired into the authentication-failure path — before this it had **zero callers**,
  so none of its four security alerts ever fired (#277)

#### Security alerts and audit semantics

- Alert criteria are aligned with audit event types and counting moved down to the storage side (#286)
- Alert output is consolidated to **metrics + structured logs**, and window aggregation is driven by an exclusive scheduled job (#293)
- The security-alert configuration surface is unified; duplicate implementations and a "configured but never read" notification block were removed (#294)
- The overview page now returns the **real 24-hour security alert count** (#296)

#### Console and tracing

- The tracing dashboard trend charts now use real statistics instead of random placeholder data (#269)
- The playground stream parser now buffers **residual lines across chunks**, so long answers no longer lose characters (#270)
- The tracing search page shows an empty state on failure instead of placeholder trace data (#271)
- The streaming path no longer prints response content to the console, and cancellation is now propagated (#274)

#### Cleanup and corrections

- Removed the unreachable `ApiKeyAuthenticationProvider` and `AuthenticationEventListener` (#275)
- Removed the unreferenced `useChatRequest` (#278)
- Corrected the `StatePersistenceManagement` comment that contradicted the implementation (#272)
- Corrected the circuit-breaker instance-identifier comment that stated the opposite of the code (#251)
- Frontend dependency bumps: axios 1.18.0 → 1.20.0 (#173), postcss-selector-parser 7.1.4 → 7.1.6 (#225),
  source-map-js 1.2.1 → 1.2.2 (#226), brace-expansion 5.0.9 → 5.0.12 (#252)

> **Breaking changes**: none to public APIs or routes. Four **intentional behavior changes**:
> (1) **security alerts start firing for real** — with zero callers before this release none of the four
> alerts ever fired, so operators will newly see the alert metric (`jairouter.security.violations`) and WARN logs;
> (2) cross-subject usage reports to `/api/token-usage/record` are now rejected;
> (3) the latency profile of the write paths above changes (from synchronous on the event loop to asynchronous/batched);
> (4) outbound SSRF validation is stricter (the resolved address is pinned to the connection).

### [3.3.0] - 2026-10-07 - Minor Release (PostgreSQL & Versioned Migration, Multi-Replica Cluster, Config Honesty)

> **24 new features and 29 fixes** have landed since v3.2.2 (2026-09-22). Three main threads:
> (1) **Persistence** — PostgreSQL support, Flyway versioned migration (PG switches to `ddl-auto: validate`,
> H2 joins in), and the removal of both startup patch components; (2) **Multi-replica** — cross-replica
> real-time event broadcast and rate-limit counting, shared-state startup self-check, per-class handling of
> scheduled jobs; (3) **Config honesty** — every tracing config field that bound but had zero consumers was
> either wired up or deleted.
>
> **Breaking changes**: none to public APIs, routes, or config keys. Three **intentional behavior changes**:
> (1) console failure responses already moved from HTTP 200 to 4xx / 5xx in v3.2.2; (2) RBAC misses for both
> writes and GETs are now **fail-closed** (default `DENY_ALL`, reversible, see #128); (3) the tracing
> `monitoring.health` thresholds now use **debounce** semantics (N consecutive failures before unhealthy).
> **Config keys**: a batch of keys that never took effect was deleted — see "Config honesty". Old deployments
> that set them lose them silently, but they never did anything.

#### Persistence & versioned migration

- PostgreSQL support, with dialect / datasource / index naming externalized; a duplicate-index bug that made
  PG **silently drop indexes** was fixed (#160)
- Flyway introduced with the current schema as baseline; the PostgreSQL path switches to `ddl-auto: validate` (#190, #214)
- The legacy-schema patch logic became a versioned migration (V2); **H2 gets versioned migration too**, and
  both startup patch components were deleted (#192)
- A dedicated migration entrypoint (`migrate` profile): exit code reflects the outcome, non-web mode starts,
  and it can exit after running (#193, #195)
- The patch components' `INFORMATION_SCHEMA` queries now scope to the current schema, fixing a silent no-op
  when several schemas share a database (#216)

#### Multi-replica & cluster

- Cross-replica **real-time event broadcast**, fixing silently missed console events; events and metrics now
  carry the originating replica id (#164, #181)
- Cross-replica **sliding-window counting** so allowed volume no longer scales with replica count; rate-limit
  key dimensions are configurable and missing dimensions are explicit (#161)
- Shared-state startup self-check and cross-replica cache convergence (#162)
- Scheduled jobs handled per class: external side effects take a cross-replica lock, file writers are
  per-replica named (#163)
- Two-instance end-to-end verification for cross-replica broadcast (#181)

#### Security & authentication

- RBAC closed out in three stages: endpoint-coverage self-check → fail-closed for writes (explicit exemption
  list) → fail-closed for GETs too (default `DENY_ALL`, reversible) (#128)
- Client-IP trust policy converged into a single component, fixing forged `X-Forwarded-For` polluting audit
  and tracing records (#151)
- SSRF guard moved down to the `WebClientPool` egress point (#114)
- JWT now validates the issuer; the blacklist can fail closed when unavailable (#117, #118)
- JWT's dedicated Redis removed, eliminating type ambiguity and duplicate bean registration under the full
  multi-replica switch set (#194, #196)
- Startup security checks: the skip switch has a single source of truth (#201); randomly generated passwords
  are no longer rejected as weak (#171) and strong random keys are no longer misjudged `VERY_WEAK` (#169)
- Authentication / authorization exceptions return 401 / 403 instead of falling into the 500 fallback (#205);
  `/actuator/health/**` is permitted so K8s probes are no longer blocked (#203)
- `RolePermissionSeeder` converges incrementally, fixing a **silent permission rollback** on already-initialized
  deployments (#144)

#### Rate limiting & quota

- Fixed concurrency safety, unbounded growth and XFF bypass in the limiter (#121–#124)
- Quota reservation rolls back on mid-flight failure; multi-window reservation no longer partially commits (#119, #120)
- Settlement and usage queries no longer block Redis synchronously on Reactor non-blocking threads (#105)

#### Streaming & frontend

- Streamed content accumulation is now bounded (with a buffer budget) plus an upstream idle watchdog (#126, #127)
- JPA / storage writes in the streaming completion callback moved off the EventLoop (#115, #125)
- Frontend: throttled rendering and persistence for streamed answers (#135); fixed the zombie WebSocket
  reconnect loop and un-aborted stream after unmount (#130–#132); request headers and tokens no longer printed
  to the console (#129); fixed the canvas leak from unreleased chart instances (#133, #134)

#### Config honesty (tracing)

- After auditing every tracing config field for "zero consumers / only echoed to `/actuator/info`", four
  batches were applied: 24 fields deleted, 23 more deleted; 3 wired up (`alerts.thresholds.memory-usage`,
  `export-latency-p99`, `metrics.traces.histogram-buckets`) with 10 deleted; and 6 `components.*.capture-*`
  fields that were not even echoed deleted (#224)
- Sampling strategies (`ratio` / `rule` / `adaptive`) are genuinely wired and configurable via `strategy`
  (#234); the console gained a strategy selector, and saving no longer wipes `sampling.rules` / `adaptive.*` (#242)
- `thread-pool.keep-alive` wired to a consumer (#220); `monitoring.health` thresholds wired up and switched
  to debounce semantics (#224)
- Dead keys in `tracing-base.yml` were each wired up or deleted, with a binding guard test (#215)
- Fixed the cross-window false red in the Redis sliding-window gating test (#227) and the wall-clock flakiness
  in `StatePersistencePerformanceTest` (#197)

#### Deployment & logging

- Container stdout switched to one structured JSON line per record (`json-logs` profile) (#211)
- Kustomize K8s manifests and probe groups added (#165); prod / dev compose port mapping, probe port and data
  volume paths fixed, graceful shutdown added (#165)
- Outbound `WebClient` connection parameters and the tracing monitor scheduler parameters externalized (#182)
- CI: `java-tests` gained a PostgreSQL service container and broader gated-test validation (#174)

#### Documentation governance

- `ReviewedAt` human-review mechanism added; staleness now judged per document type, fixing 9 false positives
  and 10 leaks (#101)
- Documentation facts checked against code and corrected: 10 tracing docs (50 key names), `config-reference`,
  the api-reference series and the tracing landing page — including an **entirely fabricated section** in the
  English `monitoring-api`, ~20 error codes that exist nowhere in the codebase, wrong Prometheus metric names
  (`model_router_*` instead of `jairouter_*`) and a `modelRouter` health component that does not exist (#159, #231, #235)

### [3.2.2] - 2026-09-22 - Patch Release (User-Reported Fixes + Console HTTP Status Semantics)

> Fixes the two user-reported issues — API Key quota not reflected in the console (#84) and the load-balancer monitor counter jumping by 3 per request (#83) — together with adjacent defects: quota endpoints unusable (#92), console business failures always returning HTTP 200 (#94), over-permissive frontend e2e assertions (#95), inconsistent quota alert threshold (#96), and inconsistent error codes in the monitoring controller (#98). Bug fixes only: no new features, no breaking changes to public APIs, routes, or config keys. Note that **console failure responses now use 4xx / 5xx instead of HTTP 200** — an intentional behavior change documented below.

#### API Key Quota

- **Fixed incomplete quota field submission when creating / editing an API Key**, which made the quota configured at creation time display incorrectly in the console (#84)
- **Fixed quota update / reset endpoints failing 100% of the time**: both called `block()` on a Reactor non-blocking thread, which WebFlux forbids, so the quota drawer's save, batch reset and reset-all operations never worked (#92)
- **Unified the alert threshold to the closed interval `[0.05, 1]`**: the create dialog used `[0,1]`, the drawer used `[0.05,1]`, and the server enforced the open interval `(0,1)`. `QuotaLimits` is now the single source of truth (range constants plus a validation method) and is called by both write paths; the create path performed no validation at all before this release (#96)
- Added a frontend e2e regression case asserting that a quota entered in the create dialog is actually persisted and can be read back

#### Load Balancing and Routing Monitor

- **Fixed the same instance being selected three times within one request**: the request main chain, `BaseAdapter.processRequest` and `BaseAdapter.getWebClient` each selected an instance, so the "instance distribution" counter advanced by 3 per request (user observed 12 → 15) (#83)
  - The adapter now reuses the already-selected instance to build its `WebClient`, removing one duplicate selection (#87)
  - Added `SelectedInstanceHolder` (a request-scoped ThreadLocal) so the gateway and the adapter share a single instance selection — exactly one selection per request (#88)
- Fixed two more severe issues in the same area: the adapter-side selection did not pass request headers through, so **header-based rule / tag routing did not take effect on the adapter side** (the instance actually used could differ from the rule); and load-balancer `recordCall` advanced twice per request, skewing round-robin and least-connections state
- Documented the counter semantics: the number counts **instance selections**, not requests; failover and other legitimate re-selections add extra counts by design

#### Console HTTP Status Semantics

- **Fixed console business failures always returning HTTP 200**: controllers commonly wrapped errors in their own `onErrorResume`, turning failures into successful responses where the only signal was `success:false` in the body, so clients (scripts / SDKs / e2e tests) could not tell success from failure by status code (#94)
  - Added `ApiException` (carrying an error code and a target status, with a rule table mapping error codes to statuses) and the `ApiExceptions` helper, plus a matching branch in the global exception handler
  - All 138 production sites that disguised failures as 200 were migrated; `onErrorResume` catch-all branches now classify by exception type instead of always mapping to 500
  - **The migration is response-body compatible**: failure bodies remain the byte-for-byte unchanged `RouterResponse.error(message, errorCode)` — only the HTTP status changes
  - The frontend response interceptor now surfaces the backend error message, so a 4xx no longer shows only the HTTP client library's English message
- Tightened frontend e2e assertions (#95): five checks asserted only the status code and still passed when the endpoint actually failed; they now assert both the status code and the body's `success` field
- Unified `MonitoringController` client-parameter error codes (#98): ten client-input validations moved from `INTERNAL_ERROR` (500) to `INVALID_REQUEST` (400), while genuine server-side failures stay 500; test coverage was added for the auto-mode endpoint, which previously had none

#### Behavior Changes (Intentional)

- **Console endpoints now return 4xx / 5xx on business failure** instead of always HTTP 200. Scripts that judged success solely by "HTTP 200 plus body `success`" must switch to the status code, or check both
- The alert threshold no longer accepts `0`: creating or updating an API Key returns 400 when the threshold is out of range (below `0.05` or above `1`)

#### Engineering and Tooling

- Added an OpenAI-compatible mock model server for local integration and end-to-end testing
- Ignore the local `docker-ctx` directory

### [3.2.1] - 2026-09-21 - Patch Release (Audit Remediation: Concurrency/Streaming/Quota/Auth/SSRF/Regex Safety)

> Audit remediation batch merged after the v3.2.0 release (PRs #67–#72, #78–#81). Bug and security fixes only: no new features, no breaking changes to public APIs, routes, or config keys.

#### Concurrency & Streaming

- Health SSE interval snapshots moved off the EventLoop (`subscribeOn(boundedElastic)`); per-instance JPA N+1 and `tryEmitNext().orThrow()` removed
- Streaming completion and adapter metrics/call-history paths no longer `block(5s)` on SUMMARY sanitization
- Request main-chain synchronous section moved off the EventLoop (`Mono.defer(...).subscribeOn(boundedElastic())`)
- SSE / WebSocket sinks bounded with `onBackpressureBuffer(256, DROP_OLDEST)`
- Cold-path `block()` unified with timeouts (`ReactorTimeouts`: 5s normal, 30s startup)

#### Quota & Rate Limiting

- Fixed single-node `evaluate` → `reserve` TOCTOU (per-API-key serialization)
- Cross-instance distributed race now closed by an atomic Redis Lua CAS (HINCRBY + limit check + rollback); 429 semantics and `X-Quota-*` / `Retry-After` unchanged

#### Authentication & Authorization

- **Fixed the spurious 401**: the auth filter's `switchIfEmpty` was attached to a Mono containing `chain.filter`, so successful authentication still returned `AUTH_MISSING` (with a JWT session, the console AI pages and `/v1/**` were unusable)
- Console JWT sessions allowed to use AI endpoints; the tracing filter no longer runs the filter chain twice
- JWT blacklist degradation when storage is unavailable: single warning + 30s short-circuit window + startup storage probe
- `/ws/**` and health SSE now require authentication (frontend WebSocket sends a query token)
- RBAC gaps closed; debug endpoints disabled by default and redacted when enabled; Swagger / OpenAPI require credentials by default
- Frontend SSE reconnect timer unified and cleaned up on unmount

#### Startup & Configuration

- Factory-default JWT secrets rejected; production fails fast on missing or default secret (`StartupSecurityGate`)

#### SSRF & Regex Safety

- Instance URLs guarded by `SsrfGuard`: instance create/update, config sync, outbound `WebClient`, adapter connectivity tests
- New `SafeRegexValidator`: all user-supplied sanitization regexes go through one gate (512-char limit; nested quantifiers, quantified alternation, backreferences, oversized quantifiers rejected); all three compile paths of both sanitization engines plus config validation are funneled through it; the detector itself is now an O(n) character scanner that runs no regex over user data
- Incidental fix: `OptimizedSanitizationRuleEngine.compileRules` returned `null` through a Reactor `map` (latent NPE)

#### Intentional Behavior Change

- User-supplied patterns with nested quantifiers / backreferences / oversized quantifiers now get: HTTP 400 from `PUT /api/config/sanitization`; a config-validation error; runtime skip with a WARN. Response sanitization is disabled by default and the shipped default patterns are regression-covered

### [3.2.0] - 2026-09-19 - Minor Release (PII Governance & Quota Ops + Console E2E/UX)

> Includes PR #60 PII closed-loop, API Key quota ops (drawer/presets/batch reset), console hang fixes, admin API read/write rate-limit buckets, modular frontend E2E, and account/dashboard discoverability improvements. Version 3.2.0.

#### Quota Ops (API Key)

- `PUT /auth/api-keys/{id}/quota`, batch-reset, reset-all; remaining counts in quota detail
- Console quota drawer with presets; list loading isolated from slow quota APIs; short axios timeouts
- Management quota reads use in-memory ledger aggregation; JWT blacklist Redis fail-fast (300ms)

#### Admin Console UX (3.2.0)

- **`AdminApiRateLimiter` read/write split buckets**: GET/HEAD default 120/min·2000/h; mutations 30/min·200/h; POST create extra 10/h — console list refresh no longer starves write quota
- Limits configurable via `jairouter.auth.admin-api-rate-limit.*`
- Account management: icon buttons get `title`/`aria-label`; username hint “3–50 characters”
- Dashboard governance jumps: View Rules / Monitor Rate Limit / Monitor Circuit Breaker / Monitor Load Balancing

#### Quality

- Frontend modular E2E: `frontend/e2e/` (`npm run test:e2e`) — full-route smoke, auth guard, dialog skeleton, core CRUD (accounts/pools/API keys/blacklist), quota & PII deep tests; `test:e2e:legacy` keeps `console-v32.mjs`
- Permission-code assertions bind `PermissionCodes.ALL_PERMISSION_CODES.size()` (49, includes `security:sanitization:manage`)
- vitest unit/API tests; TDD service tests for quota ops; `AdminApiRateLimiterReadWriteTest`

### [3.1.2] - 2026-09-18 - Patch Release (Docker Startup & Usability Fixes)

#### Startup & Secrets

- **JWT secret environment variable unified to `JWT_SECRET`**: `application-{prod,staging,dev}.yml` now use nested placeholders such as `${JWT_SECRET:${PROD_JWT_SECRET:}}` — `JWT_SECRET` first, falling back to the legacy names; when both are unset the value is still empty, **preserving prod's fail-fast "must configure explicitly" semantics** (no built-in default key is shipped). Previously prod read `PROD_JWT_SECRET` while all three compose files passed `JWT_SECRET`, so the `docker compose` path could never start
- **`--generate-key` fixed**: generation logic moved out of the Spring lifecycle (`main()` intercepts the flag before `SpringApplication.run`). It was previously a `CommandLineRunner`, and JWT binding validation aborts during context assembly — so the tool could never run in exactly the case it exists for. Also fixed the `ENTRYPOINT` in 5 Dockerfile variants so `docker run <image> --generate-key` arguments reach the application
- **`secret` validation errors are now self-serviceable**: four error messages carry the variable name and generation method (original prefix substring preserved, so existing tests need no change)

#### Image & Console

- **Frontend packaging path fixed**: the image build script passed `-Pfast` (`frontend.build.skip=true`), so `frontend/dist` was never generated, `static/admin/` was never produced, and the console `GET /admin` returned 500. Build scripts now append `-Dfrontend.build.skip=false`, and the release workflow asserts the jar contains `BOOT-INF/classes/static/admin/index.html`
- Removed 454 stale committed frontend build artifacts from the repository (they were packaged into `classes/static/` at the wrong path, silently shadowing real build output)

#### Observability

- **Health-check false alarm fixed**: without Redis deployed, `/actuator/health` was always `DOWN` and the container always `unhealthy`. Root cause: Spring Boot's auto-configured Redis probe (`spring-boot-starter-data-redis-reactive` is marked optional but present on the runtime classpath) defaults to probing `localhost:6379`. Now `management.health.redis.enabled=${REDIS_ENABLED:false}`, and the hardcoded `enabled: true` override in `persistence-base.yml` is corrected. Deployments that do use Redis should set `REDIS_ENABLED=true`

#### Docs & CI

- Quick-start / installation guides now start in dev mode (built-in development key, zero config) and state that production requires `JWT_SECRET`; the broken `--generate-key` instructions are corrected; the bare `docker run` on the docs landing pages is fixed too
- `README` production examples aligned to `JWT_SECRET`; the "build from source" snippet's directory and jar name corrected
- Branch filters in `docs-version-management.yml` / `docs-content-sync.yml` corrected (they were `[main, develop]`, so they never fired on master), plus the two latent defects this exposed (`steps is not defined` and the `--output` argument mismatch)
- **New `image-smoke-test.yml` image cold-start smoke test**: build a jar with the frontend → assert `static/admin` is present → build the image → verify `--generate-key` produces a key without starting the app, that a dev cold start yields health UP plus `GET /admin` 200 and a healthy container, and that prod without a key fails fast with a self-serviceable error

#### Related

Parent issue #44 and its sub-issues #46 / #47 / #48

### [3.1.1] - 2026-09-15 - Patch Release (Protocol Correctness + Gateway Error-Message Readability + Console SSE Alert Fix + Doc Corrections)

#### Protocol Correctness

- `/v1/messages` **auth-failure 401** now returns Anthropic protocol shape (`{"type":"error","error":{…}}`); previously all paths returned OpenAI shape, so Anthropic-only clients (e.g. Claude Code) could not parse auth errors. `/v1/chat/completions` and other native surfaces keep OpenAI shape; `/api/**` response bodies are byte-identical
- `/v1/messages/count_tokens` now counts `tools` schema text and `tool_use` / `tool_result` block content; previously all ignored, which underestimated the total sharply (Claude Code conversations are dominated by `tool_result`, impact especially severe). `image` blocks still excluded

#### Readability

- `/v1/**` gateway error messages no longer carry legacy Chinese wrapping (e.g. `请求处理失败: 429 TOO_MANY_REQUESTS "…"`) or redundant quotes, outputting a human-readable reason directly; `/api/**` keeps existing message format unchanged

#### Console

- Fixed overview-page SSE false-positive connection errors on **route navigation / page refresh** (added teardown flag and `pagehide` fallback; real failures still alert and reconnect) — previously leaving the overview page triggered `SSE连接失败` / `读取SSE流时出错` in the console

#### Docs

- Corrected `claude-code.md` (zh/en) false claim about native-surface authentication: `/v1/**` **accepts both** `X-API-Key` (OpenAI surface) / `x-api-key` (Anthropic surface) and `X-Jairouter-Token` (JWT); when both present JWT takes priority; previously incorrectly stated "only API Key authentication is supported"

---

### [3.1.0] - 2026-09-14 - Feature Release (Token Quota Ledger + Multi-Protocol Entry: Multi-Dimensional Multi-Window Rate Limiting + Anthropic/Tool Calling + Runtime Config & Observability)

#### Quota Ledger

- **Multi-dimensional multi-window quota ledger**: supports MINUTE / HOUR / DAY / MONTH windows, with JPA-backed persistence for quota rules and usage records
- **Main-chain `reserve` + 429 semantics**: `reserve` pre-deducts before the main chain; exceeding the quota returns HTTP 429; both streaming and non-streaming paths execute `settle`
- **Redis distributed counting with disconnect fallback**: `QuotaCounterBackend` provides Local (in-memory) and Redis dual implementations; automatically falls back to local counting when Redis is unavailable
- **Disabled by default** (`jairouter.quota.enabled=false`), no impact on existing deployments

#### Console & Observability

- **Quota runtime configuration surface** (`GET/PUT /api/config/quota`): hot-changeable fields (`enabled`, `failOpen`, `windows`); restart-required fields (`distributed.*`, `retention`, `flushIntervalSeconds`) rejected with 400 `RESTART_REQUIRED`
- **Quota observability surface**: `GET /api/monitoring/quota/status` (quota status) and `GET /api/monitoring/quota/usage` (usage details)
- **3 new console pages**: quota runtime config (`/config/quota`), quota usage monitoring (`/monitoring/quota`), client access guide (`/tools/client-access`)
- **New permission codes**: `config:quota:read`, `config:quota:write`, `monitoring:quota:read`

#### Multi-Protocol Entry

- **`GET /v1/models`**: OpenAI-native model listing endpoint
- **Anthropic `POST /v1/messages`**: non-streaming and streaming SSE responses, `count_tokens` support, Claude Code direct connectivity
- **Tool calling**: `tools` / `tool_choice` / `tool_use` / `tool_result` triple protocol translation, streaming `input_json_delta` assembly
- **Protocol-shaped gateway errors**: `/v1/**` error bodies rendered in protocol shape (Anthropic / OpenAI dual shapes); `SecurityExceptionHandler` also protocol-aware
- **Error body charset fix**: explicit UTF-8 encoding, fixing garbled Chinese on platforms where the default charset is not UTF-8

#### Fixes

- **Streaming path instance-level headers ignored**: instance-level custom headers were not injected under `stream:true`, causing downstream 401; fixed
- **`RoundRobinLoadBalancerTest` statistical flaky fix**: eliminated probabilistic test failures
- **Response cache P1 merged**

#### Upgrade Notes

- Quota is disabled by default; existing deployments are unaffected. See `configuration/quota` docs for enablement.

---

### [3.0.3] - 2026-09-13 - Feature Release (Web complete-flow acceptance & release: journey acceptance + screenshot refresh + cold-start deep-link fix)

#### End-to-end journey acceptance

- **10 end-to-end journeys verified**: onboarding (4 steps) → 5 AI playgrounds (chat/embedding/rerank/audio/image) → Dashboard governance panel → routing rules → call history / tracing lookup; 0 page errors, 0 HTTP 5xx
- **Permission smoke**: login JWT carries 44 permission codes; 44 permission codes and 47 URL rules + PermissionClosureTest stay green

#### README screenshot refresh

- **Screenshot matrix replaces legacy images**: `screenshots/` goes from 6 images (2026-09-05) to 32 (8 pages × zh/en × light/dark), adding the slow-query analysis page and a dark-theme showcase
- **README.md / README-ZH.md references synced**: English README points at `-en-US-*`, Chinese README at `-zh-CN-*`; legacy filenames removed

#### Fixes

- **Cold-start deep-link fix (important)**: on F5 / opening `/security/*` or `/system/*` in a new tab, `userInfo`/`permissions` were not hydrated from the existing token, so the role guard (`meta.roles`) treated the user as role-less and redirected to the dashboard; the store now hydrates them from the token on initialization
- **i18n warning cleanup**: added `titleKey` to 12 parent routes (dashboard/config/loadBalancers/circuitBreakers/security/system/tracing/playground/exceptions/rateLimiters/monitoring/callHistory), removing the intlify fallback warnings; fixed key shadowing for `adapter.capability` / `adapter.test` (renamed to `capabilityColumn` / `testAction`)
- **Language switcher icon fix**: Element Plus has no `Globe` icon, so the original `<Globe/>` was never registered (console warning, icon not rendered); switched to `Coordinate` with explicit icon imports

#### Docs & plan

- roadmap / changelog updated symmetrically (zh/en); `innerdoc` development plan backfilled with v2.10.x / v3.0.x iterations and status

#### Quality

- Full mvn suite **3202 tests green**; frontend `vue-tsc` 0 errors + `vite build` passed; markdownlint 0; Playwright re-verification: 0 i18n/icon warnings, 6/6 deep links reachable

---

### [3.0.2] - 2026-09-07 - Feature Release (API Cleanup & Permission Closure: Deprecated Controller Removal + Permission Rule Backfill + Frontend Dead-Function Cleanup)

#### Deprecated controllers & dead-method cleanup

- **Removed 4 deprecated controllers**: ServiceConfigController (legacy `/api/services`), ServiceInstanceController (legacy `/api/instances`), InstanceConfigController (legacy `/api/instance-configs`), SecurityAuditController (legacy `/security/audit`) — marked `@Deprecated` in v2.10.2, safely removed in this release
- **Removed 5 dead methods from TokenUsageController**: endpoints with zero callers and their corresponding tests deleted
- **DTO deprecation cleanup**: `ServiceInstanceDTO.getInstanceId` deprecated accessor removed; `ApiKey.keyValue` retained with documented contract reason (serialization compatibility)
- **Frontend dead-function cleanup**: zero-reference functions in `tokenUsage.ts` and `debugPlayground.ts` removed

#### Permission URL-rule progressive backfill

- **PermissionRuleRegistry cleanup**: removed deprecated services/instances/instance-configs bindings; retained ratelimit/circuitbreaker sub-path rules
- **15 new URL permission rules registered** (47 total): filled URL→permission-code mappings for previously uncovered management endpoints
- **PermissionClosureTest with 35 assertions**: new permission closure test validates all 47 URL rules with 401/403/200 smoke checks

#### Quality

- mvn full suite **3202 tests all green** (0 failures / 0 errors); frontend vue-tsc + vite build passed

---

### [3.0.1] - 2026-09-06 - Feature Release (Web Complete-Flow Series Kick-off: Flow Wiring - Onboarding Loop + Governance Entries + Unified Skeleton)

> Version moves from 2.x to 3.0.x: no breaking changes (public `/api/v1` stays compatible); the major bump follows the "Web complete-flow milestone" semantics. This release theme: Web flow wiring.

#### Onboarding loop

- New `useRoutePreselect` (`playgroundTargetRoute` / `useRoutePreselect` / `preselectInstanceName`); Onboarding step 4 routes to the matching playground container by serviceType
- All 5 playground containers (chat/embedding/rerank/audio/image) consume `?serviceType=` to preselect a healthy instance; audio/image also activate the tts/stt·imgGen/imgEdit inner tab

#### Governance entries (cross-page closure)

- Dashboard governance area gains 4 entry cards: response cache / slow-query analysis / token usage / tracing (named-route jumps)
- CB/LB monitoring pages get reverse "go to config" buttons: global config / history / strategy config
- Service page `#actions` gains "Version History" → version management page (version page inbound link, no longer an island)

#### Legacy routes cleanup & unified skeleton

- tracing/Dashboard navigation switched to named routes; removed 8 legacy redirects (`/admin/tracing`, playground/main, tracing/overview|performance, etc.); zero old-path references remain
- PageSkeleton unified layout applied to 18 routed leaf pages (callHistory×3, config×2, cb×3, lb×2, rl, tracing×3, security×2, exception×3) with paired pageTitle keys (zh/en)

#### Quality

- vue-tsc + vite build passed; locale packs fully paired zh/en; Playwright journey smoke passed (entry cards / version-history / CB·LB reverse jumps / playground preselect route); backend untouched (3243 baseline); embedded static refreshed and verified after restart (36/37 pages reachable, no page errors once warm)

---

### [2.10.4] - 2026-09-06 - Feature Release (Web Experience Wrap-up: Unified Service-Type Names + Chart Hot-Switch + Dead-Code Cleanup + Dark Contrast Gate + Backend-Message Note + Dual-Theme Code Highlighting)

#### Unified service-type display names

- All service-type display names consolidated onto the top-level `serviceTypes.*` namespace (per-page nested dictionaries removed from the callHistory / exception / dashboard packs — one source of truth)
- ServiceManagement type column now shows localized names (was raw codes) and the add-service dropdown gets i18n labels (was rendering key literals); exception page residual half-English labels (Chat/TTS etc.) fixed; zh wording unified (聊天 → 聊天模型, 聊天服务 → 聊天模型, …), en aligned (dropped "Service" suffixes etc.)

#### Charts & theme UX

- New `useChartAutoRefresh` (watches language and dark theme, flush: post): charts on 8 pages (Dashboard / callHistory×2 / tracing×3 / exception stats / audit logs) re-render instantly on language or theme switch (pure frontend redraw, no network)

#### Cleanup & quality

- Dead-code cleanup: removed zero-reference `utils/errorHandler.ts` and `utils/validators/{index,rules,useValidation}.ts`
- Dark-contrast audit gate: new `frontend/scripts/contrast-audit.mjs` (real-browser, logs in and audits 36 pages in dark mode, WCAG ≥ 4.5, exit-code gate); fixed the root cause and cases of dark illegibility (global bare `h2 #333 / p #666` from the index.html boot screen leaking into the SPA, tracing/dashboard title, state-persistence info button, response-cache alert text) — content-text violations across the whole console cleared
- Dual-theme code blocks: MarkdownRenderer / CodeBlock hljs token colors grouped into semantic CSS variables; `html.dark` uses a GitHub Dark-like palette; contrast ≥ 4.5 in both themes (comments ≥ 3)

#### Docs

- FAQ zh/en Q12.1: notes the console is bilingual, backend `message` is passed through verbatim, and backend error-code localization is a separate future effort

#### Quality

- Frontend vue-tsc + vite build passed; chart language/theme switch browser smoke passed; backend untouched (3243 baseline unchanged); embedded static refreshed

---

### [2.10.3] - 2026-09-06 - Feature Release (Web Bilingual Edition: Full zh/en i18n + Language Switcher + Element Plus Locale + Date/Number Localization)

#### i18n infrastructure

- **Localization packs per namespace**: `locales/<lang>/*.json` split by top-level namespace, merged via glob (new files need no registration); zh/en each 39 files / 2321 leaf keys, key & `{placeholder}` parity, no top-level collisions; zh copy preserved verbatim
- **Language switcher**: `LanguageSwitcher` pill button (rounded / bordered / theme-token hover + caret rotation) in the Layout header and Login page; selection persisted in localStorage (`ja-locale`) and mirrored to `<html lang>`; browser language picks the first-run default
- **Element Plus locale**: `el-config-provider` drives EP built-in copy (pagination/table/date etc.)
- **Title system**: `menu.ts` and route `meta.titleKey` fully converted to i18n keys; `afterEach` syncs the tab title from the route; Login validation messages update instantly on language switch

#### Full migration

- **~40 views + shared components**: Dashboard, Service/Instance/Adapter family, Rule family, Pool/Version/StatePersistence, ResponseCache/SlowQuery, API Keys, JWT×2, Blacklist, AuditLog, PermissionManagement (incl. `permission.ts`), tracing×4, exception×3, callHistory×4, cb/lb/rl×6, playground (chat/embedding/rerank/audio/image/common×4), shared dialogs CircuitBreakerConfig/RateLimitConfig
- **Shared dictionaries**: `serviceTypes` display names, playground errors, user-store fallbacks, playgroundCache, api-layer throws all converted to i18n; dead code (`utils/errorHandler`, `validators/*`) verified unreferenced and kept
- **Date/number localization**: new `utils/format.ts` (locale-aware); key table date/number columns in 11 pages delegated to it (zh output byte-identical, en month names / thousands separators)

#### Experience fixes

- **Dark-mode contrast cleanup**: callHistory stat cards' hard-coded `#303133/#909399`, JwtAccount role descriptions and ChatConfigPanel label etc. → theme tokens; bare card-header `h2` (rendered `#333` and invisible in dark) and slider marks text (EP `--el-color-info` too dark) fixed globally; DOM contrast audit (ratio ≥ 5) cleared across tracing/management, call-history/token-usage and call-history/slow-calls

#### Quality

- Frontend vue-tsc + vite build passed; backend untouched (3243 baseline unchanged); login / dark / zh↔en switch smoke passed; embedded static refreshed and live after restart

---

### [2.10.2] - 2026-09-06 - Feature Release (Dashboard v2 Governance Hub + Config Onboarding & Capability Pages)

> This release merges the v2.10.1 (governance hub) and v2.10.2 (config onboarding & capability pages) development batches.

#### Governance hub

- **Dashboard v2**: new `api/limitMetrics.ts` (rate-limiter / circuit-breaker / routing-monitor status & metrics with per-endpoint degradation); Dashboard gains a governance-chain panel (rule hits / rate limiting / circuit breaker / LB + jump links) + exception summary (latest 5) + service config table jumps (`serviceType` query)
- **Cross-link navigation**: Service (type → Instance / Adapter), Instance (query-driven tab switch + open service config), Rule (clickable action targets), Pool (type / member → Instance), CallHistory (service / instance column jumps), Exception (uppercase-enum normalization then jump)
- **Skeleton migration & tokenization wrap-up**: 7 pages (AdapterManagement / PoolManagement / CallHistoryList / JwtToken / AuditLog / Blacklist / Permission) moved onto PageSkeleton; ~102 `hex` → token across 16 files; `tokens.css` gains the `--ja-space-1..8` spacing scale (piloted in 4 files)

#### Config onboarding & capability pages

- **Response cache management page** `/config/cache`: status cards + full / per-service / per-model targeted invalidation + hit / miss / hit-rate StatCards
- **Response cache tier B (runtime toggle + hit observability)**: backend cumulative hits/misses counters and snapshot (`hitRatio` null = no data yet); `PUT /api/config/cache/response/config` partial update (enabled / skipStreaming / onlyDeterministic / ttlSeconds, ttl 1~604800, invalid → 400 INVALID_REQUEST); runtime config panel sends only changed fields and notes values reset to yaml on restart; `maxSize` stays read-only (Caffeine construction time); cache page guards missing `hitRatio` (undefined → "no data")
- **Slow query analysis page** `/monitoring/slow-queries`: stats / hotspots / alerts
- **Onboarding**: `OnboardingSteps.vue` four-step guide bar (Adapter → Service → Instance → Playground) wired into 3 config pages
- **Governance enhancements**: circuit-breaker monitoring gains clear / per-instance reset buttons (fixes a states-Map parsing bug); API Key page gains a quota-alert section
- **Backend support**: `ResponseCacheController` gains a GET status snapshot (enabled / ttl / maxSize / size / skipStreaming / onlyDeterministic) + `ResponseCacheService.size()`; `@Deprecated` added to 4 whole controllers (legacy `/api/services` `/api/instances` `/api/instance-configs` `/security/audit`) and 5 dead methods in `TokenUsageController`
- **Permissions 44→45**: 45th code `config:cache:read` added (URL rules prefer child paths over parent paths); frontend static catalogs / permission tree / role templates synced (role counts 45 / 36 / 25 / 24)

#### Quality

- Backend **3243 tests all green** (+18 since v2.10.0); frontend vue-tsc + vite build passed; embedded static resources refreshed to the latest build; menu items drop standalone icons to align with siblings

---

### [2.10.0] - 2026-09-05 - Feature Release (Web Frontend Foundation: Cleanup + Shared Components + Tokenization + Dark-Mode Fixes)

#### Frontend foundation

- **Dead-code cleanup**: removed 13 unreferenced .vue files (legacy tracing/playground group, 11,726 lines) + `components/common/` 13 components + 16 dead exports in `tracing.ts` (−13.5k lines in total)
- **Shared components**: new `PageSkeleton.vue` (slot-based page skeleton), `StatCard.vue` (token-driven stat card), `useChartTheme.ts` (light/dark chart themes); piloted on Dashboard / ServiceManagement / RuleManagement
- **Tokenization**: ~150 hard-coded `hex`/`rgba` across ~20 pages → `--ja-*` / `--el-*` semantic tokens (stat cards / tables / chart gradients / dialogs); stat cards unified to StatCard (22 cards across Dashboard/ApiKey/CallHistory/Exception/rate-limiter monitoring)
- **Dark-mode fixes**: bundled Element Plus `theme-chalk/dark/css-vars.css`; `--el-color-*-light-N` and `--ja-primary-light-N` no longer map to light values in dark (dark-tinted, e.g. light-9 #18222b) — removes near-white blocks and harsh contrast in dark mode
- **Details**: Layout tweaks (removed logo pulse / sidebar hover shadow; breadcrumb home links straight to `/dashboard/main`); ~50 console debug leftovers removed; circuit-breaker CLOSED/OPEN/HALF_OPEN status cards adapted for dark
- **Embedded UI refresh**: latest frontend build mirrored into backend static resources `src/main/resources/static`

#### Quality

- Backend **3225 tests all green** (regression); frontend vue-tsc + vite build passed; programmatic white-surface probe passed on light/dark pages

---

### [2.9.11] - 2026-09-05 - Feature Release (README Refresh + Hallmark Design Audit + Frontend Fixes)

#### README & Docs

- **README / README-ZH full refresh**: refreshed 7 UI screenshots (incl. dark theme and call-history dashboard; previously the 2026-08-26 UI); Core Features now cover response cache P1, RBAC 44 codes and dark/light theme; Roadmap permission codes 43→44; sample auth header unified to `X-Jairouter-Token`
- **rbac-permissions zh/en synced to 44 codes**: catalog gains `config:cache:write` (config module = 11 resources / 21 codes); role counts ADMIN 44 / OPERATOR 35; API & permission-tree descriptions updated

#### Hallmark design audit (local innerdoc, input for v2.10.x)

- Produced `innerdoc/02-架构与设计/web-management-hallmark-audit.md` (474 lines): 395 hard-coded colors, ~5,300 lines of dead code, missing governance chain on the Dashboard, 13 unused `components/common` components, 4 duplicated stat-card implementations, etc.; includes rollout notes for v2.10.0 (foundation) / v2.10.1 (config & onboarding) / v2.10.2 (governance & security)

#### Frontend fixes

- Static permission catalog synced to 44 (`permission.ts` / `menu.ts`; the permission tree now shows `config:cache:write`)
- Login i18n: added missing keys (username/passwordPlaceholder, submitting) — placeholders no longer render raw keys
- `stores/user.ts`: jwt validate changed GET→POST (matches the backend contract, fixing silent 405)
- `BlacklistManagement`: removed the non-existent `suspicious-ips` endpoint call and its mock fallback (IP list now sourced from active tokens)

#### Quality

- Backend **3225 tests all green**; frontend `vue-tsc` + `vite` build passed

---

### [2.9.10] - 2026-09-05 - Feature Release (Routing Intelligence-5: Response Cache P1)

#### Response cache (streaming SSE concatenation cache + invalidation API + service-level rate-limit early short-circuit)

- **Streaming SSE concatenation cache**: beyond non-streaming, streaming chat responses can be cached too — post-transform chunks + usage + finishReason are stored in `CachedStreamingResponse`, written when the stream completes normally; hits are replayed as bare SSE (TEXT_EVENT_STREAM + [DONE]); opt-in via `jairouter.response-cache.skip-streaming: false`
- **Invalidation API**: `CacheStore` extended with delete / deleteByPrefix / clear; new `DELETE /api/config/cache/response` (invalidate by serviceType / model / all); cache keys restructured to three parts `rc:{service}:{model}:{sha256}` so prefix invalidation works
- **Service-level rate-limit early short-circuit**: `RateLimitManager.tryAcquireService` + `ServiceRateLimitHolder` (ThreadLocal once-only, prevents double accounting) — cache hits short-circuit before instance selection; 429 hard-boundary semantics unchanged
- **Permission extension**: 44th code `config:cache:write` (PermissionCodes + PermissionRuleRegistry URL rules + role templates)

#### Tests

- Added 49 (streaming write / read replay / bucketing / invalidation / three-part key / rate-limit short-circuit integration); **3225 tests all green**

---

### [2.9.9] - 2026-09-03 - Feature Release (Routing Intelligence-4: Response Cache P0)

#### Response cache (non-streaming exact match)

- **Full response cache**: identical requests (same tenant + service/model + canonical request body) reuse the cached response and **skip the downstream entirely** — lower latency and cost; stacks with the v2.9.0 prefix cache (KV-cache affinity, still hits the downstream for prefill savings)
- **P0 scope**: non-streaming chat + embedding + rerank (deterministic: chat requires temperature==0/null and n==1/null; embedding/rerank are naturally deterministic); image/TTS/STT binary excluded; streaming caching deferred to a later version
- **Components**: `ResponseCacheProperties` (`jairouter.response-cache`, off by default, opt-in) / `CacheStore` interface + `CaffeineCacheStore` (±10% TTL jitter against thundering herd) / `ResponseCacheService` facade (enabled short-circuit + deterministic gate) / `ResponseCacheKeyBuilder` (chat/embedding/rerank canonicalization)
- **Cache key**: `SHA-256(apiKeyId|user?|serviceType|model|canonical body)` — apiKeyId in the key prevents cross-tenant leaks; `user` optionally in the key (empty → apiKey granularity, zero API breakage); `cacheSalt` explicit bypass; no plaintext content in keys
- **Conversation semantics**: no sessionId — history travels fully in `messages`, so the key naturally distinguishes contexts; single-turn greetings hit frequently by design, staleness bounded by TTL
- **Wiring**: handler read (short-circuit after instance selection, service-level rate limiting not bypassed); NonStreamingRequestProcessor write (2xx deterministic responses only)
- **Metrics**: `jairouter_response_cache_hits_total / misses_total / hit_ratio` (tags service/model)
- **Hit semantics**: cache hits short-circuit before downstream execution (no call-history record, no token quota consumed — only the hit counter increments)
- **Docs**: new `configuration/response-cache.md` (zh/en)

#### Tests

- Added 45: KeyBuilder 12 / CaffeineCacheStore 6 / ResponseCacheService 8 / processor write 4 / metrics 3 / handler integration 13 (hit short-circuit / miss / disabled / streaming & temperature>0 bypass / tenant isolation / embedding·rerank / write-read loop); **3176 tests all green**; end-to-end smoke against a real DeepSeek downstream passed (hit / tenant isolation / metrics)

---

### [2.9.8] - 2026-09-02 - Feature Release (Web Menu RBAC Management + User/Permission Extension)

#### Data-driven permission system

- **43 permission codes**: `module:resource:action` scheme (overview/config×10/lb/cb/rl/callhistory/monitoring×5/tracing×3/security×4/system×2/ai/actuator); `PermissionCodes` constants + full list
- **4 role templates**: ADMIN (all 43) / OPERATOR (34: read+write minus system/security:manage/actuator) / USER (24: dashboard+config:read+lb/cb/rl+monitoring:read+tracing dashboard/search+playground) / VIEWER (23: read-only); `RolePermissionSeeder` seeds on startup (idempotent when table empty), stored in role_permissions
- **JWT permissions claim**: permission codes embedded in login JWT (no ROLE_ prefix); roles stay in the roles claim; preserved on refresh

#### Data-driven authorization

- **PermissionRuleRegistry** (36 URL→code rules) + **PermissionAuthorizationManager** (ReactiveAuthorizationManager: hit→check code; ADMIN bypass; no rule→fallback authenticated); wired into SecurityConfiguration `/api/**`
- Sync-returning controller authorization handled purely via URL rules (RBAC 500 rule: no method-level @PreAuthorize); ModelCallStats `hasAdminPermission` stub covered by URL rule
- **Contract fix**: `/api/security/jwt/accounts/**` now maps to `system:accounts:manage`

#### Management API & UI

- `GET /api/security/permissions` / `GET /api/security/permissions/roles` / `PUT /api/security/permissions/roles/{roleName}` (invalidateCache) / `GET /api/auth/permissions`
- **Permission management UI**: System → Permission Management (role dropdown + 43-code tree + save; prompts re-login for changes)
- **Menu re-grouping**: 11 groups → 8 groups / 34 items; data-driven menu.ts + usePermission filtering + route guard meta.permissions

#### Login chain fix

- **DB account fallback**: `AccountManager` authentication now supports Web-created DB accounts (YAML static accounts first, jwt_accounts table fallback; enabled=null treated as enabled, consistent with JwtAccountService)

#### Frontend fix

- Sidebar menu "stepped" background after scroll fixed (independent scroll region over fixed full-height gradient column)

#### Tests

- Added 50+: RolePermissionService/Seeder/PermissionAuthorizationManager (incl. URL matrix)/PermissionManagementController/JWT permissions claim/AccountManager (DB fallback, 13) etc.; **3131 tests all green**; permission smoke passed (ADMIN 200 / no-token 401 / USER·VIEWER 403 matrix)

#### Docs

- New `security/rbac-permissions.md` (zh/en): permission codes/role templates/workflow/management API/permission UI/menu & routes/upgrade notes

---

### [2.9.7] - 2026-09-01 - Feature Release (Routing Intelligence-3: Tag Routing)

#### Tag routing

- **Instance tags**: `ModelInstance` gains `Map<String,String> tags` (e.g. `gpu_type: a100` / `region: cn-north` / `tier: premium`), supported across the full YAML/API/persistence chain (ConfigConverterHelper / ModelInstanceConfiguration / ServiceInstanceEntity JSON column / ServiceInstanceManager)
- **TARGET_TAGS rule action**: new "tag routing" action that selects instances by tags (AND semantics — instance tags must contain every required key-value pair); `RuleDefinition.Action` gains a `tags` field
- **Request-level header selection**: `X-JAiRouter-Tags: key=value,key2=value2` (comma-separated, tolerant of whitespace/empty items) filters candidate instances by tags; rule TARGET_TAGS takes precedence over the header
- **Priority**: TARGET_INSTANCE lock > TARGET_TAGS > resource pool; empty candidates after tag filtering → 404; pools and auto-model are naturally unaffected by tags (pool members are explicitly listed)
- **Frontend**: instance management page gains a "tag configuration" key-value editor (mirrors the headers UI); rule form gains the TARGET_TAGS action with a tag editor; rule list shows action summaries

#### Fixes

- **Legacy DB upgrade compatibility**: `CompatibilitySchemaMigrator` registers the `service_instance.tags` column (CLOB, dialect-adapted) — fixes instance query 500 on legacy H2 DBs missing the column
- **Instance limiter identifier**: `RateLimitManager.generateInstanceKey` falls back `instanceId → name → baseUrl`, fixing null identifiers for instances without instance-id; metrics parsing splits on the first `:` to tolerate colons in names
- **Rate limiter monitor metrics**: `RateLimiterTracingWrapper` now forwards `getRemainingCapacity()`/`getUsageRatio()` — fixes usage ratio stuck at -100% (the tracing wrapper previously fell back to the interface default -1)
- **Base config**: added `instance-id` to all 9 instances in `model-services-base.yml` (removes the null-identifier root cause)
- **LB strategy dropdown**: fixed select width and option layout in StrategyConfig.vue (latency strategy label no longer touches its description); fallback list now includes latency
- **Rule template copy**: `RuleTemplateService.copyAction` handles TARGET_TAGS (prevents silent tag loss when copying future templates)

#### Tests

- Added: SelectInstanceOptimizerTest (9), ModelServiceRegistryTagRoutingIntegrationTest (10), ModelInstanceConfigurationTest (6), CompatibilitySchemaMigrator migration assertions (3), RateLimitManagerInstanceKeyTest (3), RateLimiterTracingWrapperTest (2); **3069 tests all green**

---

### [2.9.6] - 2026-08-30 - Feature Release (Routing Intelligence-2: Request-Level Failover)

#### Request-level failover

- **Instance switching on retry**: `BaseAdapter.processRequestWithRetry` reworked — on retryable error (connection / 5xx / timeout) the current instance joins the per-request failed blacklist (`baseUrl:path` key); a new instance is selected through the normal chain (health/circuit-breaker filter + LB strategy), replacing the old same-instance hammering
- **Blacklist isolation**: failed instances are not reselected within a request (`tryReselectInstance`, cap `failedKeys.size()+2` prevents infinite loops)
- **Safe fallback**: single-instance service / all-instances-failed / reselect exhausted → fall back to same-instance retry (existing behavior); 4xx non-retryable errors never switch; retry count stays bounded by `RetryPolicy`
- **Enabled by default**: no config needed (reselect passes null clientIp, LB degrades to non-IP-aware; sticky routing naturally bypassed during failover)
- Per-instance WebClient fetched by baseUrl (`getWebClientForInstance`)

#### Tests

- New `BaseAdapterFailoverTest` (5 cases: A-fails→B-succeeds / all-failed fallback / single-instance no-reselect / 4xx no-retry / reselect cap); **full suite 3034 tests green** (+5)

---

### [2.9.5] - 2026-08-30 - Feature Release (Knowledge-Base Governance)

#### Governance mechanism (docs 155 + innerdoc 165)

- **Toolset** `scripts/knowledge-governance/`: kg-scanner (inventory + SHA-256 + one-off classification), kg-duplicate-detector (SHA-256 exact + filename near), kg-staleness-detector (index drift / status conflict / version literal drift), kg-archive-mover (--plan/--execute archive, hard-guard knowledge-base/ & 16-版本发布/), kg-version-tracker (innerdoc/docs-versions.json + --regen-index)
- **Workflow** `.mimocode/skills/knowledge-governance/SKILL.md`: 5 steps (scan → LLM proposal → human approval → execute → index update), run every version release
- **CI enhancement**: `validate-nav-files.py` (mkdocs nav integrity) + docs-version-management.yml (nav check step + duplicate summary in issue)
- **First-run execution**: archived 61 files (H2×23/security×16/dev-guide×11/tracing×7 etc → `innerdoc/archive/`); 3 unique contents merged into knowledge-base (JPA migration / API-Key init fix / tracing verification); indexes rebuilt (README-INNERDOC/INDEX.json/00-索引, 105 files/18 categories); 1 status conflict fixed
- **SOP docs**: `docs/{zh,en}/development/knowledge-base-governance.md` (10 sections); created missing `docs/en/development/doc-maintenance.md` (fixed mkdocs strict-build risk)
- **docs fixes**: 8 doc version headers 2.6.11 → 2.9.5; roadmap current-stable v2.7.11 → v2.9.5

#### Tests

- Governance tools verified (165 files / 3 exact duplicate groups / 22 near clusters / index drift detected); full suite **3029 tests green** (no Java changes)

---

### [2.9.4] - 2026-08-30 - Feature Release (UI Design-System Refactor + RBAC Fix)

#### UI Design System

- **Design tokens**: new `src/styles/tokens.css` (40+ semantic `--ja-*` CSS vars: primary/sidebar/main-bg/text/border/radius/shadow/font/login-gradient/dashboard gradients, with `html.dark` overrides)
- **Element Plus overrides**: `src/styles/element-override.css` maps `--el-color-primary` family, `--el-bg-color`, `--el-fill-color-*`, `--el-text-color-*`, `--el-border-color-*`, shadows to tokens (light + dark)
- **Dark mode**: `src/composables/useTheme.ts` (isDark/toggleTheme/initTheme, localStorage persistence, follows system by default, synchronous init before mount to avoid flash); sun/moon toggle in the Layout header
- **Hardcoded color cleanup**: Layout.vue sidebar/active/main, Login.vue gradient, Dashboard.vue stat-card gradients and icon colors, index.html gradient → token vars (same look preserved)

#### RBAC Fix (500 regression)

- **Root cause**: under `@EnableReactiveMethodSecurity`, method-level `@PreAuthorize` on controllers with SYNCHRONOUS return types requires a Publisher return (Reactor Context); real requests threw 500 (auth OK, authorization interceptor crashed — hence 500, not 401)
- **Fix**: removed `@PreAuthorize` from `ApiCallHistoryController` / `CallHistoryConfigController` / `TracingSecurityController` (3 sync-return controllers); RBAC moved to `SecurityConfiguration` URL rules (`/api/call-history/**`, `/api/config/call-history/**`, `/api/config/tracing/security/**` → ADMIN)
- Verified against real requests: ADMIN 200 / no token 401; local dev DB manually patched with v2.9.2 columns (H2 `DATABASE_TO_UPPER=FALSE` breaks Hibernate ddl-auto update metadata matching)

#### Tests

- Updated `ApiCallHistoryControllerRbacTest` / `RecordLevelChangeAuditTest` (RBAC assertions now match URL-rule semantics); **full suite 3023 tests green**

---

### [2.9.3] - 2026-08-30 - Feature Release (Routing Intelligence-1: EWMA Latency-Aware Routing)

#### Latency-aware load balancing (`load-balance.type: latency`)

- **LatencyAwareLoadBalancer**: EWMA-based latency-aware strategy, weighted random by `1/(1+ewma)` (lower latency = higher probability); cold-start equal weight for fair exploration; failed calls update with a 30s penalty
- **Duration chain**: `LoadBalancer` gains durationMs hook overloads (default, zero change for the 6 existing strategies); `AdapterMetricsRecorder → ModelServiceRegistry → LoadBalancer` threads call duration; `StickyLoadBalancer` 3-arg passthrough (duration preserved under sticky wrapping)
- **Config**: `ewma-alpha` (default 0.2, global/service-level); `latency` registered in ComponentFactory; validators + DTO + merger/converter full-chain support; `/api/loadbalancer/strategies` includes latency
- Default strategy remains `random`; `type: latency` is opt-in — zero default behavior change

#### Tests

- New `LatencyAwareLoadBalancerTest` (EWMA convergence / selection distribution / cold start / failure penalty / concurrency), `ModelServiceRegistryDurationFlowTest` (duration flow); extended `StickyLoadBalancerTest`, `LoadBalancerManagementControllerTest`, `ConfigValidatorHelperTest`; **full suite 3024 tests green** (+16)

---

### [2.9.2] - 2026-08-30 - Feature Release (Record Governance)

#### Three Recording Levels

- **METADATA_ONLY (default)**: metadata only, no request/reply content stored
- **SUMMARY**: content desensitized via `SanitizationService` then truncated to summary columns
- **FULL**: complete request/reply content encrypted with AES-256-GCM (new `RecordContentCipher`; key from `JAIR_CALL_HISTORY_KEY` env var or auto-generated and persisted to `~/.jairouter/call-history.key`)
- New config: `jairouter.call-history.record-level` / `max-content-length` (default 64 KB) / `encryption-key-source`

#### Content Capture

- **Non-streaming**: request body (post-transform serialization) + raw downstream response body (pre-transform) captured, truncated at `maxContentLength`; new `AdapterMetricsRecorder.recordCompleteCall` overload carrying bodies
- **Streaming**: request serialized at entry + assembled text in `doOnComplete`; streaming call-history recording added (previously streaming did not write history)
- **Dedup fix**: `BaseAdapter` success path now updates stats only, avoiding double recording with the RequestProcessor (2 rows → 1 row per call)

#### Security

- **Full RBAC on call history**: all `ApiCallHistoryController` endpoints + new config endpoints `GET/PUT /api/config/call-history` are ADMIN-only
- **Latent gap fixed**: added `@EnableReactiveMethodSecurity` (previously `@PreAuthorize` was not enforced)
- **New endpoint** `GET /api/call-history/{id}/detail`: ADMIN can decrypt and view FULL records
- **Audit events**: `RECORD_LEVEL_CHANGE` (level change), `FULL_CONTENT_ACCESS` (decrypt access to FULL records)

#### Frontend

- Call-history page gains a record-level setting (radio: metadata-only / summary (desensitized) / full (encrypted))

#### Tests

- Full suite **3008 tests green** (0 failures / 0 errors, +55 new); new `RecordContentCipherTest`, `ApiCallHistoryServiceRecordLevelTest`, `ApiCallHistoryControllerRbacTest`, `RecordLevelChangeAuditTest` and more

---

### [2.9.1] - 2026-08-30 - Quality Closing

#### Pragmatic Large-File Splits

- **15 → 5 files > 500 lines** (5 highly-cohesive files pragmatically exempted): `TracingConfiguration` 608→307 (4 nested config classes extracted), `TracingEncryptionService` 543→477, `ApiKeyBatchService` 608→459, `CircuitBreakerTracingWrapper` 570→243, `DefaultMetricsCollector` 629→379, `ConfigurationService` 653→410 (instance management extracted to `InstanceConfigService`), `JwtBlacklistServiceImpl` 558→438, `ControllerTracingInterceptor` 595→237, `ExtendedSecurityAuditServiceImpl` 629→490, `NonStreamingRequestProcessor` 574→411
- 16 new top-level classes (plain POJO config classes / DTOs + plain helpers + `@Component`/`@Service` delegates); zero behavior change, full suite regression-free

#### Frontend

- **Resource-pool member instances now use a dropdown selector**: loads available instances by service type, dedupes already-selected items, no manual input, fallback display for deleted instances

#### Tests

- Full suite **2953 tests green** (0 failures / 0 errors); jacoco INSTRUCTION coverage **31%** (≥ 30% target met, 1175 classes)

---

### [2.9.0] - 2026-08-28 - Feature Release

#### LLM KV Cache Enhancement: Prefix-Cache-Friendly Gateway

- **Automatic tenant-affinity sticky routing**: new `StickyLoadBalancer` (consistent hashing over `apiKeyId|serviceType|modelName` → instance) + `AffinityKeyResolver` (prefers `apiKeyId`, falls back to `clientIp`) + `AffinityContextHolder` (ThreadLocal affinity-key propagation); `sticky.enabled` config-aware (auto-wraps when instances > 1); `affinityKeyScope` supports `tenant` / `tenant_model` (default includes modelName) granularity, resolved dynamically
- **Cache hit metrics**: parses DeepSeek-style `prompt_cache_hit_tokens` / `prompt_cache_miss_tokens` and OpenAI/vLLM-style `prompt_tokens_details.cached_tokens`; new `jairouter_cache_hit_tokens_total` / `cache_miss_tokens_total` counters + `jairouter_cache_hit_ratio` gauge (per adapter+instance, cumulative hitTotal/(hitTotal+missTotal))
- **Cache parameter passthrough**: `ChatDTO.Options` gains `prefixCacheHash` / `enablePrefixCaching`; `OpenAiRequestTransformer` extra_body whitelist allows vLLM prefix-cache params
- **Prefix hygiene guarantee**: regression tests assert byte-for-byte message-array passthrough (4- and 6-message sets); 5 tolerant cache-token parsing tests
- **Fixes**: StickyLoadBalancer concurrency safety (volatile snapshot + fingerprint cache instead of per-request hash-ring rebuild, removing TreeMap concurrent read/write risk and O(instances×150) recompute); cache_hit_ratio cumulative semantics; affinityKeyScope actually takes effect; `ApiKeyBatchServiceTest` expiration-stats midnight flake

#### Tests

- New: `StickyLoadBalancerTest`, `AffinityKeyResolverTest`, `CacheMetricsTest`, `CacheTokenParsingTest`, `OpenAiRequestTransformerTest` (regression), `StreamingRequestProcessorTest`; **full suite 2953 tests green**

---

### [2.8.9] - 2026-08-26 - Feature Release

#### Intelligent Routing: Resource Pools + auto-model

- **Resource pools**: a named set of instances of one service type, with a configurable strategy (`weighted-random` / `round-robin` / `least-connections` / `ip-hash` / `consistent-hash`) and per-member weights; configured via YAML (`model.pools`) + StoreManager persistence + CRUD API (`/api/config/pools`) + a web management page (Configuration → Resource Pools)
- **auto-model virtual model name**: requesting `model=auto-model` (or any pool name) automatically picks a healthy pool member to serve (health/circuit-breaker filter + pool weights + pool strategy); with no pool configured, `auto-model` falls back to all healthy instances of the service type; missing members (deleted instances) are skipped
- **Rule synergy**: a rule's `TARGET_MODEL` action can point to a pool name to pin the pool
- **Response echo**: after pool routing, the downstream request and (non-streaming) response `model` field is rewritten to the actual serving instance model (streaming outbound request rewritten too; streaming response echo deferred)
- **Fix**: `ApiKeyBatchServiceTest` expiration-stats time-boundary flake (`now+2h` crossing midnight misclassified)

#### Tests

- New: `PoolSelectorTest` (POOL-001~007), `PoolPersistenceServiceTest` (POOL-PERSIST-001~008), `PoolConfigControllerTest` (POOL-API-001~013), `ModelServiceRegistryRuleIntegrationTest` pool routing (INTEG-018~021); **full suite 2909 tests green**

---

### [2.8.8] - 2026-08-26 - Feature Release

#### Rate-Limiting Capability Completion

- **Service-level rate limiting on the hot path**: the request chain now runs a service-level rate-limit check (exactly once per request, zero overhead without config); exceeding it returns `429 Too Many Requests`; instance-level keeps its "try the next instance" semantics
- **Dynamic per-service rate-limit config made real**: `PUT /api/services/{serviceType}/ratelimit` changed from an empty stub to persist (config store `model-router-config`) + hot-apply (`RateLimitManager`); GET returns the canonical format (`enabled/algorithm/capacity/rate/scope/key`); when enabled, `capacity`/`rate` are required and must be > 0; config **re-applies automatically on restart**; the service management edit dialog is wired to this endpoint
- **RATE_LIMIT rule action**: the rule engine gains a rule-level limiting action (independent limiter per rule ID, fired at the same decision point as hit counting — never double-executed); requests over the limit get 429; deleting a rule or changing its action cleans up the limiter; a new "Rate Limit Protection" preset template is added (6 → 7 templates, pre-filling the limit params when creating from template); dry-run output includes the limit params
- **Fixes**: stale assertion in the API call-history statistics test (service switched to separate range queries but the test was not updated); dev-mode `VITE_API_BASE_URL` corrected to `/api` so the dev proxy reaches the backend

#### Tests

- New/updated: ServiceRateLimitControllerTest (RL-001~008), ModelServiceRegistryRuleIntegrationTest (INTEG-014~017), RuleConfigControllerTest (RULEC-029~034), RateLimiterTest (rule-level, 3 cases), RuleTemplateServiceTest (rate-limit template), RuleTemplateControllerTest (7 templates); **full suite 2876 tests green** (including the fixed ApiCallHistoryServiceTest)

---

### [2.8.7] - 2026-08-25 - Feature Release

#### Rule Engine Trio

- **Rule hit statistics**: hits are counted at the decision-application point (no double counting; dry-run excluded); new Prometheus metric `jairouter_rule_hits_total` (tags: ruleId/actionType) + `GET /api/config/rules/stats` aggregation endpoint; the rule list page adds a "hits" column with refresh
- **Priority drag-and-drop**: rules can be reordered by drag (sortablejs), committing priorities in row order; `PUT /priority` now skips unknown ids (YAML rules no longer 404) and returns `{updated, skipped}`; rules expose a `source` field (YAML/PERSISTED), YAML rules show a badge and cannot be dragged
- **Scenario templates**: 6 built-in rule templates (canary release / tenant isolation / model rewrite / weight split / adapter switch / VIP instance pin); `GET /api/config/rules/templates` + `POST /{id}/create`; a "Create from template" wizard pre-fills the rule form as a draft before saving

#### Tests

- RuleConfigControllerTest extended (RULEC-026~028 for stats); new RuleStatsServiceTest, RuleTemplateServiceTest, RuleTemplateControllerTest; all rule-related tests pass; Checkstyle 0 violations

---

### [2.8.6] - 2026-08-25 - Enhancement Release

#### Rule Engine Usability

- **Action/condition value dropdowns**: action targets are selected from type-aware dropdowns (model name / instance / adapter, searchable with custom input; LB strategy is a fixed 5-value select); condition values support model-name / service-type / common-header dropdowns with autocomplete; options refresh when the service type changes
- **Rule simulation test (dry-run)**: `POST /api/config/rules/validate` verifies rule matching with a sample request (modelName/IP/headers), read-only; the Web form includes a built-in 「Simulate Test」 panel
- **Fix**: case-insensitive `serviceType` matching (`imgGen`/`imgEdit` camelCase enum values now resolve correctly)

#### Tests

- RuleConfigControllerTest extended (incl. RULEC-025); all rule-engine tests pass; Checkstyle 0 violations

---

### [2.8.5] - 2026-08-23 - Feature Release

#### Rule Engine (Visual Conditional Routing)

Implement visual routing rule configuration so users can configure condition-based smart routing from the Web console **without writing code**:

- **Conditional routing rules**: 5 match condition types (model name / service type / request header / client IP / weight) and 5 operators (equals / contains / starts-with / regex / CIDR match); matched requests execute a preset action
- **Action types**: TARGET_MODEL (model rewrite), TARGET_INSTANCE (pin instance), TARGET_ADAPTER (switch adapter), LB_STRATEGY (load-balancing strategy override)
- **Rule management API**: `/api/config/rules` full CRUD + enable/disable + priority batch update
- **Rule persistence**: StoreManager-backed persistence, auto-recovery on restart, YAML-first merge
- **Frontend visual configuration**: rule management page + rule form dialog (condition editing / action config)
- **Docs overhaul**: new routing-rule configuration doc, docs structure reorganization

#### Tests

- All rule-engine related test cases pass; Checkstyle 0 violations

---

### [2.8.4] - 2026-08-15 - Feature Release

#### Plugin System (Custom Adapter Framework)

Implement the "plugin system" so users can create, test, and manage custom adapters from the Web console **without writing code**:

- **Adapter Template System**: 13 built-in templates (DeepSeek/Zhipu GLM/Moonshot Kimi/Baichuan/Qwen/MiniMax/01.AI Yi/StepFun/SiliconFlow/Groq/OpenRouter/Together AI/Local Ollama)
- **Adapter Test API**: PING connectivity test + CHAT conversation test (independent 10s timeout, API Key never persisted)
- **Enhanced Frontend Wizard**: 4-step configuration wizard (template selection/basic config/advanced config/test connection) + template cards + test panel
- **Adapter Definition Persistence**: StoreManager-backed persistence, auto-recovery on restart, YAML-first merge strategy

#### New Components

- `AdapterTemplateService`: template service (13 built-in templates)
- `AdapterTestService`: adapter connectivity test service
- `AdapterDefinitionPersistenceService`: adapter definition persistence service
- `AdapterTemplateController` / `AdapterTestController`: template & test REST APIs

#### Tests

- 49 new test cases (TDD-first), all passing; Checkstyle 0 violations

---

### [2.8.3] - 2026-07-15 - Feature Release

#### Gemini Adapter + Adapter Config Enhancements

- **Gemini Adapter**: added Google Gemini adapter support
- **adapter-config phases 1-3**: OpenAI-compatible adapter config, Ollama-compatible adapter config, inheritance + override mode
- **Test coverage improvements**: ErrorResponseBuilder (15 cases), StreamingRequestProcessor (14 cases), NonStreamingRequestProcessor (11 cases), Health module (0% → 68-71%)

---

### [2.8.2] - 2026-07-17 - Code Quality

- Checkstyle cleanup: fixed 11 warnings

---

### [2.8.1] - 2026-07-16 - Code Quality

- Checkstyle cleanup: fixed 66 warnings

---

### [2.8.0] - 2026-07-15 - Feature Release

#### Anthropic Claude Adapter

Added Anthropic Claude adapter support, enabling JAiRouter to serve as a unified gateway for Claude API workloads alongside existing OpenAI-compatible backends.

- **ClaudeAdapter**: Claude adapter implementation (+295 lines)
- **ClaudeAdapterTest**: adapter tests (+404 lines, covering request transformation, response parsing, error handling)
- **Documentation cleanup & config examples**: added Claude adapter configuration examples

---

### [2.7.6] - 2026-06-30 - Feature Release

#### API Key Quota Management

Added comprehensive quota management features for API Keys:

- **Daily Token Limit**: Track and limit daily Token usage per API Key
- **Rate Limiting**: Sliding window algorithm for per-minute request limiting
- **Alert Thresholds**: Configurable usage percentage thresholds for alerts
- **Automatic Reset**: Quota counters reset daily at midnight

#### Bug Fixes

- **API Key Serialization**: Fixed `@JsonProperty(access = WRITE_ONLY)` preventing `keyHash` from being serialized to database
- **Token Usage Tracking**: Improved Token usage tracking for streaming and non-streaming requests

#### New Components

- `ApiKeyQuotaService`: Quota checking and alert service
- `TokenBucketRateLimiter`: Sliding window rate limiter
- `ApiKeyQuotaCleanupScheduler`: Scheduled cleanup of expired quota data

#### Database Changes

Added quota-related fields to `api_keys` table:
- `daily_token_limit`: Daily Token usage limit
- `rate_limit_per_minute`: Requests per minute limit
- `quota_alert_threshold`: Alert threshold percentage
- `today_token_usage`: Current day Token usage
- `today_request_count`: Current day request count
- `last_reset_time`: Last quota reset time

---

### [2.7.7] - 2026-07-10 - Feature Release

#### ExceptionEvent Collection Fixes

Fixed multiple issues in the exception event collection pipeline:

- **Bean conflict fix**: Resolved `ExceptionEventService` bean initialization conflict
- **Error degradation optimization**: Exception event collection failure no longer affects the main flow
- **Persistence chain fix**: Ensured exception events are correctly written to the database

#### API Key Service-Level Permission Checks

- **Service-level permissions**: API Keys now support fine-grained permission control by service type (Chat/Embedding/Rerank, etc.)
- **Frontend permission fixes**: Fixed permission management page display and interaction issues

---

### [2.7.8] - 2026-07-10 - Feature Release

#### Request Call History Persistence

Added a complete API call history recording feature:

- **Call record storage**: Records detailed information for each API call (model, instance, duration, status, etc.)
- **Query and statistics**: Supports querying and statistics by time range, model, service type, and other dimensions
- **Frontend dashboard**: New call history visualization page with trend charts and detail tables
- **Exception monitoring enhancement**: Exception management page adds business fields and frontend filtering

#### New Components

- `ApiCallHistoryService`: Call history recording service
- `ApiCallHistoryController`: Call history REST API
- `CallHistoryDashboard`: Frontend call history dashboard

---

### [2.5.15] - 2026-05-11 - Stable Release

#### Large Class Refactoring Complete

This release completed refactoring of 4 oversized classes, reducing 2011 lines of code (-62%).

| File | Original Lines | Final Lines | Reduction | Target |
|------|----------------|-------------|-----------|--------|
| BaseAdapter | 1386 | 416 | -70% | 600 ✅ |
| TracingService | 764 | 483 | -37% | 400 ✅ |
| DefaultStructuredLogger | 945 | 365 | -61% | 400 ✅ |
| ConfigVersionManager | 746 | 387 | -48% | 400 ✅ |

#### New Components (12)

- ConfigComparator, SpanAttributeHelper, ServiceNameResolver
- RequestLogBuilder, ResponseLogBuilder, BackendCallLogBuilder
- ErrorLogBuilder, SystemEventLogBuilder, VersionValidator
- VersionMetadataManager, VersionSyncService, ModelUtils

#### Quality Checks

- Checkstyle: ✅ Passed
- SpotBugs: ✅ Passed
- Tests: 971 passed ✅

---

### [1.7.3] - 2026-04-14

#### Bug Fixes
- **Playground Chat Streaming Response Fix**: Fixed duplicate AI response messages during streaming
  - Issue: AI responses appeared twice during streaming
  - Cause: Incorrect `displayMessages` filtering logic in `MessageList.vue`
  - Fix: Always filter the last assistant message during streaming, displayed by additional `MessageBubble` component

#### Improvements
- **Port Configuration Restoration**: Server port restored to default `8080`, consistent with documentation

#### Technical Improvements
- Updated frontend static resource build artifacts

---

### [1.7.2] - 2026-04-14

#### New Features
- **Playground Component Refactoring**: Major refactoring of Playground module with component-based architecture
  - Chat Module: `ChatContainer`, `ChatConfigPanel`, `MessageInput`, `MessageList`
  - Audio Module: `AudioContainer`, `TtsPanel`, `SttPanel`
  - Image Module: `ImageContainer`, `ImageGeneratePanel`, `ImageEditPanel`
  - Embedding Module: `EmbeddingContainer`
  - Rerank Module: `RerankContainer`
  - Common Components: `MessageBubble`, `MarkdownRenderer`, `CodeBlock`, `ModelSelector`, `ServiceLayout`, `LoadingIndicator`
- **New Composables**:
  - `useChatSession`: Chat session management (localStorage persistence)
  - `useMarkdown`: Markdown rendering handling
  - `useStreaming`: SSE streaming response processing

#### Improvements & Optimizations
- **Health Check SSE Controller Optimization**: Optimized `HealthStatusSseController` implementation
- **Instance Management Extension**: Added field support, extended `ServiceInstanceDTO` and entity classes
- **Adapter Base Class Adjustment**: Unified adapter base class handling logic
- **Frontend Routing and Layout Optimization**: Optimized routing configuration and Layout component

#### New Files
- `frontend/src/views/playground/components/` - 18 component files
- `frontend/src/views/playground/composables/` - 4 composable files
- `src/main/resources/db/migration/V3__add_adapter_headers_fields.sql`

---

### [1.7.1] - 2026-04-13

#### Bug Fixes
- **Tracing Fixes**:
  - Fixed `TracingWebFilter` duplicate `traceId` creation issue
  - Fixed `TraceQueryService` `spanCount` display error in `recentTraces` merge
  - Fixed `TracingService` `serviceName` classification, frontend route correctly identified as 'front'
- **Frontend Routing Fix**: Fixed frontend routing path error (`/admin/admin/tracing` -> `/admin/tracing`)

#### Improvements & Optimizations
- **ControllerTracingInterceptor Optimization**: Optimized child Span synchronous recording logic
- **Table Layout Optimization**: Table column width using `min-width` for adaptive filling

#### New Features
- **TraceDetail Component**: Added trace detail display component
- **Tracing Dashboard Page**: Added tracing dashboard page

#### New Files
- `frontend/src/views/tracing/Dashboard.vue`
- `frontend/src/views/tracing/components/TraceDetail.vue`
- `docs/zh/development/tracing-full-chain-design.md`

---

### [1.7.0] - 2026-04-10

#### New Features
- **Security Blacklist Management**: New security blacklist management feature, supporting IP/user/token blacklists
- **Enhanced Audit Logs**: Enhanced audit log query and display functionality with advanced search and statistics
- **JWT Account Status Toggle**: Implement account enable/disable status toggle functionality

#### Improvements & Optimizations
- **JWT Account Management**: Fixed password validation issue during editing, optimized account management interface
- **Frontend Table Optimization**: Table columns use adaptive width (min-width), added statistics cards and search functionality
- **Configuration Management Simplification**: Removed unimplemented version management features, simplified interface

#### Bug Fixes
- Fixed password validation issue when editing JWT accounts
- Fixed data display issue on account management page

#### Technical Improvements
- Added `enabled` field to `CreateJwtAccountRequest`
- Implemented `toggleAccountStatus` method in `JwtAccountService`
- Added `SecurityBlacklistController` and related entity classes
- Cleaned up unused frontend code and type definitions

---

### [1.6.2] - 2026-04-08

#### New Features
- **API Key Batch Import/Export**: Support batch import/export of API Keys
  - Added export endpoint `GET /api/auth/api-keys/export`
  - Added import endpoint `POST /api/auth/api-keys/import`
  - Support MERGE/REPLACE import modes
- **API Key Rotation**: Support automatic key rotation mechanism
  - Configure `rotationPeriodDays` to set rotation period
  - Added `ApiKeyRotationScheduler` for automatic rotation execution
- **Expired Key Auto Cleanup**: Added `ApiKeyExpirationScheduler` to automatically disable expired keys

#### Improvements & Optimizations
- **Creator Information Recording**: Record `createdBy` and `creatorIpAddress` when creating API Keys
- **Key Usage Statistics Persistence**: Usage statistics persisted via `saveApiKeysToStore()`

#### New Files
- `ApiKeyBatchExportVO.java`
- `ApiKeyBatchImportRequest.java`
- `ApiKeyBatchImportResult.java`
- `ApiKeyRotationScheduler.java`
- `ApiKeyExpirationScheduler.java`

---

### [1.6.1] - 2026-04-06

#### Security Fixes (P0)
- **API Key Hashed Storage**: API Keys stored using SHA-256 + salt hashing, replacing plaintext storage
- **Admin API Rate Limiting**: Added rate limiting (30/min, 100/hour, 10 create/hour)

#### New Features
- **IP Whitelist**: Support IP whitelist functionality (`allowedIpAddresses`)
- **Daily Request Limit**: Support daily request limit functionality (`dailyRequestLimit`)
- **Key Reset Interface**: Added key reset interface `/api/auth/api-keys/{keyId}/reset`

#### Improvements & Optimizations
- **Frontend Strong Typing**: Use strongly typed DTO/VO instead of Map data passing
- **Table Layout Optimization**: Optimized table layout and horizontal scroll support

#### New Files
- `ApiKeyHashUtil.java` - SHA-256 hash utility class
- `AdminApiRateLimiter.java` - Admin API rate limiting filter
- `ApiKeyVO/ApiKeyCreationVO/ApiKeyListVO/ApiKeyCreateRequest/ApiKeyUpdateRequest` - Strongly typed DTOs

---

### [1.6.0] - 2026-04-04

#### Breaking Changes
- **Removed Configuration Merge Feature**: Removed AutoMergeService and AutoMergeController
- **Removed Related Entity Classes**: Removed MergeResult and 5 related entity classes
- **Removed Frontend Page**: Removed ConfigMergeManagement.vue page and related API

#### Improvements & Optimizations
- **Configuration Version Management Optimization**: Simplified version management interface, retained core version switching functionality
- **Log Configuration Optimization**: Optimized logback-spring.xml configuration
- **Documentation Update**: Removed configuration merge related content

#### Retained Features
- `ConfigMergeService`: Core configuration retrieval and merge functionality
- `SecurityConfigMergeService`: Security configuration merge service

---

### [1.5.7] - 2026-04-02

#### New Features
- **JWT Account Initialization**: JWT accounts auto-initialized from YAML configuration to database
- **Account Management API Optimization**: Use standard RouterResponse response format

#### Bug Fixes
- Fixed JWT accounts not being initialized to database on system startup
- Fixed account management page unable to display data
- Fixed API path mismatch with frontend (`/api/admin/accounts` -> `/api/security/jwt/accounts`)

#### New Files
- `JwtAccountProperties.java` - Maps YAML account configuration
- `JwtConfig.accounts` field - Supports account list configuration

---

### [1.5.6] - 2026-03-30

#### New Features
- **Instance-level Rate Limiter Independent Storage**: Added `instance_rate_limit` table for instance rate limiter configuration
- **Instance-level Circuit Breaker Independent Storage**: Added `instance_circuit_breaker` table for instance circuit breaker configuration
- **Independent Configuration API**: Added independent rate limiter/circuit breaker configuration API endpoints
- **Strongly Typed DTO**: Use strongly typed DTO instead of Map data passing

#### API Changes
- `GET/PUT /api/config/instance/{type}/{id}/rate-limit`
- `GET/PUT /api/config/instance/{type}/{id}/circuit-breaker`

#### New Files
- `InstanceRateLimitEntity/InstanceCircuitBreakerEntity` - Entity classes
- `InstanceRateLimitRepository/InstanceCircuitBreakerRepository` - Repositories
- `InstanceRateLimitDTO/InstanceCircuitBreakerDTO` - DTO classes

#### Improvements & Optimizations
- `build-and-deploy.sh` script automatically cleans old compiled files

---

### [1.5.2] - 2026-03-20

#### New Features
- **JPA Migration Complete**: Completed aggressive migration from R2DBC to JPA
- **DTO Structure Optimization**: All core functions restored and optimized to DTO structure

#### Bug Fixes
- Fixed compilation errors during JPA migration
- Fixed service configuration function restoration

---

### [1.4.6] - 2026-03-10

#### Bug Fixes
- Fixed frontend independent configuration functionality
- Fixed frontend independent rate limiter and circuit breaker configuration functionality
- Fixed data return completeness issue
- Fixed `buildInstanceMap` and `convertToVO` methods

---

### [1.4.4] - 2026-03-31

#### Bug Fixes
- Fixed frontend instance management page data format issue
- Optimized data display logic

---

### [1.4.3] - 2026-03-25

#### Bug Fixes
- Fixed service type validation and exception handling logic
- Improved error messages

---

### [1.4.2] - 2026-03-25

#### New Features
- **Adapter Refactoring Plan**: Created adapter refactoring plan documentation for future architecture optimization

---

### [1.4.1] - 2026-03-24

#### New Features
- **Value Object Pattern**: Introduced InstanceId value object for improved code type safety

---

### [1.4.0] - 2026-03-24

#### Bug Fixes
- Gracefully fixed ConfigMergeService blocking call warning
- Optimized reactive programming model

---

### [1.2.5] - 2025-11-26

#### Improvements
- Merged remote branch updates
- Code synchronization and stability improvements

---

### [1.1.2] - 2025-10-30

#### Improvements
- Merged remote branch updates
- Code stability improvements

---

### [1.1.1] - 2025-10-28

#### Improvements
- **Frontend Routing Optimization**: Improved routing and authentication flow
- Code refactoring and cleanup

---

### [1.1.0] - 2025-10-28

#### Improvements
- Merged remote branch updates
- Feature stability improvements

---

### [1.0.0] - 2025-10-16

#### New Features
- **First Official Release**: JAiRouter project first official release version
- Basic gateway functionality
- Core adapter support

---

### [0.9.2] - 2025-09-30

#### New Features
- **ApiKey Model Unification**: Merged ApiKeyInfo and ApiKeyProperties into unified ApiKey model

---

### [0.9.1] - 2025-09-12

#### Bug Fixes
- Fixed merge errors
- Code stability improvements

---

### [0.9.0] - 2025-09-10

#### New Features
- **Web Console Architecture**: Added Web Console architecture design documentation
- Frontend management console planning

---

### [0.8.2] - 2025-09-05

#### Improvements
- Merged remote branch updates
- Code synchronization

---

### [0.8.1] - 2025-09-03

#### Improvements
- Updated project version number
- Version management standardization

---

### [0.7.3] - 2025-08-27

#### New Features
- **JWT Authentication**: Implemented JWT authentication and user management functionality
- Security module basic functionality

---

### [0.7.2] - 2025-08-27

#### New Features
- **Distributed Tracing Documentation**: Added distributed tracing system documentation

---

### [0.7.1] - 2025-08-27

#### New Features
- **Documentation Optimization**: Integrated Google Ads and optimized documentation styling

---

### [0.7.0] - 2025-08-22

#### New Features
- **Slow Query Alerts**: Added slow query alert functionality
- Monitoring module enhancement

---

### [0.6.1] - 2025-08-19

#### New Features
- **Internationalization Support**: Added internationalization and code compression support
- Documentation system enhancement

---

### [0.6.0] - 2025-08-18

#### New Features
- **Security Authentication**: Implemented API Key and JWT authentication functionality
- Security module core functionality

---

### [0.5.0] - 2025-08-18

#### New Features
- **Documentation Management**: Refactored documentation management workflow with unified management script
- Documentation system refactoring

---

### [0.4.0] - 2025-08-15

#### New Features
- **Prometheus Alert Rules**: Added Prometheus alert rules guide and configuration
- Added ALERT_RULES_GUIDE.md file
- Added alertmanager.yml configuration
- Created docker-compose-monitoring.yml monitoring stack configuration

---

### [0.3.2] - 2025-08-20

#### New Features
- **Monitoring Integration**: Complete Prometheus + Grafana monitoring stack
- **Performance Metrics**: Added collection of business and infrastructure metrics
- **Alert Rules**: Pre-configured alert rules and notification mechanisms
- **Monitoring Dashboard**: Professional Grafana dashboard templates

#### Improvements & Optimizations
- **Metrics Optimization**: Optimized metrics collection performance to reduce impact on main business
- **Memory Management**: Improved memory usage and cleanup mechanisms for metric data
- **Configuration Simplification**: Simplified monitoring-related configuration parameters

#### Bug Fixes
- Fixed inaccurate monitoring metrics under high concurrency
- Resolved memory leak issues after long-term operation
- Fixed Prometheus metrics format compatibility issues

#### Technical Debt
- Refactored monitoring module code structure
- Improved unit test coverage
- Optimized build and deployment processes

---

### [0.3.1] - 2025-08-15

#### New Features
- **China Accelerated Build**: Docker builds optimized specifically for Chinese users
- **Alibaba Cloud Mirror**: Using Alibaba Cloud Maven mirror to accelerate dependency downloads
- **Build Script**: Added `docker-build-china.sh` build script
- **Maven Profile**: Added china profile support

#### Improvements & Optimizations
- **Build Speed**: Build speed for Chinese users improved by 5-10 times
- **Network Optimization**: Optimized network connections and timeout configurations
- **Documentation Enhancement**: Added China-specific build guides

#### Bug Fixes
- Fixed dependency download timeout issues in Chinese network environments
- Resolved unstable Maven repository connection issues
- Fixed network errors during Docker builds

---

### [0.3.0] - 2025-08-14

#### New Features
- **Docker Containerization**: Complete Docker deployment support
- **Multi-environment Deployment**: Support for development, testing, and production environment configurations
- **Docker Compose**: Provided complete container orchestration configuration
- **Health Check**: Container-level health check mechanism
- **Monitoring Integration**: Basic monitoring metrics exposure

#### Improvements & Optimizations
- **Image Optimization**: Multi-stage builds, production image approximately 200MB
- **Security Hardening**: Running as non-root user, principle of least privilege
- **Performance Tuning**: JVM parameter optimization in container environments
- **Log Management**: Log collection and rotation in containerized environments

#### Bug Fixes
- Fixed configuration file path issues in container environments
- Resolved configuration loss after container restarts
- Fixed network communication issues between containers

#### Breaking Changes
- Default configuration file path changed from `./config` to `/app/config`
- Environment variable naming convention adjusted

---

### [0.2.1] - 2025-08-12

#### New Features
- **Scheduled Cleanup Task**: Automatic cleanup of inactive rate limiters to prevent memory leaks
- **Memory Optimization**: Improved memory usage patterns to reduce GC pressure
- **Enhanced Client IP Rate Limiting**: More precise client IP identification and rate limiting
- **Automatic Configuration File Merging**: Support for intelligent merging of multi-version configuration files

#### Improvements & Optimizations
- **Performance Improvement**: Rate limiter performance optimization to reduce lock contention
- **Enhanced Monitoring**: Added monitoring metrics for memory usage and cleanup tasks
- **Log Optimization**: Improved log format and performance
- **Error Handling**: Better exception handling and error recovery mechanisms

#### Bug Fixes
- Fixed memory leak issues after long-term operation
- Resolved rate limiter race conditions in high-concurrency scenarios
- Fixed thread safety issues during configuration hot updates
- Resolved client IP acquisition issues in proxy environments

#### Technical Improvements
- Refactored rate limiter cleanup mechanism
- Improved unit test coverage to 85%
- Optimized code quality check rules

---

### [0.2.0] - 2024-08-11

#### New Features
- **Rate Limiting Mechanism**: Support for Token Bucket, Leaky Bucket, Sliding Window, and Warm Up rate limiting algorithms
- **Circuit Breaker**: Implemented circuit breaker pattern with support for failure thresholds, recovery detection, and fallback strategies
- **Fallback Strategies**: Support for default responses and cache fallback
- **Configuration Persistence**: Support for both in-memory and file storage backends
- **Dynamic Configuration Updates**: Runtime updates for service instances, weights, rate limiting, and circuit breaking configurations

#### Improvements & Optimizations
- **Performance Optimization**: Reactive programming model supporting high-concurrency processing
- **Configuration Management**: Automatic configuration file merging and version management
- **Error Handling**: Comprehensive exception handling and error recovery mechanisms
- **Monitoring Metrics**: Added rate limiting and circuit breaking related monitoring metrics

#### Bug Fixes
- Fixed thread safety issues in load balancer during instance changes
- Resolved data consistency issues during configuration updates
- Fixed memory leak issues in high-concurrency scenarios

#### API Changes
- Added dynamic configuration management API (`/api/config/instance/*`)
- Added configuration file merging API (`/api/config/merge/*`)
- Extended health check API to include more status information

---

### [0.1.0] - 2025-08-04

#### New Features
- **Basic Gateway**: Unified `/v1/*` API gateway supporting OpenAI-compatible format
- **Service Type Support**: Chat, Embedding, Rerank, TTS, STT, Image Generation, Image Editing
- **Adapter Pattern**: Support for GPUStack, Ollama, VLLM, Xinference, LocalAI, and OpenAI adapters
- **Load Balancing**: Implemented Random, Round Robin, Least Connections, and IP Hash strategies
- **Health Check**: Independent status interface per service, automatic removal of unavailable instances
- **Configuration Management**: Static configuration support based on YAML

#### Technical Features
- **Spring Boot 3.5.x**: Based on the latest Spring Boot framework
- **Reactive Programming**: Using Spring WebFlux and Reactor Core
- **Code Quality**: Integrated Checkstyle, SpotBugs, JaCoCo code quality tools
- **API Documentation**: Automatically generated API documentation using SpringDoc OpenAPI
- **Unit Testing**: Unit tests for core functions including load balancing and health checks

#### Project Structure
- Established clear modular architecture
- Defined unified coding standards and best practices
- Established complete build and testing processes

---

## Upgrade Guide

### Upgrading from 0.3.1 to 0.3.2

#### Configuration Changes
```yaml
# New monitoring configuration
monitoring:
  metrics:
    enabled: true
    categories:
      - system
      - business
      - infrastructure
```

#### Deployment Changes
- Added Prometheus and Grafana containers
- Updated `docker-compose.yml` configuration
- Imported new Grafana dashboards

#### Notes
- Monitoring functionality is enabled by default, which may add slight performance overhead
- New monitoring endpoints require corresponding network configuration

### Upgrading from 0.2.1 to 0.3.0

#### Breaking Changes
- Configuration file path change: `./config` → `/app/config`
- Environment variable naming adjustment

#### Migration Steps
1. Update configuration file paths
2. Adjust environment variable names
3. Update deployment scripts and container configurations

### Upgrading from 0.1.0 to 0.2.0

#### New Dependencies
- No additional dependencies required, all features are built-in

#### Configuration Extensions
```yaml
# New rate limiting configuration
model:
  services:
    chat:
      rate-limit:
        type: token-bucket
        capacity: 100
        refill-rate: 10

# New circuit breaker configuration
      circuit-breaker:
        failure-threshold: 5
        recovery-timeout: 30s
        success-threshold: 3
```

## Known Issues

### Current Version (0.3.2)
- In extremely high concurrency scenarios (>10k RPS), monitoring metrics may experience slight delays
- Docker containers may experience slow DNS resolution in certain network environments

### Historical Issues
- ~~0.3.1: Build timeouts in Chinese network environments~~ (Fixed)
- ~~0.2.1: Memory leaks after long-term operation~~ (Fixed)
- ~~0.2.0: Race conditions during configuration updates in high-concurrency scenarios~~ (Fixed)

## Contributors

Thank you to all developers who have contributed to the JAiRouter project:

- **Core Team**: Responsible for architecture design and core feature development
- **Community Contributors**: Provided feature suggestions, bug reports, and code contributions
- **Documentation Team**: Improved project documentation and user guides
- **Testing Team**: Conducted functional testing and performance verification

## Feedback and Suggestions

If you encounter issues or have improvement suggestions during usage, please feel free to provide feedback through the following channels:

- **GitHub Issues**: [Submit issue report](https://github.com/Lincoln-cn/JAiRouter/issues)
- **GitHub Discussions**: [Participate in discussions](https://github.com/Lincoln-cn/JAiRouter/discussions)
- **Email Contact**: jairouter@example.com

We value every piece of feedback and will respond and address them promptly.
