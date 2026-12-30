# 多租户 API Key、配额与限流（团队共用网关）

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

当多个团队、多个应用共用一个 JAiRouter 时，最典型的管理诉求是：**给每个团队发一把独立的 API Key，按 Key 限制每日 token / 每日请求 / 每分钟请求，并能在控制台看到每个 Key 的用量。** 本文把配置位置、操作路径、验证方法和告警指标一次说清。

## 能力速览

- 按 Key 配额字段：`daily-token-limit`（每日 token 上限）、`daily-request-limit`（每日请求上限）、`rate-limit-per-minute`（每分钟请求上限）、`quota-alert-threshold`（配额告警阈值，0.0–1.0，如 `0.8` 表示用到 80% 告警）。
- 值为 `0` 表示**不限制**；配额计数在每天 `00:00:00` 重置。
- 超出每日配额或每分钟限流时返回 HTTP `429`；限流响应会带 `X-RateLimit-*` 与 `Retry-After` 头。
- 默认未启用 Redis 时，限流计数器是单副本内存态；多副本部署需要开启分布式限流（`jairouter.ratelimit.distributed.enabled`，依赖 Redis）。

## 方式一：控制台配置（推荐）

1. 用管理员账号登录控制台 `http://localhost:8080`。
2. 进入 **安全 → API 密钥**，新建或编辑一把 API Key，在「配额」区域选择预设（不限制 / 开发 / 标准 / 严格）或手动填写：
   - 每日 Token 配额
   - 每分钟请求上限
   - 告警阈值（0.0–1.0）
3. 保存后立即生效。
4. 查看用量：**运行观测 → 用量统计 → 配额使用**，可看到每个 Key 的当日 token 用量、请求数与是否告警。

## 方式二：YAML 声明式配置

在 `jairouter.security.api-key.keys[]` 中加入一把带配额的 Key（示例值请替换为你自己的真实密钥）：

```yaml
jairouter:
  security:
    api-key:
      enabled: true
      header-name: "X-API-Key"
      keys:
        - key-id: team-a-dev
          key-value: "sk-replace-with-your-own-key-a"
          description: "团队 A 开发环境"
          permissions:
            - READ
          expires-at: "2027-12-31T23:59:59"
          enabled: true
          daily-token-limit: 1000000
          rate-limit-per-minute: 60
          quota-alert-threshold: 0.8
        - key-id: team-b-prod
          key-value: "sk-replace-with-your-own-key-b"
          description: "团队 B 生产环境"
          permissions:
            - READ
          expires-at: "2027-12-31T23:59:59"
          enabled: true
          daily-token-limit: 50000000
          rate-limit-per-minute: 600
          quota-alert-threshold: 0.9
```

说明：

- 未写 `permissions`、`expires-at` 的 Key 会按系统默认（无权限/默认过期天数）处理，生产环境建议显式写出。
- 不要把真实密钥提交进 Git；生产环境用密钥管理或控制台生成。
- 修改配置文件后重启/触发配置重载生效；用控制台或 API 修改无需重启。

## 方式三：用管理 API 动态调整配额

管理员 JWT 通过 `X-Jairouter-Token` 头传给管理面：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)

# 查看某个 Key 的配额
curl -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/auth/api-keys/team-a-dev/quota

# 调整为：每日 2,000,000 token、每分钟 120 次、阈值 0.9（0 表示不限制；阈值范围 0.0–1.0）
curl -X PUT http://localhost:8080/api/auth/api-keys/team-a-dev/quota \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "dailyTokenLimit": 2000000,
    "dailyRequestLimit": 0,
    "rateLimitPerMinute": 120,
    "quotaAlertThreshold": 0.9
  }'
```

批量或全量重置当日配额：

```bash
curl -X POST http://localhost:8080/api/auth/api-keys/quota/reset-all \
  -H "X-Jairouter-Token: $TOKEN"
```

> 不同版本的接口路径可能略有差异；控制台「配额」弹窗里每次变更也会调用对应 API，可在浏览器网络面板确认具体路径。

## 验证配额与限流

先用一个较小的配额测试（例如 `rate-limit-per-minute: 3`），在 1 分钟内连续发送 5 次 chat 请求：

```bash
for i in 1 2 3 4 5; do
  curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8080/v1/chat/completions \
    -H 'Content-Type: application/json' \
    -H 'X-API-Key: <team-a的API Key>' \
    -d '{"model":"qwen2.5:7b","messages":[{"role":"user","content":"hi"}],"max_tokens":4}'
done
```

预期前 3 次为 `200`，后 2 次为 `429`。观察响应头：

```bash
curl -i http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <team-a的API Key>' \
  -d '{"model":"qwen2.5:7b","messages":[{"role":"user","content":"hi"}],"max_tokens":4}'
```

超限时重点看：`X-RateLimit-Remaining-Requests`（剩余可请求次数）、`X-RateLimit-Reset-Requests`（窗口重置时间）、`Retry-After`，以及响应体的 `rate_limit_exceeded` 错误码。错误体字段以 [错误码对照表](../api-reference/error-codes.md) 为准。

想验证每日 token 配额：把 `daily-token-limit` 调到很小的值（如 `200`），多发几次含长回答的请求，直到返回 `429`（每日 token 用尽，错误信息包含当日已用 token 与配额）。注意部分响应统计 token 需要等上游返回 usage，流式请求在结算时计入。

## 多副本部署的分布式限流

单进程内存计数只在单个 JAiRouter 副本内有效。多副本同时对外服务时，请开启：

```yaml
jairouter:
  ratelimit:
    distributed:
      enabled: true
```

该开关依赖 Redis（应用的 Redis 连接配置）。分布式计数器超时（默认 50ms）时的失败语义由系统配置决定；升级前请先在测试环境验证 Redis 连通性与延迟。

## 监控与告警指标

Prometheus 暴露（`/actuator/prometheus`）中与 API Key 相关的指标：

- `jairouter_security_api_key_daily_token_usage`：当前 API Key 的当日 token 用量
- `jairouter_security_api_key_daily_request_count`：当日请求数
- `jairouter_security_api_key_quota_exceeded_total`：API Key 配额被拒绝的次数

此外，`jairouter_rate_limit_events_total`、`jairouter_rate_limit_remaining`、`jairouter_rate_limit_usage_ratio` 可用于全局/服务级限流观察。配合 [Prometheus + Grafana 监控](./prometheus-grafana-monitoring.md) 可以做一个「各团队 Key 用量排行榜」面板。

## 常见问题

| 现象 | 排查 |
| --- | --- |
| 设置配额后仍然无限流 | 值是 `0` 表示不限制；确认改的是当前 Key；多副本需启用分布式限流 |
| 第 1 分钟就被拒 | `rate-limit-per-minute` 太小，或同一 Key 被多个应用共享；给每个团队/应用单独发 Key |
| 返回 403 而不是 429 | 这是权限/角色问题，不是配额问题；检查 Key 的 `permissions` 与接口所需权限 |
| 控制台看不到用量 | 刚用量很小或尚未到聚合周期；也可直接看 Prometheus 指标 `jairouter_security_api_key_daily_token_usage` |
| 次日仍然超限 | 配额按自然日 `00:00:00` 重置；请确认服务器时区，或用重置 API 手动清零 |

## 下一步

- 限流算法与全局配额配置详解：[限流配置](../configuration/rate-limiting.md)、[配额管理](../configuration/quota.md)。
- 用编程助手消费这些 Key：[Cline / Continue 接入本地模型](./coding-assistant-integration.md)。
- 完整的 API Key 生命周期（创建、吊销、过期）：[API Key 管理](../security/api-key-management.md)。
