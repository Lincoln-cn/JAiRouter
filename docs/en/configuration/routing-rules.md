# Routing Rules Configuration

<!-- 版本信息 -->
> **Doc Version**: 1.0.1
> **Last Updated**: 2026-08-25
> **Git Commit**: f8a2eebe
> **Author**: Lincoln
<!-- /版本信息 -->

## Overview

JAiRouter provides a **rule engine** (v2.8.5) that enables conditional routing rules configured via the Web console or YAML. Route requests flexibly by model name, request headers, client IP, and more — without writing code.

The rule engine evaluates on **every request**: rules are matched by priority (highest first) and the first hit takes effect. When no rule matches, the original routing logic runs unchanged — behavior is **identical to a deployment without the rule engine**.

## Use Cases

| Scenario | Example |
|----------|---------|
| Canary release | Route 10% of traffic to a new model by client IP |
| Tenant/channel isolation | Route by `x-tenant` header to different instance groups |
| Source restriction | Internal IPs (CIDR) go to dedicated instances |
| Model name rewrite | Requests for `gpt-4` actually route to `claude-3` |
| Instance pinning | Pin certain requests to a specific instance |
| Adapter switching | Switch OpenAI/Ollama adapters by request header |
| Weighted split | Same request consistently hits the same rule (IP+model hash) |

## Matching Semantics

### Condition Combination

- **AND within a rule**: all conditions must match
- **OR across rules**: matched by `priority` descending, **first match wins**

### Rule Fields

| Field | Description |
|-------|-------------|
| `id` | Unique identifier (auto-generated UUID) |
| `name` | Rule name (required) |
| `enabled` | Enabled flag, default `true`; disabled rules are skipped |
| `priority` | Priority, higher matches first (0-9999) |
| `conditions` | Condition list (all must match) |
| `action` | Action to execute when matched |

### Condition Types (type)

| Type | Description | Example value |
|------|-------------|---------------|
| `MODEL_NAME` | Request model name | `gpt-4` |
| `SERVICE_TYPE` | Service type (chat/embedding/rerank/tts/stt/imgGen/imgEdit) | `chat` |
| `HEADER` | Request header (requires `field` = header name) | `vllm` |
| `CLIENT_IP` | Client IP | `10.0.0.0/8` |
| `WEIGHT` | Weighted split (0-100 percent) | `50` |

### Operators (operator)

| Operator | Description | Applicable conditions |
|----------|-------------|----------------------|
| `EQUALS` | Equal (case-insensitive) | All |
| `CONTAINS` | Contains | MODEL_NAME/HEADER/CLIENT_IP |
| `STARTS_WITH` | Prefix match | MODEL_NAME/HEADER/CLIENT_IP |
| `REGEX` | Regex partial match (find semantics) | MODEL_NAME/HEADER |
| `CIDR_MATCH` | CIDR match, e.g. `192.168.1.0/24` | CLIENT_IP only |

> **WEIGHT condition**: stable hash of `(clientIp + "|" + modelName)`, hit when `hash % 100 < weight`. The same (IP, model) request **always yields the same result**, suitable for percentage-based splits. `weight` comes from the condition's `weight` field, falling back to `value`, then 50.

### Action Types (action.type)

| Type | Description | Target field |
|------|-------------|--------------|
| `TARGET_MODEL` | Rewrite model name and select instances by the new name | `modelName` |
| `TARGET_INSTANCE` | Pin an instance (by instanceId or name) | `instanceId` |
| `TARGET_ADAPTER` | Switch adapter by name (falls back to instance adapter if unregistered) | `adapterName` |
| `LB_STRATEGY` | Override load balancing strategy | `lbStrategy` |
| `RATE_LIMIT` | Rule-level rate limiting (per rule ID, 429 when exceeded) | `capacity` / `rate` / `algorithm` / `scope` |
| `TARGET_TAGS` | Tag routing (v2.9.7+): select instances by tags (AND semantics) | `tags` |

