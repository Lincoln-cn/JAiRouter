# API 参考

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



JAiRouter 为各种 AI 服务提供 OpenAI 兼容的 API，以及用于配置和监控的管理 API。

## API 分类

### 1. 统一 API (`/api/v1/*`)

AI 服务的统一入口（含 OpenAI 兼容端点与多模态端点）：

- **[统一 API](universal-api.md)** - 聊天、嵌入、重排、TTS、STT、图像生成与编辑
- 与 OpenAI SDK 和工具兼容（路径前缀为 `/api/v1`）
- 一致的请求/响应格式

> 另有一组 OpenAI 原生路径 `/v1/*`，响应是下游原生 JSON（不经 `RouterResponse` 包裹），可直接作为 OpenAI SDK 的 `base_url`。除 `models`、`chat/completions`、`embeddings`、`rerank` 外，音频（`audio/speech`、`audio/transcriptions`）与图像（`images/generations`、`images/edits`）端点在这里同样提供；Anthropic 协议入口也在同一前缀下（`/v1/messages`、`/v1/messages/count_tokens`）。`/v1/debug/*` 仅在 `jairouter.debug.endpoints.enabled=true` 时装配。

### 2. 管理 API (`/api/*`)

JAiRouter 特定的管理端点：

- **[管理 API](management-api.md)** - 动态配置管理
- **[监控 API](monitoring-api.md)** - 健康检查和指标

### 3. Actuator API (`/actuator/*`)

用于监控的 Spring Boot actuator 端点：

- 健康检查
- 指标
- 应用信息

## 基础 URL

所有 API 都从您的 JAiRouter 实例提供服务：

```
http://localhost:8080
```

## 认证

**认证默认是开启的**：`jairouter.security.enabled` 默认 `true`（`config/auth/jwt.yml`），因此 `/v1/**` 需要凭据、`/api/**` 走权限校验，只有豁免清单允许匿名访问（`/actuator/health` 及其子路径、`/actuator/info`、`/actuator/prometheus`、登录接口 `POST /api/auth/jwt/login` 与 `POST /api/auth/jwt/validate`、SLA 接入的 `POST /api/auth/sla/bootstrap` 与 `POST /api/auth/sla/refresh`、`/admin/**` 与 `/favicon.ico` 静态资源 —— 见 `SecurityConfiguration.java` 与 `AnonymousEndpointPaths.java`）。配置了 CORS 允许来源时，预检请求（`OPTIONS /**`）也会被放行。Swagger / OpenAPI 文档**不**在豁免清单里，只有 `jairouter.security.docs-public=true` 时才匿名（`ApiDocsAccessPolicy.java`）。

网关自身的凭据有两种：

- `X-API-Key: <控制台创建的 API Key>`
- `X-Jairouter-Token: <JWT>`

`Authorization` 头**不参与网关认证**，它被透传给下游 AI 服务（实例级 `headers` 优先）。

确实要关闭认证时，请显式设置 `jairouter.security.enabled: false`（不建议用于生产），不要依赖「默认不需要认证」。

## 限流

