# Cline / Continue 接入本地模型：用 JAiRouter 做统一入口

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

本地跑着 Ollama 或 vLLM，却想让 VS Code / JetBrains 里的编程助手直接调用？把助手指向 JAiRouter 的 OpenAI 兼容入口即可：一个 Base URL、一把 API Key、一个模型名，后端可以是任意已接入的推理引擎。

## 一个必须先知道的点：网关凭据头

JAiRouter 的 AI 接口用 **`X-API-Key: <API Key>`** 认证。而 OpenAI SDK 与多数编程助手默认只发 `Authorization: Bearer <key>`——`Authorization` 在 JAiRouter 里是**透传给下游推理服务的头，不参与网关鉴权**。如果助手只发 `Authorization`，你会收到 `401`。

所以对接编程助手时，除了填 Base URL 和 API Key，**还要确认它能发送自定义请求头 `X-API-Key`**：

- **Continue**：在模型配置里使用 `requestOptions.headers`（见下文）。较旧的 Continue 版本存在忽略该设置的已知问题，建议升级到最新版。
- **Cline / Roo Code**：在 OpenAI Compatible 提供方的设置里填写自定义请求头；部分版本没有这个输入框，遇到 `401` 请先升级，或改用下文 Continue 的配置方式。

## 通用填写规则

| 配置项 | 填写值 |
| --- | --- |
| Base URL / API Base | `http://localhost:8080/v1`（网关不在本机时换成实际地址） |
| API Key | 在 JAiRouter 控制台创建的 API Key（不是管理员登录密码） |
| Model ID / 模型 | `GET /v1/models` 返回的某个实例名，或资源池名（如 `auto-model`） |
| 自定义请求头 | `X-API-Key: <同一把 API Key>` |

先确认模型名（在终端执行）：

```bash
curl -H 'X-API-Key: <JAIRouter-API-Key>' \
  http://localhost:8080/v1/models
```

## Continue 配置

打开 Continue 的 `config.yaml`（通常位于 `~/.continue/config.yaml`，或在编辑器中通过 Continue 面板的配置入口打开），加入一个模型：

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

要点：

- `apiBase` 写完整的 `/v1` 前缀，不要写成 `http://localhost:8080`。
- `model` 必须是 JAiRouter 中已登记的实例名（上例是 Ollama 的 `qwen2.5:7b`），或资源池名 `auto-model`。
- 同时保留 `apiKey` 与 `X-API-Key`：前者让 Continue 的 OpenAI 客户端正常工作，后者是 JAiRouter 真正校验的网关凭据。
- 完成编辑相关能力需要模型具备足够能力；小参数模型在 `edit/apply` 角色上可能表现有限。

## Cline / Roo Code 配置

在扩展设置中选择 **API Provider: OpenAI Compatible**，然后：

1. **Base URL**：`http://localhost:8080/v1`
2. **API Key**：`<JAIRouter-API-Key>`
3. **Model ID**：`qwen2.5:7b`（或你的实例名 / 资源池名）
4. **Custom Headers**（如果当前版本提供该输入框）：添加
   ```json
   {"X-API-Key": "<JAIRouter-API-Key>"}
   ```
5. 点击验证/保存，然后在对话窗口发一句「你好」测试。

> 如果扩展版本没有自定义请求头能力，且升级后仍然只能发送 `Authorization`，请优先使用 Continue 方式接入；不要尝试把 API Key 改写进 `Authorization`，JAiRouter 默认不会解析它。

## 用 curl 先验证同一组参数

在配置助手之前，先用同一 Base URL / API Key / 模型名验证网关侧没有问题：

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

如果这条命令成功而助手返回 `401`，几乎可以确定是助手没有发送 `X-API-Key` 头。

## 常见问题

| 现象 | 排查 |
| --- | --- |
| 助手 `401`，但 curl 成功 | 助手只发了 `Authorization`；配置自定义头 `X-API-Key`，并升级到支持该能力的版本 |
| `404` / `503`：模型不可用 | `model` 与 `/v1/models` 返回的实例名不一致，或实例未健康；核对实例名 |
| 连接被拒绝 | 助手与网关不在同一台机器或 WSL 地址未互通；先用终端 `curl` 确认可达性，必要时把 `localhost` 换成实际 IP |
| 流式输出中断 | 客户端与模型上下文长度差异或代理超时；降低上下文、检查反向代理超时设置 |
| 补全效果差 | 本地小模型能力有限；改用在 `GET /v1/models` 中更强模型的实例，或调整提示词 |

更完整的接口说明见 [统一 API](../api-reference/universal-api.md)；Ollama 接入见 [用 Ollama 提供 OpenAI 兼容 API](./ollama-openai-gateway.md)。

## 下一步

- 给不同助手发不同的 Key 并配额管理：[多租户 API Key、配额与限流](./multi-tenant-api-keys.md)。
- 看后端模型调用量与延迟：[Prometheus + Grafana 监控](./prometheus-grafana-monitoring.md)。
