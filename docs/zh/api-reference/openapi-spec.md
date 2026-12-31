# OpenAPI 规范文档

<!-- 版本信息 -->
> **文档版本**: 1.1.0  
> **最后更新**: 2027-01-01  
> **作者**: Lincoln
<!-- /版本信息 -->

JAiRouter 使用 SpringDoc OpenAPI 3 根据控制器与模型注解生成 OpenAPI 规范，并提供 Swagger UI 供本地开发时查看接口。

## 访问入口

以 `dev` profile 启动后，默认入口如下：

| 入口 | 地址 | 用途 |
|------|------|------|
| Swagger UI | `http://localhost:8080/swagger-ui.html` | 交互式查看接口与参数 |
| OpenAPI JSON | `http://localhost:8080/v3/api-docs` | 客户端生成、接口核对、自动化导入 |
| OpenAPI YAML | `http://localhost:8080/v3/api-docs.yaml` | 偏好 YAML 的工具链 |

> **认证默认关闭公开访问。** `jairouter.security.docs-public` 默认是 `false`；实测在默认配置下，以上三个入口在未认证时均返回 `401`。通过控制台的登录与授权后，或由受信任的本地调试客户端携带管理凭证访问。
>
> 仅本地开发调试时可临时设置 `--jairouter.security.docs-public=true` 或配置 `jairouter.security.docs-public: true` 允许匿名读取。该设置会公开路由、参数和模型结构，不应直接用于公网生产环境。

## 实际生成内容

以下是在 v3.12 代码基线上，以 `dev` profile、`jairouter.security.docs-public=true` 读取 `/v3/api-docs` 的实测样本（2027-01-01）：

- `openapi` 为 **3.1.0**；默认 `info.title` 为 `OpenAPI definition`，`info.version` 为 `v0`。
- **348** 个路径、**402** 个操作、**323** 个 schema，JSON 约 292 KB。
- 按 HTTP 方法：GET 209、POST 119、PUT 43、DELETE 28、PATCH 3。
- `servers` 由请求生成，样本中为 `http://127.0.0.1:18084`；经反向代理访问时请结合实际入口核对。
- 当前响应没有声明 `securitySchemes`，因此 Swagger UI 不提供自动注入凭证的 **Authorize** 控件。

路径、标签和 schema 会随控制器、配置开关和接口演进变化，上表是版本快照而非永久契约。核对当前实例时，可先获取规范再统计：

```bash
TOKEN='<管理员令牌>'
curl -sS -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/v3/api-docs -o openapi.json
python -c "import json; d=json.load(open('openapi.json', encoding='utf-8')); ops=[(p,m.upper()) for p,v in d['paths'].items() for m in v if m.lower() in {'get','post','put','delete','patch','head','options','trace'}]; print(d.get('openapi'), len(d['paths']), len(ops), len(d.get('components',{}).get('schemas',{})))"
```

在默认安全配置下，应先用控制台登录或授权的脚本获取有效令牌，再执行上述请求；不带凭证会得到 `401`，无法导出规范。

## SpringDoc 配置

`src/main/resources/application-dev.yml` 中的开发配置：

```yaml
springdoc:
  swagger-ui:
    path: /swagger-ui.html
    tags-sorter: alpha
    operations-sorter: method
  api-docs:
    path: /v3/api-docs
  packages-to-scan: org.unreal.modelrouter
  show-actuator: true
  cache:
    disabled: true
```

其中 `packages-to-scan` 必须包含实际存在控制器的父包；如果误填为空包，规范可能返回 `200` 但 `paths` 为空，Swagger UI 也看不到接口。

## 接口范围

规范覆盖主要 HTTP 面，而不是只有模型调用协议：

| 路径前缀 | 代表内容 |
|----------|----------|
| `/v1/**` | 原生模型协议，如 OpenAI 兼容聊天、模型列表、嵌入、重排、Anthropic 消息、图像、音频等 |
| `/api/v1/**` | 控制台使用的版本化 API |
| `/api/config/**` | 供应商、实例、路由、策略等配置接口 |
| `/api/monitoring/**`、`/api/tracing/**` | 监控、追踪与运行观测接口 |
| `/api/security/**`、`/api/auth/**` | 安全、审计与认证管理接口 |
| `/api/call-history/**`、`/api/model-stats/**` | 调用记录与模型统计接口 |
| `/api/state-persistence/**`、`/api/exceptions/**` | 状态持久化与异常查询接口 |
| `/api/loadbalancer/**`、`/api/rate-limiter/**`、`/api/token-usage/**` | 负载均衡、限流与用量接口 |
| `/api/models/**`、`/api/services/**`、`/api/cluster/**`、`/api/dashboard/**`、`/api/health-status/**` | 模型、服务、集群、概览与健康状态 |
| `/actuator/**` | actuator 健康与指标端点；`show-actuator: true` 时一并生成 |

本版本实测顶层 `tags` 有四十余项，既有 `统一模型接口`、`OpenAI 原生接口`、`Anthropic 原生接口`、`API Key Management` 等明确分组，也有从控制器类名回退生成的标签。具体分组以导入的规范为准，不要把某个固定标签数量当作版本契约。

## 使用方式

- **查看接口**：登录控制台后打开 Swagger UI；在默认安全配置下直接访问会得到 `401`。公开模式只用于本地开发。
- **调用受保护接口**：当前生成的规范没有声明安全方案，Swagger UI 的 **Try it out** 不会自动附加 JAiRouter 凭证。推荐使用 `curl`、Postman、Insomnia 或生成的客户端，并按接口认证要求添加 `X-Jairouter-Token` 或 `Authorization` 等请求头。
- **生成客户端**：先将规范导出为 `openapi.json`，再按需使用 OpenAPI Generator 等工具。生成前确认 `servers`、接口路径和凭证头符合实际部署方式。
- **纳入变更检查**：接口或 DTO 改动后，可重新拉取规范并比较路径、方法、必填字段和响应 schema。不要只靠页面是否能打开判断接口是否完整。

## 故障排查

| 现象 | 排查方向 |
|------|----------|
| `/swagger-ui.html`、`/v3/api-docs` 返回 `401` | 默认 `docs-public=false`；先完成认证，或仅在本地开发时显式放行 |
| Swagger UI 打开但没有接口 | 检查 `springdoc.api-docs.packages-to-scan` 是否覆盖实际控制器包，以及当前 profile 是否加载了 SpringDoc 配置 |
| 看到旧接口或字段 | 开发配置已禁用 SpringDoc 缓存；确认访问的是当前运行实例，并在重新构建、重启后刷新或重新导出 |
| 返回的 `servers` 不是公网域名 | 该字段来自请求；为外部访问准备网关前缀、代理转发头或导入后修改规范 |
| 页面看不到 Authorize 按钮，在线调用返回 `401`/`403` | 当前生成的规范未声明 `securitySchemes`；改用客户端携带凭证调用，不要依赖页面自动授权 |
| 接口被安全策略拒绝 | `/api/**` 与控制台接口受认证及权限规则保护；确认所用凭证和角色具有对应权限，不要通过 `docs-public` 绕过业务鉴权 |

调试 SpringDoc 生成过程时，可在本地临时开启日志：

```yaml
logging:
  level:
    org.springdoc: DEBUG
```

## 相关链接

- [SpringDoc OpenAPI 官方文档](https://springdoc.org/)
- [OpenAPI 规范](https://spec.openapis.org/oas/v3.1.0)
- [Swagger UI 文档](https://swagger.io/tools/swagger-ui/)
- [OpenAPI Generator](https://openapi-generator.tech/)
