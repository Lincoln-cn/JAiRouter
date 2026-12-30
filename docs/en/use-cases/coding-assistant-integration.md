# Cline / Continue with Local Models via JAiRouter

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

Running Ollama or vLLM locally but want Cline, Roo Code, or Continue in VS Code / JetBrains to use it? Point the assistant at JAiRouter's OpenAI-compatible endpoint: one base URL, one API key, one model name, with any supported inference engine behind it.

## One thing to know first: the gateway credential header

JAiRouter's AI endpoints authenticate with **`X-API-Key: <API Key>`**. The OpenAI SDK and most coding assistants send only `Authorization: Bearer <key>` by default — in JAiRouter, `Authorization` is **forwarded to the downstream service and is not a gateway credential**. An assistant that sends only `Authorization` will get `401`.

So besides the base URL and API key, **make sure the assistant can send the custom request header `X-API-Key`**:

- **Continue**: use `requestOptions.headers` in the model configuration (see below). Some older Continue versions ignore that setting; upgrade to a recent version.
- **Cline / Roo Code**: fill in the custom request header in the OpenAI Compatible provider settings. Some versions have no such input; if you get `401`, upgrade first or use the Continue configuration below.

## Common values

| Setting | Value |
| --- | --- |
| Base URL / API Base | `http://localhost:8080/v1` (or the gateway's actual host) |
| API Key | An API key created in the JAiRouter console (not the admin password) |
| Model ID / model | An instance name returned by `GET /v1/models`, or a pool name such as `auto-model` |
| Custom header | `X-API-Key: <the same API key>` |

Confirm the model name first:

```bash
curl -H 'X-API-Key: <JAIRouter-API-Key>' \
  http://localhost:8080/v1/models
```

## Continue configuration

Open Continue's `config.yaml` (usually `~/.continue/config.yaml`) and add a model:

```yaml
name: JAiRouter Local
version: 0.0.1
schema: v1
models:
  - name: JAiRouter Qwen 2.5
    provider: openai
    model: qwen2.5:7b
    apiBase: http://localhost:8080/v1
    apiKey: <JAIRouter-API-Key>
    roles:
      - chat
      - edit
      - apply
    requestOptions:
      headers:
        X-API-Key: <JAIRouter-API-Key>
```

Notes:

- `apiBase` must include the complete `/v1` prefix, not just `http://localhost:8080`.
- `model` must be an instance name registered in JAiRouter (here Ollama's `qwen2.5:7b`) or the pool name `auto-model`.
- Keep both `apiKey` and `X-API-Key`: the former keeps the OpenAI client working, the latter is what JAiRouter validates.
- Edit/apply roles need a capable model; small models may be limited at those tasks.

## Cline / Roo Code configuration

Choose **API Provider: OpenAI Compatible** in the extension settings, then:

1. **Base URL**: `http://localhost:8080/v1`
2. **API Key**: `<JAIRouter-API-Key>`
3. **Model ID**: `qwen2.5:7b` (or your instance / pool name)
4. **Custom Headers** (if your version offers it): add
   ```json
   {"X-API-Key": "<JAIRouter-API-Key>"}
   ```
5. Save/verify, then send "hello" in the chat panel.

> If your extension version has no custom-header capability and still sends only `Authorization` after upgrading, prefer the Continue configuration; do not try to smuggle the API key into `Authorization`, since JAiRouter does not parse it as a gateway credential by default.

## Verify the same parameters with curl first

```bash
curl http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <JAIRouter-API-Key>' \
  -d '{
    "model": "qwen2.5:7b",
    "messages": [{"role": "user", "content": "ping"}],
    "max_tokens": 16
  }'
```

If this succeeds but the assistant returns `401`, the assistant is almost certainly not sending `X-API-Key`.

## Common issues

| Symptom | Check |
| --- | --- |
| Assistant `401` while curl works | It only sends `Authorization`; configure `X-API-Key` and upgrade to a version that supports custom headers |
| `404` / `503` model unavailable | `model` differs from `/v1/models`, or the instance is unhealthy |
| Connection refused | Assistant and gateway are not on mutually reachable addresses (e.g. WSL); verify with `curl` in the same environment, replace `localhost` with the real IP if needed |
| Streaming cuts off | Context length or proxy timeout; reduce context or raise proxy timeouts |
| Poor completions | Local small models are limited; pick a stronger instance from `GET /v1/models` or adjust prompts |

Full API reference: [Universal API](../api-reference/universal-api.md); Ollama setup: [Ollama with an OpenAI-compatible API](./ollama-openai-gateway.md).

## Next steps

- Separate keys and quotas per assistant: [Multi-tenant API keys, quotas and rate limits](./multi-tenant-api-keys.md).
- Observe backend calls and latency: [Prometheus + Grafana monitoring](./prometheus-grafana-monitoring.md).
