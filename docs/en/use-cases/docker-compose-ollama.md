# Docker Compose: Ollama + JAiRouter in One Stack

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

This guide provides a ready-to-use `docker-compose.yml`: one container runs Ollama, one runs JAiRouter, and both reach each other by service name inside the same Docker network. The result is an OpenAI-compatible entry point at `http://localhost:8080/v1`.

## Prerequisites

- Docker and Docker Compose v2 installed (`docker compose version`).
- `curl` and optionally `jq`.
- To let Ollama use NVIDIA GPUs, install the host driver and NVIDIA Container Toolkit and add `deploy.resources.reservations.devices` to the `ollama` service below (CPU works too, just slower).

## Step 1: Create the compose file

Create a directory and write `docker-compose.yml`:

```yaml
services:
  ollama:
    image: ollama/ollama:latest
    container_name: jairouter-ollama
    ports:
      - "127.0.0.1:11434:11434"
    volumes:
      - ollama_data:/root/.ollama
    restart: unless-stopped

  jairouter:
    image: sodlinken/jairouter:latest
    container_name: jairouter
    depends_on:
      - ollama
    ports:
      - "127.0.0.1:8080:8080"
    environment:
      SPRING_PROFILES_ACTIVE: dev
    restart: unless-stopped

volumes:
  ollama_data:
```

Notes:

- This uses `SPRING_PROFILES_ACTIVE: dev` for a quick local trial. **For production switch to `prod` and set `JWT_SECRET` and `INITIAL_ADMIN_PASSWORD`**; see [Production Deployment](../deployment/production.md).
- Both ports are bound to `127.0.0.1` so they are not exposed to the LAN.
- **Do not use `localhost` to reach the other container.** The `baseUrl` for Ollama is `http://ollama:11434` (the service name) in the next step.
- The JAiRouter image runs as a non-root user (UID/GID 10010); if you add config/log volumes for it, `chown -R 10010:10010` them first.

## Step 2: Start and pull a model

```bash
docker compose up -d
docker compose ps
```

Wait for JAiRouter's health check:

```bash
curl http://localhost:8080/actuator/health
```

Pull a sample model into the Ollama volume:

```bash
docker compose exec ollama ollama pull qwen2.5:7b
docker compose exec ollama ollama list
```

## Step 3: Register the Ollama instance in JAiRouter

Get an admin JWT:

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)
```

Register the instance (the `baseUrl` uses the compose service name `ollama`):

```bash
curl -X POST http://localhost:8080/api/config/instance/chat \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen2.5:7b",
    "baseUrl": "http://ollama:11434",
    "path": "/api/chat",
    "adapter": "ollama",
    "weight": 1
  }'
```

## Step 4: Create an API key and verify end to end

Create a key in the console at `http://localhost:8080` (API Key Management; details in [API Key Management](../security/api-key-management.md)), then test:

```bash
curl http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <JAIRouter-API-Key>' \
  -d '{
    "model": "qwen2.5:7b",
    "messages": [{"role": "user", "content": "Introduce JAiRouter in one sentence"}],
    "max_tokens": 64
  }'
```

A response with `choices[0].message.content` means the chain works: `client → jairouter container → ollama container`.

> Note: gateway credentials go in `X-API-Key`; `Authorization` is forwarded to the downstream inference service and is not used for gateway authentication.

## Day-to-day commands

```bash
docker compose logs -f jairouter
docker compose logs -f ollama
docker compose restart jairouter
docker compose down          # stop and remove containers (keeps ollama_data)
docker compose down -v       # also delete the model volume (use with care)
```

## Common issues

| Symptom | Cause and fix |
| --- | --- |
| `502` or cannot reach upstream | `baseUrl` says `localhost:11434`; inside the compose network use `http://ollama:11434` |
| Model pull fails or is slow | Check `docker compose exec ollama ollama pull qwen2.5:7b`; free disk space if needed |
| Port already in use | Change the host side, e.g. `8080:8080` → `18080:8080`; the container port stays |
| Gateway fails with permission denied | Mounted directories lack write permission for UID 10010; `chown -R 10010:10010 <dir>` |
| Upstream says model not found | Instance `name` must equal the model tag from `ollama list` |
| `docker compose` not found | You may have the old `docker-compose`; upgrade to Compose v2 |

More error codes: [Error Codes](../api-reference/error-codes.md).

## Next steps

- SDK usage details: [Ollama with an OpenAI-compatible API](./ollama-openai-gateway.md).
- Multiple models or instances: [vLLM multi-instance load balancing](./vllm-load-balancing.md).
- Coding assistants: [Cline / Continue with local models](./coding-assistant-integration.md).
