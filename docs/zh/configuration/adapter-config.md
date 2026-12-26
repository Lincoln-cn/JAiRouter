# Adapter配置指南

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-07-30
> **Git 提交**: 8374858b
> **作者**: Lincoln
<!-- /版本信息 -->

## 概述

JAiRouter 支持通过配置驱动的方式添加新的 adapter，无需编写代码。适用于所有 OpenAI 兼容的 API（如 DeepSeek、智谱、月之暗面等）。

## 适用场景

| 提供商 | API格式 | 是否适用 |
|--------|---------|----------|
| DeepSeek | OpenAI兼容 | ✅ |
| 智谱 (Zhipu/GLM) | OpenAI兼容 | ✅ |
| 月之暗面 (Moonshot) | OpenAI兼容 | ✅ |
| 百川 (Baichuan) | OpenAI兼容 | ✅ |
| 通义千问 (Qwen) | OpenAI兼容 | ✅ |
| Minimax | OpenAI兼容 | ✅ |
| Ollama（本地部署） | Ollama兼容 | ✅ |
| 继承扩展 | 基于现有adapter | ✅ |
| Anthropic Claude | Claude格式 | ❌ 需使用内置 `claude` adapter |
| Google Gemini | Gemini格式 | ❌ 需使用内置 `gemini` adapter |

### 跨协议流式：正文怎么逐块转换

`/v1/chat/completions` 这类 OpenAI 协议入站、上游却是 Claude 或 Gemini 时，网关会把上游的流式事件**逐块翻译**成 OpenAI 的 `chat.completion.chunk`（正文在 `choices[0].delta.content` 里），而不是把上游的原始事件原样当成分块透传 —— 后者会让客户端读到一堆没有 `choices` 的帧，表现为正文全空。

| 入站协议 | 上游适配器 | 流式正文 |
| --- | --- | --- |
| OpenAI（`/v1/chat/completions`） | OpenAI 兼容（`normal` 等） | 原样透传 |
| OpenAI | `claude` | 逐块翻译成 `chat.completion.chunk` |
| OpenAI | `gemini` | 逐块翻译成 `chat.completion.chunk` |
| Anthropic（`/v1/messages`） | `claude` | Anthropic 原生事件按原样透传 |

覆盖范围是正文增量与结束原因（`stop` / `length` / `content_filter`）。以下**不在**当前实现内，配了跨协议流式就要按这些边界验一遍：`tool_calls` 的分块、多模态 `parts`、上游逐块上报的 `usage`（`usage` 仍由网关在流末尾按自己的统计补一帧）、以及 Claude 的 extended thinking 事件。

---

---

## 方式一：Web页面配置（推荐）

### 步骤1：进入Adapter管理页面

1. 登录 JAiRouter 管理后台
2. 左侧菜单点击 **配置管理 → Adapter管理**

### 步骤2：新增Adapter

点击右上角 **「新增Adapter」** 按钮，填写表单：

| 字段 | 示例值 | 说明 |
|------|--------|------|
| **名称** | `deepseek` | 唯一标识，后续在实例配置中引用 |
| **类型** | `OpenAI兼容` | 大多数云端API选择此项 |
| **能力配置** | 勾选 `Chat`、`Embedding`、`流式` | 根据API支持的能力选择 |
| **Header名称** | `Authorization` | 默认值，无需修改 |
| **Header前缀** | <code>Bearer </code> | 默认值，注意后面有空格 |

点击 **「保存」** 完成创建。

### 步骤3：在实例中使用

进入 **配置管理 → 实例管理**，添加或编辑实例：

- **适配器** 下拉框中选择刚创建的 adapter（如 `deepseek`）
- **基础URL** 填写 API 地址（如 `https://api.deepseek.com`）
- **自定义头** 添加认证信息：`X-API-Key: sk-你的密钥`

### 流程示意

```
┌─────────────────────┐     ┌─────────────────────┐
│  1. Adapter管理页面  │ ──→ │  2. 新增 adapter    │
│     配置 adapter     │     │     如 deepseek     │
└─────────────────────┘     └──────────┬──────────┘
                                       │
                                       ▼
┌─────────────────────┐     ┌─────────────────────┐
│  3. 实例管理页面     │ ──→ │  4. 选择 adapter    │
│     配置实例         │     │    填写URL和密钥    │
└─────────────────────┘     └─────────────────────┘
```

---

## 方式二：YAML配置文件

### 步骤1：编辑 adapter.yml

编辑文件 `src/main/resources/config/router/adapter.yml`：

