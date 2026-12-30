# vLLM Multi-Instance Load Balancing with JAiRouter

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

One GPU is not enough, one instance cannot keep up, or you have two or more GPU servers serving the same model. The common requirement is: **combine several vLLM instances under one model name**, let the gateway distribute traffic by weight, and drop unhealthy instances automatically. JAiRouter's resource pools do exactly this.

## Target architecture

```text
             ┌──► vLLM instance A :8000  (--served-model-name qwen-vllm-a)
OpenAI client ──► JAiRouter ──┤
             └──► vLLM instance B :8000  (--served-model-name qwen-vllm-b)
             (pool auto-model, strategy: weighted-random)
```

Clients only need to know the pool name `auto-model`; they do not care how many machines or instances are behind it.

## Prerequisites

- One or two GPU machines that can run vLLM (this guide assumes `http://gpu-a:8000` and `http://gpu-b:8000`; you can also run two ports on one machine).
- JAiRouter is running and can reach both addresses.
- A valid gateway API key ([API Key Management](../security/api-key-management.md)).

## Step 1: Start the vLLM instances

Start one instance on each node. **Remember `--served-model-name`; the instance `name` in JAiRouter must match it.**

Node A:

```bash
docker run --rm --gpus all \
  -p 8000:8000 \
  vllm/vllm-openai:latest \
  --model Qwen/Qwen2.5-7B-Instruct \
  --served-model-name qwen-vllm-a
```

Node B:

```bash
docker run --rm --gpus all \
  -p 8000:8000 \
  vllm/vllm-openai:latest \
  --model Qwen/Qwen2.5-7B-Instruct \
  --served-model-name qwen-vllm-b
```

Verify each instance directly:

```bash
curl http://gpu-a:8000/v1/models
curl http://gpu-b:8000/v1/models
```

## Step 2: Register both vLLM instances in JAiRouter

Call the configuration API with an admin JWT. Use `adapter: vllm` and `path: /v1/chat/completions`:

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)

curl -X POST http://localhost:8080/api/config/instance/chat \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen-vllm-a",
    "baseUrl": "http://gpu-a:8000",
    "path": "/v1/chat/completions",
    "adapter": "vllm",
    "weight": 1
  }'

curl -X POST http://localhost:8080/api/config/instance/chat \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen-vllm-b",
    "baseUrl": "http://gpu-b:8000",
    "path": "/v1/chat/completions",
    "adapter": "vllm",
    "weight": 1
  }'
```

Write down the `instanceId` returned for each instance; pool members reference it. List instances with:

```bash
curl -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/config/instance/chat
```

> Alternatively declare both instances under `model.services.chat.instances` in `config/router/services.yml` and specify member IDs via `instance-id`. The dynamic configuration API takes effect immediately without editing files.

## Step 3: Define the resource pool

Configure a pool either in the console (Configuration Management → Resource Pools, hot-applied) or in `config/router/pools.yml`.

```yaml
model:
  pools:
    - pool-name: auto-model
      name: Qwen two-instance pool
      service-type: chat
      enabled: true
      strategy: weighted-random
      members:
        - instance-id: <instanceId of instance A>
          weight: 2
        - instance-id: <instanceId of instance B>
          weight: 1
```

Notes:

- `pool-name` is the `model` value clients send (here `auto-model`; you can also use a specific name like `qwen-pool`).
- `members[].instance-id` is the real `instanceId` from step 2.
- `weight` is the **pool-level weight** (ratio between members); the instance's own `weight` still applies inside pool selection. The example sends roughly 2/3 to A and 1/3 to B.
- Optional `model-name` sets the model name echoed in responses (defaults to the instance name).
- Supported `strategy` values: `weighted-random` (default) / `round-robin` / `least-connections` / `ip-hash`.

If you edit the file, restart JAiRouter (or reload configuration); with the console, saving is enough.

## Step 4: Verify load balancing

Send six requests to the pool name `auto-model` and inspect the `model` field in each response:

```bash
for i in 1 2 3 4 5 6; do
  curl -s http://localhost:8080/v1/chat/completions \
    -H 'Content-Type: application/json' \
    -H 'X-API-Key: <JAIRouter-API-Key>' \
    -d '{"model":"auto-model","messages":[{"role":"user","content":"hi"}],"max_tokens":8}' \
    | jq -r '.model'
done
```

Expected:

- All requests succeed (`choices` is non-empty).
- `model` in responses may be `qwen-vllm-a` or `qwen-vllm-b` — this is the **actual instance model name chosen after pool routing**, not a bug. Both non-streaming responses and streaming outbound requests rewrite `model` to the selected instance.
- With a 2:1 weight, A should appear roughly twice as often as B over many requests (small samples will fluctuate).

### Failover check

Stop vLLM on node B (or point it at an unreachable address) and repeat the loop:

- Health checks/circuit breaking mark B as unavailable; requests should all land on A and still succeed.
- After B recovers, it rejoins selection automatically once healthy.

If requests return 503, make sure at least one instance in the pool is healthy; see [Load Balancing](../configuration/load-balancing.md).

## Common issues

| Symptom | Check |
| --- | --- |
| 404 when using the pool name | Check `pool-name` spelling, `service-type: chat`, and that the pool is `enabled` |
| One instance never selected | Make sure `instance-id` matches `instanceId` in instance management; weight 0 members receive no traffic |
| Upstream says model not found | Instance `name` differs from vLLM `--served-model-name`; make both identical |
| Need session stickiness | Send `X-Session-ID` together with a user ID; the load balancer keeps a session on the same instance |
| Many 503 responses | Check circuit state and instance health; see [Troubleshooting](../troubleshooting/common-issues.md) |

## Next steps

- Configure broader rate limits in [Rate Limiting](../configuration/rate-limiting.md).
- Watch per-instance calls and errors with [Prometheus + Grafana monitoring](./prometheus-grafana-monitoring.md).
- Full pool field reference: [Load Balancing](../configuration/load-balancing.md).
