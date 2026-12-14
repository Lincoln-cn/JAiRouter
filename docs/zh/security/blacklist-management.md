# 安全黑名单管理指南

<!-- 版本信息 -->
> **文档版本**: 1.9.0
> **最后更新**: 2026-12-02
> **Git 提交**: fe9aa575
> **作者**: Lincoln
<!-- /版本信息 -->

## 概述

JAiRouter 的**安全黑名单**是一套统一的黑名单台账：把要管理的目标（IP 地址、设备标识；历史遗留的令牌行仍可查看）登记到 `security_blacklist` 表，并提供管理面接口用于增删查、统计与过期清理。

它解决的是「**把阻断对象集中登记并可审计**」的问题，本身不承担请求链路上的自动拦截——两者的边界见下一节，请先读完再决定怎么用它。

## 能力边界（重要）

| 事项 | 当前状态 |
|------|----------|
| 黑名单台账（增删查改、统计、过期标记） | ✅ 已实现，即本页 API |
| 控制台管理页 | ✅ 已实现，路径 `/security/blacklist`（权限码 `security:blacklist:read` / `security:blacklist:manage`） |
| **IP 维度的自动拦截** | ⚠️ 已实现但默认关闭：`IpBlacklistEnforcementFilter` 在请求链路上调用 `isIpInBlacklist(...)`，受 `jairouter.security.blacklist.ip-enforcement-enabled` 控制（默认 `false`，只记录、不拦截） |
| **设备维度的自动拦截** | ⚠️ `isDeviceInBlacklist(...)` 当前无自动调用方 |
| **JWT 令牌维度的拦截** | ✅ 生效，但走的是**另一套**实现（见下） |
| 专用监控指标 | ⚠️ 当前未导出 Micrometer 指标 |

### 两套「令牌黑名单」不要混用

- **本页这套**（`/api/security/blacklist`，表 `security_blacklist`，类型 `IP`/`DEVICE`，数据库另保留历史 `TOKEN` 行）：面向管理员的统一台账；`TOKEN` 类型的新增会被拒绝（issue #1863），历史 `TOKEN` 行仍可查询与移除。
- **JWT 鉴权链路那套**（`jairouter.security.jwt.blacklist-enabled`，Redis + JPA 双实现）：由 `DefaultJwtTokenValidator` 在每次令牌校验时调用，**这才是让令牌立即失效的原因**。

撤销单个 JWT 令牌请使用 [JWT 认证](jwt-authentication.md) 中的 `/api/auth/jwt/revoke` 系列接口；本页不再接受 `TOKEN` 类型新增（返回 `INVALID_PARAM`）。

**若需要在网关入口阻断 IP**：本页已接入请求链路，但 `jairouter.security.blacklist.ip-enforcement-enabled` 默认为 `false`（只记录、不拦截）——将其设为 `true` 后登记在册的 IP 才会被 403 拦截；也可以直接在上游反向代理 / WAF 配置阻断。

## 黑名单类型

| 类型（`blacklistType`） | 说明 | 目标值形态 | 匹配方式 | 是否自动拦截 |
|------|------|-----------|---------|-------------|
| `TOKEN` | JWT 令牌（历史遗留） | 历史值（入库时同时落 SHA-256 到 `target_hash`） | 哈希精确匹配 | 否（不参与拦截；新增被拒） |
| `IP` | 客户端 IP | IPv4 / IPv6 地址字符串 | 字符串精确匹配 | 是（需开启 `ip-enforcement-enabled`，默认关闭） |
| `DEVICE` | 设备标识 | 设备指纹 / User-Agent 摘要等 | 字符串精确匹配 | 否（当前无调用方） |

> 注：不支持 `USER` 类型，也不做 CIDR 网段或 IP 范围匹配——`target_value` 是精确匹配的字符串。数据库层用 `check (blacklist_type in ('TOKEN','IP','DEVICE'))` 强约束；其中 `TOKEN` 只为历史行保留，新增会返回 `INVALID_PARAM`。