```yaml
model:
  adapter: gpustack  # 全局默认adapter

adapter-definitions:
  deepseek:
    type: openai-compatible
    capabilities:
      chat: true
      embedding: true
      streaming: true
    auth:
      header-name: Authorization
      header-prefix: "Bearer "
```

### 步骤2：在 services.yml 中使用

编辑文件 `src/main/resources/config/router/services.yml`：

```yaml
model:
  services:
    chat:
      adapter: deepseek  # 使用刚定义的deepseek adapter
      instances:
        - name: deepseek-chat
          baseUrl: https://api.deepseek.com
          path: /v1/chat/completions
          headers:
            Authorization: "Bearer sk-your-api-key-here"
          weight: 1
          status: active
```

### 步骤3：重启应用

```bash
mvn spring-boot:run -Pfast
```

---

## 常用Adapter配置示例

### DeepSeek

```yaml
adapter-definitions:
  deepseek:
    type: openai-compatible
    capabilities:
      chat: true
      embedding: true
      streaming: true
    auth:
      header-name: Authorization
      header-prefix: "Bearer "
```

### 智谱GLM（Zhipu）

```yaml
adapter-definitions:
  zhipu:
    type: openai-compatible
    capabilities:
      chat: true
      embedding: true
      streaming: true
    auth:
      header-name: Authorization
      header-prefix: "Bearer "
```

### 月之暗面（Moonshot）

```yaml
adapter-definitions:
  moonshot:
    type: openai-compatible
    capabilities:
      chat: true
      streaming: true
    auth:
      header-name: Authorization
      header-prefix: "Bearer "
```

### 自定义认证头的API

```yaml
adapter-definitions:
  custom-api:
    type: openai-compatible
    capabilities:
      chat: true
      streaming: true
    auth:
      header-name: X-API-Key: # 自定义认证头名称
      header-prefix: ""          # 无前缀
```

### Ollama兼容（本地部署）

```yaml
adapter-definitions:
  my-ollama:
    type: ollama-compatible
    capabilities:
      chat: true
      embedding: true
      streaming: true
    auth:
      header-name: Authorization
      header-prefix: "Bearer "
```

> **说明**：Ollama兼容adapter使用Ollama API格式，适用于本地部署的Ollama服务或其他兼容Ollama格式的推理引擎。

### 继承扩展（基于现有adapter）

```yaml
adapter-definitions:
  my-deepseek:
    type: extend
    parent: deepseek          # 继承deepseek adapter
    capabilities:
      chat: true
      embedding: true
      rerank: true            # 新增rerank支持
      streaming: true
    auth:
      header-name: X-API-Key: # 覆盖认证方式
      header-prefix: ""
    additional-headers:
      X-Custom-Header: "value"
```

> **说明**：继承扩展模式允许基于现有adapter创建变体，可以覆盖父adapter的能力配置、认证方式和额外请求头。

---

## 验证配置

### 通过Web页面验证

1. 进入 **开发工具 → AI 试验场 → 对话测试**
2. 选择使用了新adapter的服务和模型
3. 发送测试消息

### 通过启动日志验证（推荐）

启动完成时 `AdapterReferenceValidator` 会把 `model.adapter`、服务级 `adapter`、实例级 `adapter` 逐个与
**已注册**清单比对一次：

```text
✓ adapter 引用校验通过（未发现未注册的 adapter）
```

名字写错时（例如 `openai-compat` 少一个 `ible`）会逐条打印
`scope=instance service=chat instance=qwen3:4b adapter=openai-compat`；默认只报错不拦启动，
打开 `jairouter.config.validation.strict-mode=true` 则直接启动失败。详见
[配置校验规则](validation-rules.md)。

### 运行期：未注册 adapter 的实例不参与选路

启动期校验默认只打日志，漏网的错误引用还会留在运行时配置里（例如启动后再改实例的 `adapter`）。
从 v3.9.1 起，选路阶段会把「生效 adapter 未注册」的实例剔除，而不是等到转发阶段才失败：

```text
WARN  o.u.m.r.model.ModelServiceRegistry - 跳过 1 个生效 adapter 未注册的实例
     （service=chat, model=qwen3:4b）：qwen3:4b → no-such-adapter；
     已注册清单见 GET /api/config/adapter/list
```