> **LB_STRATEGY values**: `random` / `round-robin` / `least-connections` / `ip-hash` / `consistent-hash`. Unknown strategies fall back to the configured one.
>
> **TARGET_TAGS action (v2.9.7)**: selects instances by tags (AND semantics); tags are set via the action's `tags` map. See "Tag Routing (v2.9.7+)" at the end of this page.
>
> **RATE_LIMIT action (v2.8.8)**: Once a rule with this action matches, requests are rate-limited per **rule ID** (independent of service/instance-level limits). `capacity` (token bucket capacity) and `rate` (refill per second) are required and must be > 0; `algorithm` defaults to `token-bucket`, `scope` defaults to `rule`. Requests over the limit get `429 Too Many Requests`. Deleting a rule or changing its action type automatically cleans up the corresponding limiter. `GET /api/services/{serviceType}/ratelimit` exposes limiter status including the `rule` level.

## Web Console Configuration

1. Log in to the JAiRouter admin console
2. Click **Configuration → Routing Rules** in the left menu

### Creating a Rule

Click **「New Rule」** and fill in the form:

| Field | Description |
|-------|-------------|
| **Name** | Rule name |
| **Priority** | 0-9999, higher matches first |
| **Conditions** | Multiple rows: condition type → operator → value; values support **dropdown/autocomplete** (model names, service types, common headers) with manual input as fallback; HEADER adds a header-name selector; WEIGHT uses a 0-100 number |
| **Action** | Select action type; target value is chosen from a **dropdown** (model name / instance / adapter, searchable with custom input; LB strategy is a fixed 5-value select) |

> The form has a **「Simulate Test」** button — validate rule matching before saving.
>
> Alternatively click **「Create from Template」**: pick a built-in scenario template (canary release / tenant isolation / model rewrite / weight split / adapter switch / VIP pin), enter a name, and a rule draft is generated and pre-filled into the form for editing.

### Managing Rules

- **Enable/Disable**: the table switch takes effect immediately
- **Priority drag-and-drop**: drag the row handle to reorder by row position (top = highest priority) and commit in batch; YAML rules show a **YAML** badge and cannot be dragged (their priority is unaffected)
- **Hit statistics**: the "hits" column shows accumulated match counts per rule (Prometheus metric `jairouter_rule_hits_total`); the refresh button reloads list and stats
- **Edit/Delete**: via the action column

> Rule changes take effect **immediately** — no restart required.

## YAML Configuration

Edit `src/main/resources/config/router/rules.yml`:

```yaml
model:
  rules:
    - id: route-vllm-header
      name: Route to vLLM adapter by header
      enabled: true
      priority: 100
      conditions:
        - type: HEADER
          field: x-routing
          operator: EQUALS
          value: vllm
      action:
        type: TARGET_ADAPTER
        adapter-name: vllm

    - id: route-internal-ip
      name: Pin internal IPs to dedicated instance
      enabled: true
      priority: 90
      conditions:
        - type: CLIENT_IP
          operator: CIDR_MATCH
          value: 10.0.0.0/8
      action:
        type: TARGET_INSTANCE
        instance-id: internal-gpu-1

    - id: route-model-rewrite
      name: Rewrite gpt-4 to claude-3
      enabled: true
      priority: 80
      conditions:
        - type: MODEL_NAME
          operator: EQUALS
          value: gpt-4
      action:
        type: TARGET_MODEL
        model-name: claude-3
```

> Default is an empty list (`model.rules: []`), i.e. no rules enabled. YAML rules merge with Web-created rules: **for the same id, the persisted (Web) rule overrides YAML**.

## API Reference

Base path: `/api/config/rules`

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/api/config/rules/list` | GET | List all rules (priority descending) |
| `/api/config/rules/{id}` | GET | Get a single rule |
| `/api/config/rules` | POST | Create a rule (409 if id exists) |
| `/api/config/rules/{id}` | PUT | Update a rule |
| `/api/config/rules/{id}` | DELETE | Delete a rule |
| `/api/config/rules/{id}/enable` | PUT | Enable a rule |
| `/api/config/rules/{id}/disable` | PUT | Disable a rule |
| `/api/config/rules/priority` | PUT | Batch update priorities `[{id, priority}]`; unknown ids (e.g. YAML rules) are skipped, returns `{updated, skipped}` |
| `/api/config/rules/validate` | POST | Rule simulation test (dry-run), read-only |
| `/api/config/rules/stats` | GET | Rule hit statistics (ruleId/ruleName/actionType/hits) |
| `/api/config/rules/templates` | GET | Rule scenario template list |
| `/api/config/rules/templates/{id}` | GET | Fetch one template's details (`RuleTemplateController:45`) |
| `/api/config/rules/templates/{id}/create` | POST | Build a rule draft from a template (`{name, priority?}`, not persisted) |

### Create Rule Example

```bash
curl -X POST http://localhost:8080/api/config/rules \
  -H "Content-Type: application/json" \
  -H "X-Jairouter-Token: your-admin-token" \
  -d '{
    "name": "Route to vLLM by header",
    "priority": 100,
    "enabled": true,
    "conditions": [
      {"type": "HEADER", "field": "x-routing", "operator": "EQUALS", "value": "vllm"}
    ],
    "action": {"type": "TARGET_ADAPTER", "adapterName": "vllm"}
  }'
