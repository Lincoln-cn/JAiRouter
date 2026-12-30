# 用 Ollama 提供 OpenAI 兼容 API：JAiRouter 实战

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

Ollama 的原生接口是 `/api/chat`，而大量 SDK 和工具只认 OpenAI 的 `/v1/chat/completions`。JAiRouter 的 `chat` 服务可以把 OpenAI 格式的请求交给 `ollama` 适配器，由网关负责协议转换、API Key 鉴权、限流与审计。本文从零跑通一条链路：

```text
OpenAI SDK / curl  ──►  JAiRouter :8080 /v1/chat/completions
                              │  adapter: ollama
                              ▼
                      Ollama :11434 /api/chat
```

## 适用场景

- 已在本机或内网运行 Ollama，希望给模型加一层统一的 OpenAI 兼容入口。
- 有多个本地模型（或同时有云端模型），希望通过同一个网关而不是逐个暴露端口。
- 需要按调用方分发 API Key、设置配额和限流。

## 前置条件

- 已安装 Ollama，并能拉取模型，例如 `qwen2.5:7b`（显存较小的机器可换成 `qwen2.5:3b` 或 `llama3.2:3b`）。
- 可运行 JAiRouter（Docker 或 JAR），服务监听 `8080`。
- `curl`、`jq`（可选，`jq` 只用于从登录响应里取 token）。

## 第 1 步：启动 Ollama 并拉取模型

```bash
ollama pull qwen2.5:7b
curl http://localhost:11434/api/tags
```

`qwen2.5:7b` 既是 Ollama 的模型 tag，也是后面 JAiRouter 中的实例名称。

## 第 2 步：启动 JAiRouter

本地试用可以使用 dev profile（零配置、内置开发密钥）：

```bash
docker run -d --name jairouter \
  -p 8080:8080 \
  -e SPRING_PROFILES_ACTIVE=dev \
  sodlinken/jairouter:latest

curl http://localhost:8080/actuator/health
```

> **生产环境不要用 dev**。生产启动必须提供 `JWT_SECRET` 与 `INITIAL_ADMIN_PASSWORD`，否则启动门闩会拒绝启动，详见 [快速开始](../getting-started/quick-start.md)。

Docker 网络提示：如果 JAiRouter 跑在容器里、Ollama 跑在宿主机，容器内的 `localhost` 指向容器自身。Docker Desktop（Windows / macOS）可直接用 `host.docker.internal`；Linux 可在 `docker run` 时加 `--add-host=host.docker.internal:host-gateway`，然后把下文的 `baseUrl` 主机名改为 `host.docker.internal`（端口保持 11434）。若 JAiRouter 直接跑在宿主机，则保持 `http://localhost:11434`。

## 第 3 步：在 JAiRouter 中登记 Ollama 实例

先取一个管理员 JWT（dev 默认账号 `admin` / `ChangeMeOnFirstStartup123456`；生产请换成你的口令）：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)
```

通过动态配置 API 添加一个 `chat` 实例：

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

要点：

- `name` 要与上游 Ollama 的模型 tag 完全一致（这里是 `qwen2.5:7b`）。
- `path` 是 Ollama 原生聊天路径 `/api/chat`，不是 `/v1/chat/completions`。
- `adapter` 填 `ollama`；同类引擎的参数对照可看 [常用服务配置示例](../configuration/instance-examples.md)。

确认实例已登记：

```bash
curl -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/config/instance/chat
```

## 第 4 步：创建 API Key 并调用

网关的 AI 接口使用 API Key 鉴权（默认请求头 `X-API-Key`）。先在控制台 `http://localhost:8080` 的 API Key 管理页创建一把 Key（操作见 [API Key 管理](../security/api-key-management.md)）。

确认可用模型：

```bash
curl -H "X-API-Key: <JAIRouter-API-Key>" \
  http://localhost:8080/v1/models
```

发送一次 Chat Completions 请求：

```bash
curl http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <JAIRouter-API-Key>' \
  -d '{
    "model": "qwen2.5:7b",
    "messages": [{"role": "user", "content": "用一句话介绍你自己"}],
    "max_tokens": 64
  }'
```

## 第 5 步：用 OpenAI SDK 调用

**关键点：`Authorization` 在 JAiRouter 里是透传给下游推理服务的头，不当作网关凭据。** 网关凭据使用 `X-API-Key`（也可用 `X-Jairouter-Token` 传 JWT）。OpenAI SDK 默认只发 `Authorization: Bearer <api_key>`，所以需要额外注入 `X-API-Key` 头。详见 [统一 API](../api-reference/universal-api.md)。

Python：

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
    messages=[{"role": "user", "content": "用一句话介绍 JAiRouter"}],
)
print(resp.choices[0].message.content)
```

Node.js：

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
  messages: [{ role: "user", content: "用一句话介绍 JAiRouter" }],
});
console.log(resp.choices[0].message.content);
```

## 常见问题排查

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| `401` | 请求没有带 `X-API-Key`，或 Key 无效/过期 | 确认 SDK 已注入 `X-API-Key`；到控制台检查 Key 状态 |
| `404` 或 `503` | `model` 写的不是已注册实例名，或实例不健康 | 用 `GET /v1/models` 核对；检查实例列表与健康状态 |
| 上游报模型不存在 | 实例的 `name` 与 Ollama 模型 tag 不一致 | `name` 改成 `ollama list` 里的真实 tag（如 `qwen2.5:7b`） |
| 网关连不上 Ollama | Docker 容器里的 `localhost` 不是宿主机 | 使用 `host.docker.internal` 或与 Ollama 放在同一 Docker 网络 |
| 限流类 `429` | 触发了全局限流或 API Key 配额 | 见 [限流配置](../configuration/rate-limiting.md) 与 [多租户 API Key](./multi-tenant-api-keys.md) |

更多错误码见 [错误码对照表](../api-reference/error-codes.md)，通用问题见 [常见问题](../troubleshooting/common-issues.md)。

## 下一步

- 把多个模型或多个 Ollama 实例放在一个虚拟模型名后面：[vLLM 多实例负载均衡](./vllm-load-balancing.md) 中的资源池思路同样适用于 Ollama。
- 用 Docker Compose 一次启动整套环境：[Docker Compose 一键部署 Ollama + JAiRouter](./docker-compose-ollama.md)。
- 给编程助手使用：[Cline / Continue 接入本地模型](./coding-assistant-integration.md)。
