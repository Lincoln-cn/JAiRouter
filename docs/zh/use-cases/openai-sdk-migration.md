# OpenAI SDK 迁移到 JAiRouter 的检查清单

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

已经用官方 `openai` SDK 写好的应用，想切到自建网关（本地 Ollama / vLLM / 云端模型统一走 JAiRouter）？迁移量通常很小：**改 `base_url`、补一个 `X-API-Key` 头、把 `model` 换成网关注册名**。本文是一份逐项检查清单，照着过一遍就能排掉绝大多数 401/404。

## 第 1 步：改 Base URL

| 原来 | 迁移后 |
| --- | --- |
| `https://api.openai.com/v1` | `http://localhost:8080/v1` |

SDK 会在此基础上拼接 `/chat/completions`、`/models` 等路径，所以 `base_url` 必须以 `/v1` 结尾；写少了会 404（网关没有裸的 `/chat/completions`）。

## 第 2 步：补 `X-API-Key` 请求头

这是迁移中最容易踩的点：

- OpenAI SDK 把 `api_key` 放在 `Authorization: Bearer <key>` 里发送；
- JAiRouter 的网关凭据是 **`X-API-Key: <API Key>`**（或 `X-Jairouter-Token: <JWT>`）；
- `Authorization` 在 JAiRouter 中**保留并透传给下游 AI 服务**，不是网关鉴权头。

在 SDK 里设置默认请求头即可，Python 与 Node 写法如下，`apiKey` 与 `X-API-Key` 填同一把在 JAiRouter 控制台创建的 API Key。

Python：

```python
from openai import OpenAI

API_KEY = "<JAIRouter-API-Key>"

client = OpenAI(
    base_url="http://localhost:8080/v1",
    api_key=API_KEY,
    default_headers={"X-API-Key": API_KEY},
)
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
```

> 如果你的下游推理服务需要自己的 `Authorization`（例如受保护的 vLLM），保持上面的 `default_headers` 方式即可：SDK 发的 `Authorization: Bearer <apiKey>` 会原样透传，实例级 `headers` 若配置则会进一步覆盖。

## 第 3 步：把 Model 换成网关注册名

`model` 必须与 JAiRouter 里登记的**实例名**或**资源池名**完全一致，JAiRouter 不做模型别名映射。

```bash
curl -H 'X-API-Key: <JAIRouter-API-Key>' \
  http://localhost:8080/v1/models
```

从返回列表（或控制台实例管理页）里挑一个 ID，替换原来代码里写死的 `gpt-4o`、`gpt-4o-mini` 等。使用资源池时可以直接写池名（如 `auto-model`），由网关决定落到哪个后端实例。

## 第 4 步：确认接口覆盖面

JAiRouter 的 `/v1` 面目前提供：

| 能力 | 接口 |
| --- | --- |
| 模型列表 | `GET /v1/models` |
| 对话补全 | `POST /v1/chat/completions` |
| 文本向量 | `POST /v1/embeddings` |
| 重排序 | `POST /v1/rerank` |

如果你的应用只用 Chat Completions（及 Embeddings），迁移基本无感。以下 OpenAI 平台特性**不属于** `/v1` 面，需要另行处理：

- 语音（TTS / STT）：使用 `/api/v1/audio/speech`、`/api/v1/audio/transcriptions`，不是 OpenAI 路径；
- 图像生成 / 编辑：使用 `/api/v1/images/generations`、`/api/v1/images/edits`；
- Files、Assistants、Batch 等平台级接口：不在网关统一代理范围内。

接口与请求字段的完整说明见 [统一 API](../api-reference/universal-api.md)。

## 第 5 步：流式与超时

流式对话仍然使用标准 `stream=True`：

```python
stream = client.chat.completions.create(
    model="qwen2.5:7b",
    messages=[{"role": "user", "content": "写一首关于网关的四行诗"}],
    stream=True,
)
for chunk in stream:
    if chunk.choices and chunk.choices[0].delta.content:
        print(chunk.choices[0].delta.content, end="")
```

建议检查：

- 应用侧/反向代理侧的超时是否足够（上游推理可能慢于公网 OpenAI）；
- 流式响应的异常会以错误事件/异常终止，客户端要有兜底（捕获后重试或降级）；
- 网关侧若触发限流，SDK 会按状态码抛异常，处理 `429` 与 `Retry-After`。

## 第 6 步：错误处理

- 认证失败（`401`）：检查 `X-API-Key` 头是否真的发出；
- 模型不存在 / 不可用（`404` / `503`）：检查 `model` 与 `/v1/models`；确认对应实例健康；
- 触发配额 / 限流（`429`）：按 Key 配额策略限额，或调整应用的并发与退避；
- 5xx：配合 [Prometheus + Grafana 监控](./prometheus-grafana-monitoring.md) 观察错误率。

错误码与错误体字段见 [错误码对照表](../api-reference/error-codes.md)。

## 迁移验收清单

- [ ] `GET /v1/models` 可用，`model` 使用返回的实例名或池名；
- [ ] 应用代码中所有 OpenAI 客户端（含后台任务、定时任务、脚本）都补了 `X-API-Key` 头；
- [ ] `base_url` 以 `/v1` 结尾，且能区分测试/生产环境的网关地址；
- [ ] 非流式与流式各验证一条请求；
- [ ] `429`、`401`、`503` 分支各有重试/告警处理；
- [ ] 若使用多实例：确认资源池配置生效（见 [vLLM 多实例负载均衡](./vllm-load-balancing.md)）。

## 常见问题

| 现象 | 原因 |
| --- | --- |
| 一切正常但返回 404 | `base_url` 少了 `/v1`，或 `model` 不是已注册实例名 |
| `401` 但 SDK 明明设置了 `api_key` | SDK 只发了 `Authorization`；需要额外注入 `X-API-Key` 头 |
| 迁移后响应 `model` 与请求不同 | 使用了资源池：响应回显实际选中的实例模型名，属预期 |
| 返回 `429` | 触发了按 Key 或全局的限流 / 配额；见 [多租户 API Key、配额与限流](./multi-tenant-api-keys.md) |

## 下一步

- 给不同应用分配独立 API Key 与配额：[多租户 API Key、配额与限流](./multi-tenant-api-keys.md)。
- 接入编码助手：[Cline / Continue 接入本地模型](./coding-assistant-integration.md)。
