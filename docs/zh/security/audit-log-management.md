# 审计日志管理

<!-- 版本信息 -->
> **文档版本**: 1.8.0
> **最后更新**: 2026-12-02
> **Git 提交**: fe9aa575
> **作者**: Lincoln
<!-- /版本信息 -->

## 概述

JAiRouter 的审计数据分成两块，彼此独立：

- **安全审计事件**：落在 `security_audit` 表，由 `org.unreal.modelrouter.common.dto.AuditEventType` 枚举定义事件类型（当前 36 个），覆盖 JWT 令牌、API Key、安全事件、数据保护与系统类事件。查询接口在 `/api/security/audit/extended/**`。
- **控制台操作审计**：落在 `config_audit_log` 表，记录管理控制台上「谁、对哪条路径、发起过什么写操作、结果如何」。按 `traceId` 可与调用链记录关联。

> 两个表都由 JPA 实体写入（`SecurityAuditEventEntity` / `ConfigAuditLogEntity`），系统不提供修改审计记录的接口；清理任务只按保留期删除过期行。

## 功能特性

### 核心功能

- **关键事件记录**：JWT 令牌签发/刷新/撤销/校验、API Key 创建/轮换/吊销、认证与授权失败、数据脱敏、配置变更等
- **结构化存储**：统一字段落库，可按用户、事件类型、来源 IP、风险等级、时间范围检索
- **按风险分级保留**：清理任务按 `LOW` / `MEDIUM` / `HIGH` / `CRITICAL` 四级保留策略执行
- **可观测**：写入漏斗上报 Prometheus 指标（见「监控和告警」）

### 审计日志类型

事件类型以 `AuditEventType` 为准，按分类归组如下：

| 分类 | 事件类型 |
|------|---------|
| **认证与 JWT** | `JWT_TOKEN_ISSUED`、`JWT_TOKEN_REFRESHED`、`JWT_TOKEN_REVOKED`、`JWT_TOKEN_VALIDATED`、`JWT_TOKEN_EXPIRED` |
| **API Key** | `API_KEY_CREATED`、`API_KEY_USED`、`API_KEY_UPDATED`、`API_KEY_ROTATED`、`API_KEY_REVOKED`、`API_KEY_EXPIRED`、`API_KEY_BATCH_IMPORT`、`API_KEY_MISSING`、`API_KEY_INVALID`、`API_KEY_VALIDATION_FAILED` |
| **安全事件** | `SECURITY_ALERT`、`SUSPICIOUS_ACTIVITY`、`AUTHENTICATION_FAILED`、`AUTHORIZATION_FAILED`、`BRUTE_FORCE_ATTEMPT` |
| **数据保护** | `DATA_SANITIZATION`、`RESPONSE_SANITIZATION`、`FULL_CONTENT_ACCESS`、`RECORD_LEVEL_CHANGE` |
| **接入账号（SLA）** | `SLA_BOOTSTRAP_ISSUED`、`SLA_BOOTSTRAP_CONSUMED`、`SLA_REFRESH`、`SLA_CREDENTIAL_REVOKED`、`SLA_ACCOUNT_CREATED`、`SLA_ACCOUNT_DISABLED`、`SLA_ACCOUNT_ENABLED` |
| **系统与配置** | `SYSTEM_CLEANUP`、`MONITORING_CONFIG_CHANGED`、`LOGIN_GUARD_CONFIG_CHANGED`、`LOGIN_GUARD_UNLOCKED`、`ADAPTER_TEST_EXECUTED`、`ALERT_RULE_CREATED`、`ALERT_RULE_UPDATED`、`ALERT_RULE_DELETED`、`ALERT_RULE_STATUS_CHANGED` |

## 审计日志结构

### 日志字段

`security_audit` 表字段（对应实体 `SecurityAuditEventEntity`）：