## 数据模型

表 `security_blacklist`（唯一约束 `(blacklist_type, target_value)`，同一类型下同一目标不可重复登记）：

| 列 | 类型 | 说明 |
|----|------|------|
| `id` | bigint identity | 主键 |
| `blacklist_type` | varchar(20) | `IP` / `DEVICE`（历史行可为 `TOKEN`） |
| `target_value` | varchar(255) | 目标值（IP、设备标识；历史 `TOKEN` 行另有其值） |
| `target_hash` | varchar(255) | SHA-256（用于快速匹配，不改变 `target_value` 的存储） |
| `user_id` | varchar(255) | 关联用户 |
| `reason` | varchar(1000) | 加入原因 |
| `risk_level` | varchar(20) | `LOW` / `MEDIUM` / `HIGH` / `CRITICAL` |
| `status` | varchar(20) | `ACTIVE` / `EXPIRED` / `REMOVED` |
| `source` | varchar(50) | `MANUAL` / `AUTO` / `SYSTEM` |
| `metadata` | varchar(2000) | 附加信息 |
| `added_by` | varchar(255) | 添加者（取当前登录主体名，未认证时为 `system`） |
| `added_at` / `created_at` / `updated_at` | timestamp | 时间戳 |
| `expires_at` | timestamp，可空 | 过期时间；为空表示永久 |

字段语义补充：

- **`status` 与 `expires_at` 是两个维度**：过期只是把 `ACTIVE` 标记成 `EXPIRED`（条目仍在表里，可查可统计），删除才是真的移除（`REMOVED` 或行被物理删除）。
- **返回值里的 `active` / `expired` / `remainingSeconds` / `permanent`** 由服务端按 `status`、`expires_at` 与当前时间实时算出，不是库里的列。
- **列表与详情里的目标值会被脱敏**：`targetValueMasked` 保留前 8 个字符其余打码；网关自身日志同理（`maskValue` 只打前 8 个字符）。

## 快速开始

### 1. 控制台操作

登录管理控制台，打开 **安全 → 黑名单**（路由 `/security/blacklist`）：

- 列表页支持按类型、状态分页筛选；
- 可新增、查看详情、移除条目，并手动触发一次过期清理；
- 统计卡片展示活跃总数与按类型分布。

### 2. API 操作

所有接口前缀 `/api/security/blacklist`，需要携带控制台凭据（`X-Jairouter-Token`）或具有相应权限的 API Key。响应统一为 `RouterResponse` 形状：`{"success":true,"message":"…","data":…,"timestamp":"…"}`。

```bash
# 添加一条 IP 黑名单
curl -X POST "http://localhost:8080/api/security/blacklist/add" \
  -H "X-Jairouter-Token: <token>" \
  -H "Content-Type: application/json" \
  -d '{
    "blacklistType": "IP",
    "targetValue": "192.168.1.100",
    "reason": "DDoS 攻击来源",
    "riskLevel": "HIGH",
    "expiresInSeconds": 86400,
    "source": "MANUAL"
  }'
```

## API 参考

### 添加黑名单

```http
POST /api/security/blacklist/add
X-Jairouter-Token: {token}
Content-Type: application/json
```

请求体（`AddBlacklistRequest`）：

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `blacklistType` | string | 是 | `IP` / `DEVICE`（`TOKEN` 会被拒绝并返回 `INVALID_PARAM`） |
| `targetValue` | string | 是 | 目标值 |
| `userId` | string | 否 | 关联用户 |
| `reason` | string | 否 | 加入原因 |
| `riskLevel` | string | 否 | `LOW` / `MEDIUM` / `HIGH` / `CRITICAL` |
| `expiresInSeconds` | number | 否 | **相对秒数**（不是时间戳）；省略表示永久 |
| `source` | string | 否 | `MANUAL` / `AUTO` / `SYSTEM` |
| `metadata` | string | 否 | 附加信息 |