```

### Batch Priority Example

```bash
curl -X PUT http://localhost:8080/api/config/rules/priority \
  -H "Content-Type: application/json" \
  -H "X-Jairouter-Token: your-admin-token" \
  -d '[{"id": "rule-id-1", "priority": 200}, {"id": "rule-id-2", "priority": 100}]'
```

### Rule Simulation Test (dry-run)

Before saving a rule, verify it matches as expected using a sample request — **read-only, no state change**:

```bash
curl -X POST http://localhost:8080/api/config/rules/validate \
  -H "Content-Type: application/json" \
  -H "X-Jairouter-Token: your-admin-token" \
  -d '{
    "serviceType": "chat",
    "modelName": "gpt-4",
    "clientIp": "127.0.0.1",
    "headers": {"x-routing": "vllm"}
  }'
```

| Parameter | Required | Description |
|-----------|----------|-------------|
| `modelName` | yes | Model name of the sample request |
| `serviceType` | no | Service type, defaults to `chat` (chat/embedding/rerank/tts/stt/imgGen/imgEdit, case-insensitive) |
| `clientIp` | no | Client IP, defaults to `127.0.0.1` |
| `headers` | no | Request header key-value pairs |

On match:

```json
{
  "success": true,
  "data": {
    "matched": true,
    "ruleId": "xxx",
    "ruleName": "Route to vLLM by header",
    "priority": 100,
    "action": {"type": "TARGET_ADAPTER", "target": "vllm"},
    "message": "Matched rule: Route to vLLM by header"
  }
}
```

When nothing matches, `matched=false`. The rule form in the Web console also has a built-in **「Simulate Test」** panel.

## Verification

1. Use **Developer Tools → AI Playground → Chat Playground** to send requests and observe routing
2. Check backend logs for `Selected adapter` / routing selection info
3. Or call `/v1/*` APIs with/without the conditional header and compare routing

## Notes

1. **Hot reload**: rule changes take effect immediately, no restart needed
2. **Persistence**: Web-created rules are stored in StoreManager (key=`rule_definitions`) and restored on restart
3. **Priority**: rules with the same priority keep insertion order; semantics are "first match wins" — avoid overlapping rules
4. **Performance**: keep the rule count under ~100; per-request evaluation cost is negligible
5. **TARGET_ADAPTER**: if the specified adapter is not registered, it logs a warning and falls back to the instance-level adapter
6. **HEADER conditions**: only apply to `/v1/*` request paths (headers are used for matching only, not outbound forwarding)

---

## Resource Pools & auto-model (v2.8.9)

A resource pool bundles a named set of instances of one service type. When a request's model is a pool name (convention: uto-model), the gateway picks a healthy pool member to serve.

### Configuration

1. **YAML** (config/router/pools.yml):

```yaml
model:
  pools:
    - pool-name: auto-model
      name: Default auto-routing pool
      service-type: chat
      enabled: true
      strategy: weighted-random
      members:
        - instance-id: inst-gpt
          weight: 9
        - instance-id: inst-claude
          weight: 1
```

2. **Web console**: Configuration → Resource Pools (CRUD with hot reload; persisted to StoreManager key=pool_definitions)

### Behavior

- **Pool name = virtual model name**: requesting model=auto-model (or any configured pool name) triggers pool routing; with no pool configured, uto-model falls back to all healthy instances of the service type
- **Selection flow**: pool members (referenced by instance ID) → status/health/circuit-breaker filter → pool weights → pool strategy; deleted instances are skipped
- **Strategies**: weighted-random (default) / round-robin / least-connections / ip-hash / consistent-hash (note: consistent hash ignores weights)
- **Rule synergy**: a rule's TARGET_MODEL target can be a pool name — the matched request then routes through the pool
- **Response echo**: after pool routing, the response and downstream request model field reflect the actual serving instance model (non-streaming; streaming outbound requests are rewritten too)
- **Outbound path comes from the selected instance**: the request path is the instance's own `path` (falling back to a model-name lookup only when that instance declares none). A pool name / `auto-model` is not an instance name, so earlier versions looked up nothing, produced an empty path, and hit the upstream root; fixed in `v3.5.2` (see #635)
- **Rate limiting & circuit breaker**: the pool-selected instance continues through the existing service/instance rate-limit and circuit-breaker chain

---

## Tag Routing (v2.9.7+)

Tag routing narrows the candidate instances by **instance tags**: when a `TARGET_TAGS` rule matches or the request carries a tag header, only instances whose tags contain **all** the specified key-value pairs (**AND semantics**) remain eligible.

### Instance Tags Configuration

Instances (`ModelInstance`) gain a `tags` field (`Map<String, String>`), configured in YAML at the same level as `instance-id`:

```yaml
model:
  services:
    chat:
      instances:
        - name: "qwen2.5-72b"
          instance-id: "inst-gpu-a100-1"
          base-url: "http://10.0.0.1:8000"
          tags:
            gpu_type: a100
            region: cn-north
            tier: premium
```

> Tags are arbitrary key-value pairs, commonly `gpu_type` (GPU model), `region` (region), `tier` (service tier). Instances without tags are excluded when tag selection is active.

### TARGET_TAGS Action

Set the action type to `TARGET_TAGS` and list the selection tags in the action's `tags` map:

```yaml
model:
  rules:
    - id: route-premium-a100
      name: Pin premium traffic to A100
      enabled: true
      priority: 100
      conditions:
        - type: HEADER
          field: X-User-Tier
          operator: EQUALS
          value: premium
      action:
        type: TARGET_TAGS
        tags:
          gpu_type: a100
```

On match, instances are selected by `tags` (an instance must contain every key-value pair to qualify).

> The Web console supports this too: pick the 「Tag routing」 action type and add 「tag name / value」 rows under Target Tags.

### Request-Level Header Selection

Without a rule, select instances directly via the request header:

```
X-JAiRouter-Tags: x-gpu_type=a100,x-region=cn-north
```

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "X-JAiRouter-Tags: x-gpu_type=a100,x-region=cn-north" \
  -d '{"model": "gpt-4", "messages": [{"role": "user", "content": "hi"}]}'
```

- Comma-separated key-value pairs; multiple keys are **AND semantics**
- Spaces and empty items are tolerated (e.g. `x-gpu_type=a100, x-region=cn-north ,,`)
- **Keys must carry the `x-` prefix**, which is stripped before matching: `x-gpu_type=a100` matches the instance tag `gpu_type: a100`. Keys without the prefix are ignored — internal dimensions (`provider`, `model`, and so on) are therefore not available to callers and stay visible only to `TARGET_TAGS` rules
- A missing, blank, or empty-after-parse header skips selection and keeps the original routing logic

Admission for this header is controlled by `jairouter.routing.tags-header`:

```yaml
jairouter:
  routing:
    tags-header:
      enabled: true           # false ignores the header entirely
      allowed-prefix: x-      # blank removes namespace isolation (internal networks only)
      sync-interval-ms: 30000 # replica fallback poll interval (event channel disabled; minimum 1000ms)
```

> Rules are exempt from the prefix: `TARGET_TAGS` is administrator configuration, so its `tags` may use any key, including internal dimensions such as `provider` and `model`.

Changes made in the console (**Config → Routing Behavior**) are **persisted** and broadcast to other replicas via a cluster event;
when the event channel is disabled (`jairouter.cluster.events.enabled=false`, the default) or the event is lost, the `sync-interval-ms` poll converges.
After a restart the persisted record wins; `config/router/tags-header.yml` only supplies first-start defaults.

`GET /api/config/routing/tags-header` reports a `source` field: `persisted` (changed in the console and stored), `default` (no persisted record, the yml default still applies), or `unreadable` (a persisted record exists but cannot be read or parsed; the response then carries this replica's in-memory value and the backend logs a warning — check the store and logs). `sync-interval-ms` values below `1000` are clamped to `1000`.

> Capability isolation: since v3.11 the gateway includes capability-aware routing for `tools`, and since v3.12 it also includes `vision` image input. Both detect requirements from the request and filter by instance tags; see the next section.

### Priority and Empty-Candidate Semantics

- **TARGET_TAGS takes priority over the request header**: when a `TARGET_TAGS` rule matches, its tags win and the header is ignored; `X-JAiRouter-Tags` is only parsed when no rule provides tags (rule tags are exempt from the `x-` prefix; the header is not)
- **TARGET_INSTANCE lock > tag filter**: instance locking narrows candidates by instanceId/name first; the tag filter narrows further on top (the lock action itself imposes no tag requirement)
- **Empty candidates → 404**: `404 Not Found` when no instance matches the tags after filtering (same as TARGET_INSTANCE with no target instance)
- With no tag selection configured, behavior is identical to not enabling the feature

### Relationship with Resource Pools

Pool routing (request model = pool name) is **not affected by tag selection**: pool members are resolved from the pool configuration, not through the tag filter.

---

## Capability-Aware Routing (v3.11+: `tools` / `vision`) {#vision-capability-routing}

For **chat** requests the gateway infers the required capabilities and requires the chosen instance to pass both the declaration check and the adapter transport check. v3.11 introduced `tools` (tool calling) and v3.12 introduced `vision` (image input). A request may require both, in which case they are combined with AND.

### Instance Declaration: Reserved Tags `capability.tools` and `capability.vision`

Capabilities are declared in the instance's `tags` under `capability.tools` and `capability.vision`. Only `"true"` / `"false"` are accepted (trimmed, case-insensitive):

```yaml
model:
  services:
    chat:
      instances:
        - name: "qwen2.5-72b-tools"
          instance-id: "inst-tools-1"
          base-url: "http://10.0.0.1:8000"
          tags:
            gpu_type: a100
            capability.tools: "true"   # explicitly supports tools
            capability.vision: "true"  # claims image input support (the adapter must also transport it)
        - name: "qwen2.5-72b-plain"
          instance-id: "inst-plain-1"
          base-url: "http://10.0.0.2:8000"
          tags:
            capability.tools: "false"  # explicitly unsupported: requests with tools skip it
            capability.vision: "false" # explicitly unsupported: requests with images skip it
```

| Capability tag value | Verdict | Requests requiring that capability (default `unknown-policy: allow`) |
|---|---|---|
| `"true"` | supported | eligible |
| `"false"` | unsupported | excluded |
| missing, blank, or any other value | unknown (UNKNOWN) | eligible |

> ⚠️ **To exclude an instance that does not support a capability, explicitly set `capability.tools: "false"` or `capability.vision: "false"`.** An instance without that tag is UNKNOWN and may still be selected under the default `allow` policy. Values other than `true` / `false` are also treated as UNKNOWN and log a one-time warning per instance and key. Only `capability.tools` and `capability.vision` participate; ordinary tags such as `gpu_type` do not.

### The Second `vision` Gate: Adapter Transport

`capability.vision: "true"` only declares that an **instance supports image input**; it does not prove the gateway can translate images into that upstream protocol. Even with `true`, or with a missing declaration allowed by the default policy, an instance must pass the transport check of its effective adapter (`AdapterCapabilities.supportVisionInput`):

| Adapter | Image-input transport |
|---|---|
| `normal`, `vllm`, `gpustack`, `xinference`, `localai`, `claude`, `nvidia`, `lmstudio`, `llamacpp`, `strata` | supported |
| Generic OpenAI-compatible adapters created from configuration | supported; the `ollama-compatible` type is not |
| `extend` derived adapters | inherit the parent; overriding `capabilities` does not turn off the parent's image transport support |
| `ollama`, `ollama-compatible`, `gemini`, `cohere`, unknown or unregistered adapters | unsupported |

The same rule applies to a rule-selected adapter: when `TARGET_ADAPTER` names a registered adapter, its transport capability decides; otherwise the adapter resolved for the instance decides. The gateway cannot probe whether a model understands images — if the adapter can transport them but the selected model lacks vision, set `capability.vision: "false"` on that instance.

### How the Request Is Inspected

- Inference runs for `chat` service requests only; embedding / rerank / tts and other services are unaffected.
- An OpenAI-compatible chat request with a non-empty top-level `tools` array requires `tools`.
- An Anthropic request carrying `tools`, `tool_use`, or `tool_result` blocks (the translated request keeps the tool declarations) requires `tools`.
- A normalized `wireMessages` entry whose message `content` is an array containing an object block with `type == "image_url"` requires `vision`. Image blocks from OpenAI-compatible and Anthropic entry points are normalized to this shape; only real image blocks count, not the model name or the word "image" in natural language.
- Without the corresponding signal no constraint for that capability is applied. An empty `tools` array, empty `wireMessages`, or a non-`chat` service does not trigger inference. A request with both tools and images requires both capabilities.
- The legacy `functions` parameter is not inspected.

### Configuration

```yaml
jairouter:
  routing:
    capability:
      enabled: true          # master switch (default true); false disables declaration inference, declaration filtering and capability metrics
      unknown-policy: allow  # allow (default) keeps UNKNOWN; deny keeps only instances explicitly declaring true
```

- With `enabled: true` (default) and `unknown-policy: allow` (default), **existing instances without any `capability.tools` or `capability.vision` tag are all kept as UNKNOWN**; exclusions from declarations begin only when operators declare tags or set `unknown-policy` to `deny`. The adapter transport gate for `vision` is not waived: adapters that cannot transport images are still excluded.
- With `unknown-policy: deny`, a request requiring a capability keeps only instances explicitly declaring `capability.tools: "true"` / `capability.vision: "true"` for the next gate; missing or invalid values are excluded.
- With `enabled: false`, neither `tools` nor `vision` undergoes declaration inference or filtering, and no capability metrics are recorded; plain-text and tools-only behavior returns to the previous version. If the request still contains images, however, the `vision` adapter transport gate remains active: adapters that cannot transport images are not selected, and an empty candidate set still returns 503, so images are never sent over an unsupported protocol.

### Filtering Semantics and Precedence

- Inferred capability requirements are **hard constraints** combined with explicit tag selection (`TARGET_TAGS` rule or `X-JAiRouter-Tags`) via **AND**: an instance must satisfy both the explicit tags and the capability requirement.
- Capability filtering runs after the normal, `auto-model`, and **resource pool** candidate sets are assembled; therefore, unlike pure tag selection, **pool and `auto-model` routing are also subject to capability constraints**.
- An instance pinned by `TARGET_INSTANCE` also goes through capability filtering; if it explicitly lacks a required capability it is excluded and the empty-candidate semantics below apply.
- `vision` must also pass the adapter transport gate above. An instance excluded by multiple capabilities is counted once, with reason precedence `declared_false` > `unknown` > `adapter_unsupported`. Each triggered "capability + reason" pair still gets its own `excluded` metric increment.
- Capability filtering runs after candidate sets are assembled and before load-balancer selection; health/availability handling keeps its existing logic. Retries and instance re-selection **keep the same capability requirements**, so they cannot fall back to an instance explicitly lacking the capability.
- When no candidate remains after filtering the gateway returns `503 Service Unavailable` with a message of the form:
  `No available instances supporting required capabilities [tools] for model '<model>' (excluded by capability metadata: <n> [declared_false=<f>, unknown=<u>])`
  When image requests are excluded by adapter transport, the message appends `; excluded by adapter transport: <t>`; if every exclusion came from transport it reads `(excluded by adapter transport: <t>)`. The message contains only counts and capability names, never image URLs, Base64 or request bodies.

### Observability

Capability metrics reuse `monitoring.prefix` (default `jairouter`; metric names `<prefix>_routing_capability_*`):

| Metric | Tags | Meaning |
|---|---|---|
| `<prefix>_routing_capability_requests_total` | `capability`, `outcome` (`applied` / `none`) | Requests entering routing with a capability constraint (`applied`) or without a detected capability requirement (`none`) |
| `<prefix>_routing_capability_excluded_total` | `capability`, `reason` (`declared_false` / `unknown` / `adapter_unsupported`) | Instances excluded by capability filtering; `adapter_unsupported` applies only to the `vision` transport gate |
| `<prefix>_routing_capability_no_candidate_total` | `capability` | Times capability filtering left no candidate and produced 503 |

> The default prefix yields `jairouter_routing_capability_requests_total` and so on. Other routing errors keep their existing semantics; the capability-specific empty-candidate response is the `503` above.