| 字段 | 类型 | 说明 |
|------|------|------|
| `id` | bigint | 自增主键 |
| `event_id` | varchar(255) | 事件唯一标识（唯一约束） |
| `event_type` | varchar(100) | 事件类型，取值见上表 |
| `event_category` | varchar(50) | 事件分类（认证 / API Key / 安全 / 数据保护 / 系统） |
| `user_id` | varchar(255) | 关联用户 |
| `resource_id` | varchar(255) | 资源标识（令牌 ID、API Key ID 等） |
| `client_ip` | varchar(50) | 来源 IP |
| `user_agent` | varchar(500) | 客户端 User-Agent |
| `timestamp` | timestamp | 事件发生时间 |
| `resource` | varchar(500) | 资源描述 |
| `action` | varchar(100) | 操作类型 |
| `details` | varchar(1000) | 事件详情 |
| `success` | boolean | 操作是否成功 |
| `failure_reason` | varchar(1000) | 失败原因 |
| `metadata` | text | 扩展元数据（JSON） |
| `request_id` | varchar(255) | 请求标识 |
| `session_id` | varchar(255) | 会话标识 |
| `geo_location` | varchar(100) | 地理位置（由写入方提供，可能为空） |
| `device_info` | varchar(500) | 设备信息（由写入方提供，可能为空） |
| `risk_level` | varchar(20) | 风险等级（`LOW` / `MEDIUM` / `HIGH` / `CRITICAL`） |
| `created_at` | timestamp | 落库时间 |

`timestamp`、`user_id`、`event_type`、`client_ip`、`event_category`、`resource_id`、`risk_level` 均有索引。

### 日志示例

```json
{
  "id": "7a1f0c2e-2b7f-4d4c-9a51-0f2a5c31d9e4",
  "type": "API_KEY_REVOKED",
  "eventCategory": "API_KEY",
  "riskLevel": "MEDIUM",
  "userId": "admin",
  "resourceId": "key_01HXYZ",
  "action": "REVOKE",
  "details": "API Key 已吊销",
  "ipAddress": "192.168.1.100",
  "userAgent": "Mozilla/5.0",
  "success": true,
  "timestamp": "2026-12-02T10:30:00",
  "metadata": {
    "keyPrefix": "sk-abc"
  }
}
```

## 查询审计日志

### 通过管理界面

管理控制台的「审计日志」页路由为 `/audit-logs`，需要 `security:audit:read` 权限。调用链页（`/tracing`）使用同一权限，并会把关联的配置审计记录一并展示。

### 通过 API 查询

所有端点都在 `/api/security/audit/extended` 下，由 `ExtendedSecurityAuditController` 提供。查询默认时间范围为**最近 7 天**，`size` 上限 **100**（超过按 100 处理），`page` 默认 0。时间参数使用 ISO 本地时间格式，如 `2026-11-25T00:00:00`。

#### 查询 JWT 令牌事件

```http
GET /api/security/audit/extended/jwt-tokens?startTime={start}&endTime={end}&userId={user}&tokenId={id}&ipAddress={ip}&success={bool}&page=0&size=20
X-Jairouter-Token: {token}
```

事件类型固定为 `JWT_TOKEN_ISSUED` / `JWT_TOKEN_REFRESHED` / `JWT_TOKEN_REVOKED` / `JWT_TOKEN_VALIDATED` / `JWT_TOKEN_EXPIRED`。

#### 查询 API Key 事件

```http
GET /api/security/audit/extended/api-keys?startTime={start}&endTime={end}&keyId={keyId}&operatorId={user}&ipAddress={ip}&success={bool}&page=0&size=20
X-Jairouter-Token: {token}
```

事件类型固定为 `API_KEY_CREATED` / `API_KEY_USED` / `API_KEY_REVOKED` / `API_KEY_EXPIRED` / `API_KEY_UPDATED`。

#### 查询安全事件

```http
GET /api/security/audit/extended/security-events?startTime={start}&endTime={end}&userId={user}&ipAddress={ip}&page=0&size=20
X-Jairouter-Token: {token}
```

事件类型固定为 `SECURITY_ALERT` / `SUSPICIOUS_ACTIVITY` / `AUTHENTICATION_FAILED` / `AUTHORIZATION_FAILED`。

#### 组合条件查询

```http
POST /api/security/audit/extended/query
X-Jairouter-Token: {token}
Content-Type: application/json
```

请求体字段与 `AuditEventQuery` 一致：

```json
{
  "startTime": "2026-11-25T00:00:00",
  "endTime": "2026-12-02T00:00:00",
  "eventTypes": ["API_KEY_REVOKED", "SUSPICIOUS_ACTIVITY"],
  "userId": "admin",
  "resourceId": "key_01HXYZ",
  "action": "REVOKE",
  "ipAddress": "192.168.1.100",
  "success": true,
  "page": 0,
  "size": 20,
  "sortBy": "timestamp",
  "sortDirection": "DESC"
}
```

响应统一为 `RouterResponse<ExtendedAuditQueryResponse>`：

