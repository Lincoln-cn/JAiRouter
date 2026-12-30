# OpenAI SDK Migration Checklist for JAiRouter

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

Already have an app built on the official `openai` SDK and want to move to a self-hosted gateway (local Ollama / vLLM / cloud models behind JAiRouter)? Migration is usually small: **change `base_url`, add an `X-API-Key` header, and use the registered gateway model name**. This checklist walks through it and eliminates most 401/404 pitfalls.

## Step 1: Change the base URL

| Before | After |
| --- | --- |
| `https://api.openai.com/v1` | `http://localhost:8080/v1` |

The SDK appends `/chat/completions`, `/models`, etc., so `base_url` must end with `/v1`; a missing `/v1` results in 404 (there is no bare `/chat/completions` on the gateway).

## Step 2: Add the `X-API-Key` header

This is the most common migration trap:

- The OpenAI SDK sends `api_key` as `Authorization: Bearer <key>`;
- JAiRouter's gateway credential is **`X-API-Key: <API Key>`** (or `X-Jairouter-Token: <JWT>`);
- `Authorization` is **preserved and forwarded to the downstream AI service** in JAiRouter; it is not a gateway auth header.

Set a default header in the SDK. `apiKey` and `X-API-Key` use the same API key created in the JAiRouter console.

Python:

```python
from openai import OpenAI

API_KEY = "<JAIRouter-API-Key>"

client = OpenAI(
    base_url="http://localhost:8080/v1",
    api_key=API_KEY,
    default_headers={"X-API-Key": API_KEY},
)
```

Node.js:

```javascript
import OpenAI from "openai";

const apiKey = "<JAIRouter-API-Key>";
const client = new OpenAI({
  baseURL: "http://localhost:8080/v1",
  apiKey,
  defaultHeaders: { "X-API-Key": apiKey },
});
```

> If your downstream inference service needs its own `Authorization` (e.g. a protected vLLM), the default-header approach above works: the SDK's `Authorization: Bearer <apiKey>` is forwarded unchanged, and instance-level `headers` can override further.

## Step 3: Use the registered model name

`model` must exactly equal an **instance name** or **pool name** registered in JAiRouter; there is no alias mapping.

```bash
curl -H 'X-API-Key: <JAIRouter-API-Key>' \
  http://localhost:8080/v1/models
```

Pick an ID from the response (or from the console) and replace hard-coded names such as `gpt-4o-mini`. With a resource pool you can send the pool name (e.g. `auto-model`) and let the gateway pick a backend instance.

## Step 4: Check endpoint coverage

The `/v1` surface of JAiRouter provides:

| Capability | Endpoint |
| --- | --- |
| Model list | `GET /v1/models` |
| Chat completions | `POST /v1/chat/completions` |
| Embeddings | `POST /v1/embeddings` |
| Rerank | `POST /v1/rerank` |

If your app only uses Chat Completions (and Embeddings), migration is largely transparent. The following OpenAI platform features are **not** part of the `/v1` surface:

- Speech (TTS / STT): use `/api/v1/audio/speech` and `/api/v1/audio/transcriptions`, not OpenAI paths;
- Image generation / editing: use `/api/v1/images/generations` and `/api/v1/images/edits`;
- Platform APIs such as Files, Assistants, and Batch are not proxied by the gateway.

See [Universal API](../api-reference/universal-api.md) for full request fields.

## Step 5: Streaming and timeouts

Streaming chat still uses `stream=True`:

```python
stream = client.chat.completions.create(
    model="qwen2.5:7b",
    messages=[{"role": "user", "content": "Write a four-line poem about a gateway"}],
    stream=True,
)
for chunk in stream:
    if chunk.choices and chunk.choices[0].delta.content:
        print(chunk.choices[0].delta.content, end="")
```

Check:

- Client and reverse-proxy timeouts are generous enough (local inference can be slower than public OpenAI);
- Streaming failures terminate with an error event/exception; have a fallback (retry or degrade);
- When rate limited, the SDK raises based on the status code; handle `429` and `Retry-After`.

## Step 6: Error handling

- `401`: make sure the `X-API-Key` header is actually sent;
- `404` / `503`: check `model` against `/v1/models` and instance health;
- `429`: key quota or rate limit; adjust limits or back off;
- 5xx: watch error rates with [Prometheus + Grafana monitoring](./prometheus-grafana-monitoring.md).

Error codes and body fields: [Error Codes](../api-reference/error-codes.md).

## Migration acceptance checklist

- [ ] `GET /v1/models` works and `model` is an ID from it (instance or pool name);
- [ ] Every OpenAI client in the codebase (including background jobs and scripts) sends `X-API-Key`;
- [ ] `base_url` ends with `/v1` and test/prod gateway URLs are distinguished;
- [ ] One non-streaming and one streaming request verified;
- [ ] `429`, `401`, `503` paths have retry/alert handling;
- [ ] With multiple instances, confirm the pool works (see [vLLM multi-instance load balancing](./vllm-load-balancing.md)).

## Common issues

| Symptom | Cause |
| --- | --- |
| 404 although everything looks fine | `base_url` missing `/v1`, or `model` is not a registered instance name |
| `401` even though the SDK sets `api_key` | The SDK only sends `Authorization`; inject `X-API-Key` explicitly |
| Response `model` differs from the request | Resource pool: responses echo the actual chosen instance model name |
| `429` | Per-key or global rate limit / quota; see [Multi-tenant API keys, quotas and rate limits](./multi-tenant-api-keys.md) |

## Next steps

- Assign independent keys and quotas per app: [Multi-tenant API keys, quotas and rate limits](./multi-tenant-api-keys.md).
- Code assistant integration: [Cline / Continue with local models](./coding-assistant-integration.md).
