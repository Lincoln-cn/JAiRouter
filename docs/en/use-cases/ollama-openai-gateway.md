# Ollama with an OpenAI-Compatible API: JAiRouter in Practice

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

Ollama serves its native `/api/chat` API, while many SDKs and tools only speak OpenAI's `/v1/chat/completions`. JAiRouter's `chat` service lets the `ollama` adapter accept an OpenAI-format request and handle protocol conversion, API-key authentication, rate limiting, and auditing. This guide gets one full chain working:

```text
OpenAI SDK / curl  ──►  JAiRouter :8080 /v1/chat/completions
                              │  adapter: ollama
                              ▼
                      Ollama :11434 /api/chat
```

## When to use this

- You already run Ollama locally or on an intranet and want to add a unified OpenAI-compatible entry point.
- You have several local models (or cloud models) and want one gateway instead of exposing every port.
- You need API keys per caller, quotas, and rate limits.

## Prerequisites

- Ollama is installed and can pull a model, for example `qwen2.5:7b` (use `qwen2.5:3b` or `llama3.2:3b` on machines with less VRAM).
- JAiRouter is running (Docker or JAR) and listens on `8080`.
- `curl`, and optionally `jq` (only used to extract the token from the login response).

## Step 1: Start Ollama and pull a model

```bash
ollama pull qwen2.5:7b
curl http://localhost:11434/api/tags
```

`qwen2.5:7b` is both the Ollama model tag and the instance name you will use in JAiRouter.

## Step 2: Start JAiRouter

For a local trial, use the dev profile (zero config with a built-in development key):

```bash
docker run -d --name jairouter \
  -p 8080:8080 \
  -e SPRING_PROFILES_ACTIVE=dev \
  sodlinken/jairouter:latest

curl http://localhost:8080/actuator/health
```

> **Do not use dev in production.** Production startup requires `JWT_SECRET` and `INITIAL_ADMIN_PASSWORD`; otherwise the startup gate refuses to start. See [Quick Start](../getting-started/quick-start.md).

Docker networking note: if JAiRouter runs in a container and Ollama on the host, `localhost` inside the container refers to the container itself. On Docker Desktop (Windows / macOS) use `host.docker.internal`; on Linux add `--add-host=host.docker.internal:host-gateway` to `docker run`, then set the `baseUrl` host to `host.docker.internal` (keep port 11434). If JAiRouter runs directly on the host, keep `http://localhost:11434`.

## Step 3: Register the Ollama instance in JAiRouter

First obtain an admin JWT (dev default account `admin` / `ChangeMeOnFirstStartup123456`; use your own password in production):

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)
```

Create a `chat` instance through the dynamic configuration API:

```bash
curl -X POST http://localhost:8080/api/config/instance/chat \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen2.5:7b",
    "baseUrl": "http://localhost:11434",
    "path": "/api/chat",
    "adapter": "ollama",
    "weight": 1
  }'
```

Key points:

- `name` must match the upstream Ollama model tag exactly (here `qwen2.5:7b`).
- `path` is the native Ollama chat path `/api/chat`, not `/v1/chat/completions`.
- `adapter` is `ollama`. For parameter tables of other engines, see [Common Service Configuration Examples](../configuration/instance-examples.md).

Confirm the instance is registered:

```bash
curl -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/config/instance/chat
```

## Step 4: Create an API key and call the gateway

AI endpoints are authenticated with an API key (default header `X-API-Key`). Create one on the API Key Management page of the console at `http://localhost:8080` (see [API Key Management](../security/api-key-management.md)).

List available models:

```bash
curl -H "X-API-Key: <JAIRouter-API-Key>" \
  http://localhost:8080/v1/models
```

Send a Chat Completions request:

```bash
curl http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <JAIRouter-API-Key>' \
  -d '{
    "model": "qwen2.5:7b",
    "messages": [{"role": "user", "content": "Introduce yourself in one sentence"}],
    "max_tokens": 64
  }'
```

## Step 5: Call it with the OpenAI SDK

**Key point: `Authorization` is passed through to the downstream inference service in JAiRouter and is not a gateway credential.** Gateway credentials use `X-API-Key` (or `X-Jairouter-Token` with a JWT). The OpenAI SDK sends `Authorization: Bearer <api_key>` by default, so inject an extra `X-API-Key` header. See [Universal API](../api-reference/universal-api.md).

Python:

```python
from openai import OpenAI

API_KEY = "<JAIRouter-API-Key>"

client = OpenAI(
    base_url="http://localhost:8080/v1",
    api_key=API_KEY,
    default_headers={"X-API-Key": API_KEY},
)

resp = client.chat.completions.create(
    model="qwen2.5:7b",
    messages=[{"role": "user", "content": "Introduce JAiRouter in one sentence"}],
)
print(resp.choices[0].message.content)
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

const resp = await client.chat.completions.create({
  model: "qwen2.5:7b",
  messages: [{ role: "user", content: "Introduce JAiRouter in one sentence" }],
});
console.log(resp.choices[0].message.content);
```

## Troubleshooting

| Symptom | Possible cause | Fix |
| --- | --- | --- |
| `401` | `X-API-Key` missing, or the key is invalid/expired | Make sure the SDK injects `X-API-Key`; check key status in the console |
| `404` or `503` | `model` is not a registered instance name, or the instance is unhealthy | Check `GET /v1/models` and the instance list |
| Upstream says model not found | Instance `name` differs from the Ollama model tag | Set `name` to the real tag from `ollama list` (for example `qwen2.5:7b`) |
| Gateway cannot reach Ollama | `localhost` inside Docker is not the host | Use `host.docker.internal` or put both in the same Docker network |
| `429` rate limit | Global rate limit or API key quota hit | See [Rate Limiting](../configuration/rate-limiting.md) and [Multi-tenant API Keys](./multi-tenant-api-keys.md) |

More error codes in [Error Codes](../api-reference/error-codes.md); common issues in [Common Issues](../troubleshooting/common-issues.md).

## Next steps

- Put several models or Ollama instances behind one virtual model name: the pool idea in [vLLM multi-instance load balancing](./vllm-load-balancing.md) also applies to Ollama.
- Start everything with Docker Compose: [Docker Compose: Ollama + JAiRouter](./docker-compose-ollama.md).
- Use it from coding assistants: [Cline / Continue with local models](./coding-assistant-integration.md).