响应中的 `data` 为 `BlacklistEntryDTO`。类型非法或传 `TOKEN` 返回 `INVALID_PARAM`（撤销令牌请用 `/api/auth/jwt/revoke`），写入失败返回 `ADD_FAILED`；按仓库约定，异常原文只进日志，响应里是通用文案。

### 获取黑名单列表

```http
GET /api/security/blacklist/list?type=IP&status=ACTIVE&page=0&size=20
```

| 参数 | 必填 | 默认值 | 说明 |
|------|------|--------|------|
| `type` | 否 | 全部 | `IP` / `DEVICE`（历史 `TOKEN` 行仍可查询；大小写不敏感，非法值返回 `INVALID_TYPE`） |
| `status` | 否 | 全部 | `ACTIVE` / `EXPIRED` / `REMOVED` |
| `page` | 否 | 0 | 页码（从 0 开始） |
| `size` | 否 | 20 | 每页条数 |

响应 `data` 为 Spring Data 分页对象（`content` / `totalElements` / `totalPages` / `size` / `number`）：

```json
{
  "success": true,
  "message": "黑名单列表获取成功",
  "data": {
    "content": [
      {
        "id": 1,
        "blacklistType": "IP",
        "targetValue": "192.168.1.100",
        "targetValueMasked": "192.168....",
        "reason": "DDoS 攻击来源",
        "riskLevel": "HIGH",
        "addedBy": "admin",
        "addedAt": "2026-11-20T10:30:00",
        "expiresAt": "2026-11-21T10:30:00",
        "permanent": false,
        "status": "ACTIVE",
        "source": "MANUAL",
        "active": true,
        "expired": false,
        "remainingSeconds": 43200
      }
    ],
    "totalElements": 1,
    "totalPages": 1,
    "size": 20,
    "number": 0
  },
  "timestamp": "2026-12-02 19:00:00"
}
```

### 获取黑名单详情

```http
GET /api/security/blacklist/{id}
```

`{id}` 是**数值主键**（不是 UUID）。不存在时返回 `NOT_FOUND`。

### 批量添加

```http
POST /api/security/blacklist/batch-add
Content-Type: application/json
```

请求体是**裸数组**（不是 `{"entries":[...]}` 包装）：

```json
[
  {"blacklistType": "IP", "targetValue": "192.168.1.100", "reason": "攻击来源"},
  {"blacklistType": "IP", "targetValue": "192.168.1.101", "reason": "攻击来源"},
  {"blacklistType": "DEVICE", "targetValue": "fp-abc123", "reason": "异常设备"}
]
```

响应 `data` 是**成功条数**（`Integer`），不是逐条结果明细；失败条目只写 warn 日志，不回传原因：

```json
{"success": true, "message": "批量添加完成，成功数量: 2", "data": 2}
```

### 移除黑名单

```http
DELETE /api/security/blacklist/{id}
```

响应 `data` 为 `true`；不存在时返回 `NOT_FOUND`。移除采用**状态置位**（`status` 改为 `REMOVED`）而非物理删除。

### 检查是否命中

```http
GET /api/security/blacklist/check?type=IP&value=192.168.1.100
```

`type` 与 `value` 均必填，`data` 为布尔值。这是**只读查询**，不会影响任何拦截行为。

### 统计

```http
GET /api/security/blacklist/stats
```

响应 `data` 为 `BlacklistStatsDTO`：

| 字段 | 说明 |
|------|------|
| `totalActive` | 活跃条目总数 |
| `typeCounts` | 按类型计数的映射（`{"IP":80,"TOKEN":40,"DEVICE":30}`） |
| `tokenCount` / `ipCount` / `deviceCount` | 三种类型的条目数 |
| `highRiskCount` / `criticalRiskCount` | 高风险 / 严重风险条目数 |
| `lastAddedAt` / `lastExpiredAt` / `lastCleanupAt` | 最近添加、最近过期标记、最近一次生效清理的时间 |

