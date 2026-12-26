# 状态持久化配置

<!-- 版本信息 -->
> **文档版本**: 2.0.0
> **最后更新**: 2026-12-26
> **Git 提交**: -
> **作者**: Lincoln
<!-- /版本信息 -->

> 适用版本：v3.11.x

---

## 概述

JAiRouter 的状态持久化采用 **三层退坡策略**，用于熔断器和负载均衡器状态的持久化存储：

```
Redis (Tier 1) → H2 (Tier 2) → File (Tier 3)
```

- **Tier 1 (Redis)**：可选的分布式共享状态层，需要多副本共享状态时启用。
- **Tier 2 (H2)**：通过 `StoreManager` 始终启用的默认退坡层。
- **Tier 3 (File)**：可选的最后兜底层，将状态写入未压缩的 JSON 文件。

---

## 配置项

配置文件位置：`src/main/resources/config/persistence/state-persistence-base.yml`。

本配置树中**只有以下四个键会被运行时读取**：

| 键 | 默认值 | 说明 |
|----|--------|------|
| `jairouter.persistence.redis.enabled` | `false` | 是否注册 Redis 状态层（Tier 1）；还需要可用的 Redis 连接 |
| `jairouter.persistence.file.enabled` | `true` | 是否注册文件存储层（Tier 3） |
| `jairouter.persistence.file.path` | `./data/state` | 文件存储目录 |
| `jairouter.persistence.recovery.enabled` | `true` | 是否启用状态恢复服务：应用就绪后自动恢复，并提供手动恢复能力 |

```yaml
jairouter:
  persistence:
    redis:
      enabled: false      # Tier 1：多副本共享状态时开启
    file:
      enabled: true       # Tier 3：文件兜底
      path: ./data/state  # 文件存储路径
    recovery:
      enabled: true       # 启用启动恢复与恢复 API
```

> H2 层始终启用，不提供本配置树下的独立开关、路径或库名。旧版示例中的
> `jairouter.persistence.enabled`、`h2.*`、`redis.{host,port,database,password,timeout,ttl-days}`、
> `file.compress`、`recovery.{auto-on-startup,timeout,parallel}`、`fallback.*`
> 均不存在于当前实现中，设置后不会生效。

### Redis 连接与 TTL

`jairouter.persistence.redis.enabled` 只控制是否注册 Redis 状态层；连接地址、认证和连接池配置来自共享的
Spring Boot Redis 配置 `spring.data.redis.*`（见 `config/security/persistence-base.yml`，支持
`REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD`、`REDIS_DATABASE` 环境变量）。

状态层写入 Redis 时 TTL 固定为 **7 天**，没有单独的状态 TTL 配置键；连接超时也不是状态持久化的独立配置项。

### 文件层

文件层以未压缩 JSON 写入 `jairouter.persistence.file.path` 指定的目录；没有压缩开关。

---

## 运行语义

### 选层

- 启动完成后，在已启用的存储层中按 Redis → H2 → File 的优先级探测健康状态，并选用首个可用层。
- Redis 或文件层未启用/不健康时回退到始终存在的 H2；选层在后台执行，不阻塞应用启动。
- 可通过管理 API 手动刷新健康缓存或把当前层切换到健康的目标层。

### 退坡

- 运行中写、读等操作失败时，按优先级即时切到更低层的已启用存储层。
- 退坡后不会在后台定期重试高层、自动切回 Redis，也不会在 Redis 恢复后自动回同步。
  需要时使用管理 API 手动刷新/切换；如需后台回切或同步，需要先设计并实现相应能力。

### 状态恢复

- `jairouter.persistence.recovery.enabled=true` 时，应用就绪后自动从当前持久化层恢复状态。
- 恢复过程按存储层逐项执行，使用固定的阻塞超时与执行方式，不提供启动开关、超时或并行度配置。
- 关闭该开关会移除恢复服务；手动恢复 API 返回恢复服务已禁用。

---

## API 端点

| 端点 | 方法 | 说明 |
|------|------|------|
| `/api/state-persistence/status` | GET | 获取当前存储层与持久化状态 |
| `/api/state-persistence/details` | GET | 获取状态详情列表 |
| `/api/state-persistence/tiers` | GET | 获取各层健康状态 |
| `/api/state-persistence/tiers/refresh` | POST | 刷新各层健康缓存 |
| `/api/state-persistence/tiers/switch/{tier}` | POST | 切换到指定存储层（`redis` / `h2` / `file`） |
| `/api/state-persistence/recovery/all` | POST | 手动触发全部恢复 |
| `/api/state-persistence/recovery/circuit-breaker/{instanceId}` | POST | 恢复单个熔断器状态 |
| `/api/state-persistence/recovery/load-balancer/{serviceType}` | POST | 恢复单个负载均衡器状态 |

### 示例请求

```bash
curl -X GET http://localhost:8080/api/state-persistence/status \
  -H "X-Jairouter-Token: {token}"

curl -X POST http://localhost:8080/api/state-persistence/recovery/circuit-breaker/ollama-1
```

---

## 最佳实践

### 生产环境

- 需要多副本共享状态时：将 `jairouter.persistence.redis.enabled` 设为 `true`，并把 `spring.data.redis.*` 指向可用实例。
- 可按需保留 `file.enabled=true` 作为最低层兜底，或设为 `false` 关闭文件层；H2 始终存在。
- 变更 Redis 连接、把层切回高层属于运维动作，需通过 `spring.data.redis.*` 与 `/tiers/refresh`、`/tiers/switch/{tier}` 完成。

### 开发环境

```yaml
jairouter:
  persistence:
    redis:
      enabled: false
    file:
      enabled: false
    recovery:
      enabled: true
```

只使用内置 H2 与启动恢复时即可这样配置，不需要设置其他旧字段。

---

## 相关文档

- [熔断器配置](circuit-breaker.md)
- [限流配置](rate-limiting.md)
- [存储配置](store-config.md)

---

## 变更记录

| 版本 | 日期 | 变更内容 |
|------|------|----------|
| 2.0.0 | 2026-12-26 | 按运行时实际读取的键重写配置说明，移除未生效的 Redis/H2/文件/恢复/退坡字段；说明选层、退坡与恢复的真实行为（#2080） |
| 1.0.0 | 2026-04-26 | 状态持久化配置文档初始版本 |