限流**不是**对所有 API 生效，主要在这几处：AI 调用链路（`ServiceRequestHandler` 里的服务级限流）、`/api/auth/api-keys` 前缀（`AdminApiRateLimiter`）与 API Key 校验链（`ApiKeyValidator.validateRateLimit`，见 [错误码对照表](error-codes.md#限流错误码-rate-limit)）。

429 的响应体形状按入口面不同，`code` 取该路径实际发出的码：`/api/auth/api-keys` 的管理面限流是扁平体 `RATE_LIMIT_EXCEEDED`，API Key 校验链是 `RATE_LIMITED_API_KEY`（两者状态都是 429）。

`/v1/**`（OpenAI 面，经 `V1ErrorBodyMapper`；下面以校验链的码为例）：

```json
{
  "error": {
    "message": "...",
    "type": "rate_limit_error",
    "code": "RATE_LIMITED_API_KEY"
  }
}
```

`/api/auth/api-keys`（扁平体，**没有** `error` 包裹，见 `AdminApiRateLimiter` 的 `writeRateLimited`）：

```json
{
  "code": "RATE_LIMIT_EXCEEDED",
  "message": "..."
}
```

## 错误处理

错误响应的形状**按入口面不同**，并不存在「所有 API 统一」的错误体。

### `/v1/**`（OpenAI 面）

```json
{
  "error": {
    "message": "错误描述",
    "type": "invalid_request_error",
    "code": "INVALID_REQUEST"
  }
}
```

**没有** `param`、也**没有** `details`（`V1ErrorBodyMapper#toErrorBody` 只写 `message`/`type`/`code`）。

### `/api/**`（控制台面）

沿用 `RouterResponse`（`success` / `message` / `data` / `errorCode` / `timestamp`）：

```json
{
  "success": false,
  "message": "错误描述",
  "errorCode": "INVALID_REQUEST"
}
```

**这个面上有三种响应不使用上面的形状** —— 它们破坏的不是「按面选形状」，而是「按**谁写的**选形状」：

| 场景 | 写入方 | 实际响应体 |
|------|--------|-----------|
| 缺少 / 非法凭据（401） | 认证过滤器 | `{"error":{"message":…,"type":"authentication_error","code":"AUTH_MISSING"}}` |
| 凭据被限流（429） | 认证过滤器 | `{"error":{"message":…,"type":"rate_limit_error","code":"RATE_LIMITED_API_KEY"}}` |
| 被授权层拦下（403） | Spring Security 默认处理器 | `text/plain`，正文 `Access Denied` |

而 controller 自己抛的 403（例如 `BUILTIN_READONLY`）**是** `RouterResponse`。因此客户端的判据应是
**「顶层有没有 `error` 字段」**：有就按协议形状解析，没有就按 `RouterResponse` 解析。

### `/v1/**` 的 `type` 取值

| HTTP 状态 | `type` | 描述 |
|-----------|--------|------|
| 400 / 422 / 其他 4xx | `invalid_request_error` | 请求格式错误 |
| 401 | `authentication_error` | 认证失败 |
| 403 | `permission_error` | 权限不足 |
| 404 | `not_found_error` | 资源未找到 |
| 429 | `rate_limit_error` | 超出限流 / 配额 |
| 所有 5xx（含 503） | `api_error` | 网关或下游内部错误 |

来源：`V1ErrorBodyMapper#errorTypeOf`。**不存在** `service_unavailable`、`circuit_breaker_open` 这类 `type`。

## 内容类型

### 请求内容类型

- `application/json` - JSON 请求（绝大多数 API，含图像生成与图像编辑）
- `multipart/form-data` - 只有 `/api/v1/audio/transcriptions`（STT）声明了该消费类型

### 响应内容类型

- `application/json` - JSON 响应（绝大多数 API，含图像生成与图像编辑）

> 图像 API 的响应是 JSON（`data[].url` 或 `data[].b64_json`），**不**输出 `image/*`。TTS 接口（`POST /api/v1/audio/speech`）返回音频二进制，其 Content-Type 由所选输出格式决定。

## 请求/响应示例

### 聊天对话

**请求：**
```http
POST /v1/chat/completions
Content-Type: application/json

{
  "model": "qwen2.5:7b",
  "messages": [
    {
      "role": "user",
      "content": "你好！"
    }
  ],
  "max_tokens": 100,
  "temperature": 0.7
}
```

**响应：**
```http
HTTP/1.1 200 OK
Content-Type: application/json

{
  "id": "chatcmpl-123",
  "object": "chat.completion",
  "created": 1677652288,
  "model": "qwen2.5:7b",
  "choices": [
    {
      "index": 0,
      "message": {
        "role": "assistant",
        "content": "你好！今天我能为您做些什么吗？"
      },
      "finish_reason": "stop"
    }
  ],
  "usage": {
    "prompt_tokens": 9,
    "completion_tokens": 12,
    "total_tokens": 21
  }
}
```

## 流式响应

JAiRouter 支持聊天对话的流式响应：

**请求：**
```http
POST /v1/chat/completions
Content-Type: application/json

{
  "model": "qwen2.5:7b",
  "messages": [{"role": "user", "content": "你好！"}],
  "stream": true
}
```

**响应：**
```http
HTTP/1.1 200 OK
Content-Type: text/event-stream

data: {"id":"chatcmpl-123","object":"chat.completion.chunk","created":1677652288,"model":"qwen2.5:7b","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}]}

data: {"id":"chatcmpl-123","object":"chat.completion.chunk","created":1677652288,"model":"qwen2.5:7b","choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}

data: {"id":"chatcmpl-123","object":"chat.completion.chunk","created":1677652288,"model":"qwen2.5:7b","choices":[{"index":0,"delta":{"content":"！"},"finish_reason":"stop"}]}

data: [DONE]
```

## SDK 兼容性

JAiRouter 与 OpenAI SDK 兼容。只需更改基础 URL：

### Python (openai)
```python
from openai import OpenAI

client = OpenAI(
    base_url="http://localhost:8080/v1",
    api_key="not-needed"
)
```

### Node.js (openai)
```javascript
import OpenAI from 'openai';

const openai = new OpenAI({
  baseURL: 'http://localhost:8080/v1',
  apiKey: 'not-needed'
});
```

### curl
```bash
curl -X POST http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model": "qwen2.5:7b", "messages": [{"role": "user", "content": "你好！"}]}'
```

## API 版本化

JAiRouter 沿用 OpenAI 的 API 版本化方式：

- 当前版本：`v1`
- AI 调用面以 `/v1/`（原生）与 `/api/v1/`（统一面，`RouterResponse` 包裹）为前缀；管理面是 `/api/*`、监控面是 `/actuator/*`，三者版本策略相互独立
- 未来版本只做增量、并保持向后兼容

## 分页

结果集可能无限增长的端点采用分页，其余端点返回纯数组。两个分页示例：

```http
GET /api/config/circuit-breaker/history?page=0&size=20
GET /api/security/blacklist/list?page=0&size=20
```

`page` 默认 `0`、`size` 默认 `20`。返回体仍是常见的 `RouterResponse` 信封，`data` 里是
**扁平的** Spring Data `Page` —— 分页字段与 `content` 同级，**没有**嵌套的 `page` 对象：

**响应：**（字段取自真实调用）
```json
{
  "success": true,
  "message": "...",
  "data": {
    "content": [ ],
    "empty": true,
    "first": true,
    "last": true,
    "number": 0,
    "numberOfElements": 0,
    "size": 20,
    "pageable": { },
    "sort": { },
    "totalElements": 0,
    "totalPages": 0
  },
  "timestamp": "2026-10-13 17:31:28"
}
```

⚠️ 不是所有列表端点都分页。`GET /api/config/instance/{serviceType}`（实例管理）返回**完整数组**，
会忽略 `page`/`size`，返回形状见[管理 API](management-api.md#instance-management)。

## CORS 支持

跨源访问默认**没有**全局开启：`jairouter.security.cors.allowed-origins` 留空时，全局安全链关闭 CORS
（`SecurityConfiguration#securityWebFilterChain`：`cors(cors -> cors.disable())`），实际生效的是各控制器上的
`@CrossOrigin(origins = "*")` 注解，这些注解位于路由/管理控制器（`Adapter*Controller`、`PoolConfigController`、
`RuleConfigController`、`RuleTemplateController`、`ModelInfoController`、`ModelCallStatsController`、
`ModelStatsController`、`ServiceTypeController`）。

⇒ 只有这些端点会带 `Access-Control-Allow-Origin: *`。没有该注解的端点（例如
`ServiceTypeInstanceController` 的 `/api/config/instance/**`、认证端点、`/actuator/**`）不返回 CORS 头，
其他源的浏览器无法直接调用它们。

前后端分离部署时，把逗号分隔的完整来源写进
`jairouter.security.cors.allowed-origins`（例如 `"http://localhost:5173,https://console.example.com"`）——
此时安全链改用这组来源作为全局 CORS 配置，并放行预检 `OPTIONS`，对所有端点生效（默认值见
`config/security/security-base.yml`）。如果只是个别端点需要跨源，反向代理或显式注解更稳妥。

## 健康检查

检查 API 健康状态：

```http
GET /actuator/health
```

**响应：**
```json
{
  "status": "UP",
  "components": {
    "diskSpace": {"status": "UP"},
    "ping": {"status": "UP"}
  }
}
```

## 下一步

- **[统一 API](universal-api.md)** - OpenAI 兼容端点
- **[管理 API](management-api.md)** - 配置管理
- **[监控 API](monitoring-api.md)** - 健康和指标
- **[OpenAPI 规范](openapi-spec.md)** - 交互式 API 文档