### 手动清理过期条目

```http
POST /api/security/blacklist/cleanup
```

响应 `data` 为本次处理的条数（`标记为过期的条数 + 物理删除的条数`）。

## 过期与清理机制

### 定时任务

服务端在 `SecurityBlacklistServiceImpl.cleanupExpiredEntries()` 上有 `@Scheduled(fixedRate = 300000)`，即**每 5 分钟**执行一次，两步：

1. **标记**：把所有 `status = ACTIVE` 且 `expires_at < now` 的条目改为 `EXPIRED`；
2. **删除**：物理删除 `status = EXPIRED` 且 `expires_at` 早于 **7 天前**的条目（保留 7 天便于事后追溯）。

返回值是两步之和。

### 没有可配置项

清理周期与保留窗口当前是**代码常量**，`jairouter.security.blacklist.*` 下**不存在** `cleanup.*` 或 `alerts.*` 配置键——写进 yml 不会报错，但也不会生效。同理，本功能当前不导出专用监控指标与告警，需要观测请从 `security_blacklist` 表或 `/stats` 接口自行取数。

唯一的配置项是请求链路判定缓存的 TTL：`jairouter.security.blacklist.cache-ttl-seconds`（默认 `60`）。名单写入/删除会**立即**失效对应条目，TTL 只约束「别处改了名单、本副本暂时还不知道」的场景——想更快收敛就调小它（代价是更频繁查库）。

### 多副本注意

清理是**每个副本各自调度**，没有跨副本排他锁：

- 统计里的 `lastCleanupAt` 只反映**本副本**最近一次确实标记到过期条目的时间，多副本部署时各副本的取值可能不同；
- 并发清理是幂等的（标记与删除都带条件），不会造成数据错误，但可能重复执行。

## 故障排除

| 现象 | 原因 | 处理 |
|------|------|------|
| 登记了 IP，请求仍然放行 | IP 维度默认关闭（`jairouter.security.blacklist.ip-enforcement-enabled=false`）；DEVICE 维度无调用方 | 将 `jairouter.security.blacklist.ip-enforcement-enabled` 设为 `true`；或在反向代理 / WAF 配置阻断 |
| 添加 `TOKEN` 类型返回 `400 INVALID_PARAM` | 本页台账已不再接受 `TOKEN` 类型新增（issue #1863） | 用 `/api/auth/jwt/revoke` 撤销令牌；历史 `TOKEN` 行仍可查询/移除 |
| 撤销令牌后仍能用 | 撤销走的是 JWT 鉴权链路那套黑名单，不是本页 `TOKEN` 台账 | 用 `/api/auth/jwt/revoke`；确认 `jairouter.security.jwt.blacklist-enabled` 为 `true`，多副本还需共享黑名单存储（Redis） |
| `400 INVALID_TYPE` | `type` 传了 `USER` 之类不存在的类型 | 只用 `IP` / `DEVICE`（查询历史行可用 `TOKEN`） |
| 同一目标重复添加报错 | 唯一约束 `(blacklist_type, target_value)` 生效 | 先删除原条目，或改用新目标值 |
| `expiresAt` 设置后没按预期过期 | 添加接口接受的是 `expiresInSeconds`（相对秒数），不是 `expiresAt` 时间戳 | 换算成秒数传入，或添加后通过控制台修正 |
| 批量添加只成功一部分 | 返回的是成功条数，失败条目原因只进日志 | 查服务端 warn 日志中的 `批量添加黑名单失败: type=…` |

## 相关文档

- [API Key 管理指南](api-key-management.md)
- [JWT 认证配置说明](jwt-authentication.md)
- [安全功能故障排除指南](troubleshooting.md)
- [审计日志管理](audit-log-management.md)