```json
{
  "success": true,
  "message": "操作成功",
  "data": {
    "events": [
      {
        "id": "7a1f0c2e-2b7f-4d4c-9a51-0f2a5c31d9e4",
        "type": "API_KEY_REVOKED",
        "eventCategory": "API_KEY",
        "riskLevel": "MEDIUM",
        "userId": "admin",
        "resourceId": "key_01HXYZ",
        "action": "REVOKE",
        "ipAddress": "192.168.1.100",
        "success": true,
        "timestamp": "2026-12-02T10:30:00"
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 150,
    "totalPages": 8,
    "startTime": "2026-11-25T00:00:00",
    "endTime": "2026-12-02T00:00:00",
    "eventCategory": "ALL",
    "generatedAt": "2026-12-02T10:30:05"
  },
  "timestamp": "2026-12-02 10:30:05"
}
```

#### 统计与报告

```http
GET /api/security/audit/extended/statistics/extended?startTime={start}&endTime={end}
GET /api/security/audit/extended/reports/security?startTime={start}&endTime={end}
X-Jairouter-Token: {token}
```

两个端点都返回 `RouterResponse<Map<String, Object>>`：统计接口给出按类型、用户、IP 等维度的分组计数；报告接口给出 `reportPeriod`、`jwtOperations`、`apiKeyOperations`、`securityEvents`、`operationsByType`、`operationsByUser`、`topIpAddresses` 等字段。

#### 按用户或 IP 反查

```http
GET /api/security/audit/extended/users/{userId}/events?page=0&size=20
GET /api/security/audit/extended/ip-addresses/{ipAddress}/events?page=0&size=20
X-Jairouter-Token: {token}
```

#### 批量写入与测试数据

```http
POST /api/security/audit/extended/events/batch
POST /api/security/audit/extended/test-data/generate
```

前者接受事件列表批量落库，后者生成测试用审计事件。两者都属运维/测试接口，生产环境应限制访问。

## 配置变更审计

### 自动记录

自 `3.8.8` 起，`ConsoleAuditWebFilter` 在管理控制台的**写操作**上补了审计发布点（issue `#1160`）：

- 作用路径：`/admin/api/**` 与 `/api/**`
- 只处理 `POST` / `PUT` / `PATCH` / `DELETE` 等写方法
- 操作名必须已在 `ConsoleOperationNames` 的登记表中登记；未登记的路径（例如 `/api/auth/login` 这类登录接口）不会产生记录
- 过滤器发布 `AuditLogEvent`，`ConfigAuditEventListener` 在事务提交后异步写库；审计失败只打 debug 日志，不影响业务响应
- 事件里的 `traceId` 同时写入 `config_audit_log.trace_id` 列，便于与调用链反查

### 审计内容

每条记录包含：

1. **操作名**：由 `ConsoleOperationNames` 按「方法 + 路径」解析
2. **实体信息**：实体类型与实体标识（`entity_type` / `entity_id`）
3. **请求元信息**：HTTP 方法、路径、响应状态码、耗时
4. **操作人与链路**：`user_id` 与 `traceId`
5. **时间**：事件时间戳

> **不记录请求体**：控制台写接口的 body 可能含凭据、密钥等敏感字段，当前只记录「谁、对什么、做了什么、结果如何」。
>
> **前后值尚未落库**：`ConfigChangeAuditService`（对应的表是 `config_change_audit_log`，含 `old_value` / `new_value`）已经实现，但当前没有调用方，所以该表暂无写入记录。审计里能看到「改了什么路径」，还看不到「改成了什么值」。

### 配置审计表结构

`config_audit_log`（`ConfigAuditLogEntity`，迁移脚本见 `V1__baseline.sql` 与 `V14__config_audit_trace_id.sql`）：

```sql
create table config_audit_log (
    id bigint generated by default as identity,
    timestamp timestamp(6) with time zone not null,
    change_type varchar(50) not null,
    entity_type varchar(50),
    entity_id varchar(100),
    service_type varchar(100),
    user_id varchar(100),
    description varchar(500),
    new_config text,
    old_config text,
    trace_id varchar(64),
    primary key (id)
);
```

## 日志管理

### 日志清理

`AuditLogCleanupTask` 默认每天凌晨 2 点执行，配置面在 `jairouter.security.audit`（`config/auth/audit.yml`）：

