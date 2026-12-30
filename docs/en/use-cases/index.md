# Use Cases

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-12-30
> **Applicable Version**: v3.12.x
> **Git Commit**: 664d88ad8
> **Author**: Lincoln
<!-- /版本信息 -->

This section is organized around getting a working result: every guide starts from a common need and gives configuration you can copy and paste, verification commands, and troubleshooting hints.

## Guides

| Scenario | What you get | Who it is for |
| --- | --- | --- |
| [Ollama with an OpenAI-compatible API](./ollama-openai-gateway.md) | Call local Ollama models through one OpenAI-compatible endpoint | Developers running models locally who want OpenAI SDK support |
| [vLLM multi-instance load balancing](./vllm-load-balancing.md) | Put several vLLM instances behind a pool with weighted routing and failover | Teams with multiple GPUs or inference nodes |
| [Docker Compose: Ollama + JAiRouter](./docker-compose-ollama.md) | A single compose file that starts gateway and inference engine | Developers who want a quick trial |
| [Cline / Continue with local models](./coding-assistant-integration.md) | Point coding assistants at JAiRouter for local chat and editing | VS Code / JetBrains users |
| [Multi-tenant API keys, quotas and rate limits](./multi-tenant-api-keys.md) | Independent API keys with daily quotas and per-minute limits per team | Platform admins and operators |
| [Prometheus + Grafana monitoring](./prometheus-grafana-monitoring.md) | Scrape `/actuator/prometheus` and build request, error and latency dashboards | Ops / SRE |
| [OpenAI SDK migration checklist](./openai-sdk-migration.md) | Switch an existing OpenAI SDK app to JAiRouter | Application developers |

> All guides assume JAiRouter is running on `localhost:8080`. First-time users should read [Quick Start](../getting-started/quick-start.md) and the [Configuration Guide](../configuration/index.md).