- **同服务还有可用实例**：请求照常被路由到可解析的实例，只多一条 WARN 与一个计数。
- **全部候选都不可解析**：直接返回 `503`，消息里点明实例名与 adapter 名，而不是落到
  「所有实例繁忙」这类误导性文案：

  ```json
  {"error":{"message":"No routable instances for model 'qwen3:4b' in service type 'chat':
   their adapter is not registered (qwen3:4b → no-such-adapter). 请核对 model.services 下的
   adapter 配置，已注册清单见 GET /api/config/adapter/list","code":"503"}}
  ```

运维侧有两个观测点：

| 观测点 | 位置 |
| --- | --- |
| 跳过了谁、为什么 | WARN 日志（`ModelServiceRegistry`），一行列出实例名 → adapter 名 |
| 跳过了多少次 | Prometheus 指标 `jairouter_routing_adapter_unresolvable_total{service,adapter}` |

核对可用 adapter 清单：`GET /api/config/adapter/list`。实例查询接口
（`GET /api/config/instance/{serviceType}`）还会回 `adapterResolved` 与 `adapterWarning` 两个字段，
可在不改配置的前提下先看一眼某个实例的 adapter 是否可解析。

### 通过API验证

```bash
curl -X POST http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "X-API-Key: sk-your-api-key" \
  -d '{
    "model": "deepseek-chat",
    "messages": [{"role": "user", "content": "Hello"}],
    "stream": false
  }'
```

---

## API接口参考

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/config/adapter/list` | GET | 获取所有adapter列表 |
| `/api/config/adapter/{name}` | GET | 获取adapter详情 |
| `/api/config/adapter` | POST | 创建adapter |
| `/api/config/adapter/{name}` | PUT | 更新adapter |
| `/api/config/adapter/{name}` | DELETE | 删除adapter |
| `/api/config/adapter` | GET | 列出系统中所有已支持的适配器（`AdapterController:42`） |
| `/api/config/adapter/parents` | GET | 可用于继承的父 adapter 清单（`AdapterConfigController:377`） |
| `/api/config/adapter/{name}/test` | POST | 测试指定适配器的连通性；适配器不存在 ⇒ 404 `ADAPTER_NOT_FOUND`（`AdapterTestController:49`） |

### 创建Adapter API示例

```bash
curl -X POST http://localhost:8080/api/config/adapter \
  -H "Content-Type: application/json" \
  -d '{
    "name": "deepseek",
    "type": "openai-compatible",
    "capabilities": {
      "chat": true,
      "embedding": true,
      "streaming": true
    },
    "auth": {
      "headerName": "Authorization",
      "headerPrefix": "Bearer "
    }
  }'
```

---

## 非流式请求的总时长上限

`jairouter.webclient.response-timeout-seconds`（默认 `60` 秒）是 Reactor Netty 的**相邻两次网络读**上限，不是请求总时长：上游只要每 59 秒吐 1 个字节，一个非流式请求就会一直挂着，占住连接池 slot 与工作线程。

网关因此另加了一道总时长上限：

```yaml
jairouter:
  router:
    non-streaming:
      total-timeout-seconds: 600   # 默认 600 秒（10 分钟）
```

- 语义是**单次上游调用**的上限。重试在更外层（`BaseAdapter`），每次重试都会重新计时，所以最坏耗时约等于「重试次数 × 该值」。
- 重试次数有一个例外：上游返回 200 但响应体不是合法 JSON（错误码 `UPSTREAM_RESPONSE_INVALID`，见[常见问题](../troubleshooting/common-issues.md)）时，**最多换实例重试 1 次**，不受服务类型最大重试次数影响（issue #1435）。
- 默认 `600` 秒而不是 `60` 秒：非流式生成 3~5 分钟的长文本是正常场景。
- 超时后返回 `504` 与「下游服务响应超时，请稍后重试」，与连接池排队超时（`502`）区分开，排障时能直接判断是「上游慢」还是「本机排队」。
- 设为 `0` 或负数表示禁用该保护（不建议）。
- 流式请求不受这个键影响：它走 `jairouter.streaming.idle-timeout`（默认 5 分钟空闲看门狗）与流式传输层超时。

## 注意事项

1. **adapter名称**：只能包含字母、数字、下划线和横线
2. **内置adapter不可删除**：`normal`、`claude`、`gemini`、`ollama` 等是内置的
3. **配置驱动adapter可随时修改**：通过Web页面或API修改后立即生效
4. **认证方式**：内置适配器按各提供商约定发送上游凭据（例如 OpenAI 兼容适配器使用 `Authorization: Bearer {key}`）；自定义适配器可在 `auth.header-name` / `auth.header-prefix` 中覆盖。不要与网关入站的 `X-Jairouter-Token` 混淆