```yaml
jairouter:
  security:
    audit:
      enabled: true
      retention-days: 90          # 默认保留天数
      cleanup-schedule: "0 0 2 * * *"
      retention-by-risk-level:
        LOW: 30
        MEDIUM: 90
        HIGH: 365
        CRITICAL: 730             # 2 年
```

清理任务按 `LOW`、`MEDIUM`、`HIGH`、`CRITICAL` 逐级执行；某个等级的天数设为 `0` 或负数表示该等级永久保留。`min-retention-days` 之类的额外约束不存在，保留期完全由上述两个键决定。

### 日志归档

当前版本**不提供**内置的归档能力，也没有任何归档/导出配置项——相关字段与配置键已移除（见 issue #1875），写入它们不会产生效果，也没有写入 S3、OSS 或本地归档目录的实现。

需要长期留存时，请在数据库层做备份与异地保存（见下节）。

### 日志备份

审计数据在数据库里，备份方式与业务库一致。以 PostgreSQL 为例：

```bash
pg_dump -h localhost -U postgres -d modelrouter \
  -t security_audit -t config_audit_log \
  -f audit-backup-$(date +%Y%m%d).sql
```

建议：

- 按保留期策略分层备份（近期高频、历史低频）
- 备份文件加密后异地存放
- 定期做恢复演练，确认备份可用

## 监控和告警

### 监控指标

- `jairouter_audit_events_total`：审计事件总数（Counter）
- `jairouter_audit_events_success_total`：成功事件数（Counter）
- `jairouter_audit_events_failure_total`：失败事件数（Counter）
- `jairouter_audit_event_write_duration_seconds`：审计写入耗时（Timer）
- `jairouter_audit_total_events`：累计处理事件数（Gauge）

> 说明：这些指标由**默认实现** `ExtendedSecurityAuditServiceImpl` 的写入漏斗上报（issue #396）；
> 本页此前写的 `jairouter_audit_logs_total` / `_by_operation` / `_by_status` / `_failed` 在代码中**不存在**，已更正。

### 告警配置

安全告警的配置面是 `jairouter.security.monitoring.alerts`（此前文档里写的 `jairouter.security.audit-log.alerts.*` 前缀在代码中不存在，已更正）：

```yaml
jairouter:
  security:
    monitoring:
      alerts:
        enabled: true
        thresholds:
          # 阈值语义 = 窗口内计数
          authentication-failure-count: 5
          authentication-failure-window-minutes: 5
          suspicious-ip-count: 10
          suspicious-ip-window-minutes: 10
          sanitization-count: 100
          sanitization-window-minutes: 60
          jwt-failure-count: 20
          jwt-failure-window-minutes: 10
          cooldown-minutes: 15
```

出口为 Prometheus 指标 `jairouter.security.violations` 与 WARN 日志（`安全告警触发: type=..., severity=...`）。

## 最佳实践

### 1. 定期审计分析

- 每周审查关键配置变更
- 每月生成审计报告
- 季度合规审计检查

### 2. 日志保护

- 审计日志只读权限
- 数据库账号最小权限
- 备份加密后异地保存

### 3. 关联分析

- 结合登录日志和操作日志
- 分析异常操作模式
- 发现潜在安全风险

### 4. 合规要求

- 满足等保 2.0 要求
- 符合 GDPR 数据保护
- 支持 SOX 审计要求

## 故障排除

### 常见问题

#### 1. 审计日志未记录

**可能原因**：
- 审计功能未启用
- 写入路径未纳入审计（控制台操作只记录已登记的操作名）
- 数据库连接或表空间异常

**解决方案**：
1. 检查配置 `jairouter.security.audit.enabled`
2. 确认操作走的是 `/admin/api/**` 或 `/api/**` 下的写方法，且操作名已在 `ConsoleOperationNames` 登记
3. 检查日志中的 `Failed to persist audit log` 与数据库连接状态

#### 2. 日志查询缓慢

**可能原因**：
- 查询时间范围过大
- 数据量增长超过预期

**解决方案**：
1. 缩小 `startTime` / `endTime` 范围，或按 `userId` / `eventType` 收窄条件
2. 检查 `security_audit` 的索引是否被正确创建（7 个索引均在实体注解中声明）
3. 按保留期策略清理历史数据

## 相关文档

- [API Key 管理指南](api-key-management.md)
- [JWT 认证配置说明](jwt-authentication.md)
- [安全黑名单管理](blacklist-management.md)
- [数据脱敏配置](data-sanitization.md)
