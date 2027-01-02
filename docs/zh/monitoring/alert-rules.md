# 自定义告警规则

自定义告警规则基于业务指标的业务口径，对已落库的调用历史与 Token 用量做阈值判定：每轮评估按时间窗聚合一个白名单指标，经过状态机迁移后写入触发历史，同时输出 Prometheus 指标与结构化业务事件日志。规则的新建、启停、历史查询与页面入口见本文；Prometheus 侧预置告警规则（`alert_rules_guide.md`）与既有告警组件属于另一条路径，本文的自定义规则不会替代它们。

## 能力范围

- 5 个白名单指标：`REQUEST_COUNT`、`ERROR_RATE`、`LATENCY_AVG_MS`、`TOKEN_TOTAL`、`COST_AMOUNT`。
- 阈值与时间窗：`operator`（`GT`/`GTE`/`LT`/`LTE`）、`threshold`、`window_seconds`、`for_seconds`、`cooldown_seconds`。
- 范围：`GLOBAL`、`API_KEY`、`MODEL`、`PROVIDER`、`SERVICE_TYPE`（带单个范围值）。
- 评估与状态机：`OK`/`PENDING`/`FIRING`/`RESOLVED`，状态持久化并带乐观锁。
- 历史与出口：分页历史查询、Prometheus 指标、结构化业务事件日志、按保留期清理。
- 控制台页面 `/monitoring/alert-rules`，写操作受 `monitoring:alertrules:write` 控制。
- 不包含：通知推送（`webhook`/邮件等）、分位耗时/QPS/缓存命中类指标、历史回填、规则模板与导入导出、表达式或脚本。

> 数据来自已经落库的样本行。调用历史是异步批量写入（缓冲满会丢弃样本），Token 用量在请求结束后结算；因此同窗口的聚合值与 Micrometer 实时指标（`/actuator/prometheus`）不会逐项相等。

## 指标口径

| 规则 `metric` | 单位 | 真源 | 计算口径 | 阈值校验 |
| --- | --- | --- | --- | --- |
| `REQUEST_COUNT` | `requests` | `api_call_history` | 窗口内已落库的请求行数 `COUNT(*)`；不含限流/配额拒绝 | 无额外限制 |
| `ERROR_RATE` | `percent` | `api_call_history` | `SUM(CASE WHEN NOT is_success THEN 1 ELSE 0 END) / COUNT(*) * 100`；0 到 100 的百分数，分母为 0 时为 `null` | 阈值必须在 `[0, 100]` |
| `LATENCY_AVG_MS` | `ms` | `api_call_history` | `AVG(response_time_ms)`，只计耗时非空的行；无样本或全为 null 时为 `null`；不提供分位 | 无额外限制 |
| `TOKEN_TOTAL` | `tokens` | `token_usage` | `SUM(total_tokens)`，包含 `estimated = true` 的估算值 | 无额外限制 |
| `COST_AMOUNT` | `currency` | `token_usage` | `SUM(cost_amount) WHERE cost_currency = :currency`；未定价（`cost_amount` 为 null）的行不计入；不换算汇率 | 阈值不能为负；必须指定 `currency` |

- 比较使用 `value <operator> threshold`；样本为 `null`（无样本或分母为 0）时视为「无样本」，不满足任何条件。
- 每个指标的时间窗是 `[now - window_seconds, now)`，按服务器时区聚合；真源保留期分别为 `api_call_history` 30 天与 `token_usage` 90 天（见「配置」）。查询超时或异常会导致本轮该规则评估失败并计入失败计数，不会用 0 代替样本。
- `scope_type` 不是 `GLOBAL` 时，评估只聚合该维度等于 `scope_value` 的样本：`API_KEY` 对应 `apiKeyId`，`MODEL` 对应 `model`，`PROVIDER` 对应 `provider`，`SERVICE_TYPE` 对应 `serviceType`。

## 规则模型

请求体字段（`POST` 与 `PUT` 共用）：

| 字段 | 必填 | 约束与说明 |
| --- | --- | --- |
| `name` | 是 | 唯一，去首尾空白后不超过 128 字符 |
| `description` | 否 | 不超过 512 字符 |
| `metric` | 是 | `REQUEST_COUNT` / `ERROR_RATE` / `LATENCY_AVG_MS` / `TOKEN_TOTAL` / `COST_AMOUNT`；去空白、转大写 |
| `operator` | 是 | `GT` / `GTE` / `LT` / `LTE` |
| `threshold` | 是 | 大数字面量（数据库列 `DECIMAL(18,8)`）；`ERROR_RATE` 在 `[0, 100]`，`COST_AMOUNT` 不能为负 |
| `windowSeconds` | 否 | 缺省 300，范围 `[60, 86400]` 秒 |
| `forSeconds` | 否 | 缺省 0，范围 `[0, 86400]` 秒；条件需持续满足的时长，粒度为评估间隔 |
| `severity` | 是 | `INFO` / `WARNING` / `CRITICAL` |
| `scopeType` | 是 | `GLOBAL` / `API_KEY` / `MODEL` / `PROVIDER` / `SERVICE_TYPE` |
| `scopeValue` | 条件 | `GLOBAL` 必须为空；其余必须非空且不超过 128 字符 |
| `cooldownSeconds` | 否 | 缺省 0，范围 `[0, 86400]` 秒；`FIRING` 期间重复提醒的最小间隔 |
| `currency` | 条件 | 仅 `COST_AMOUNT` 必填，且在 `USD`/`CNY`/`EUR`/`JPY`/`GBP` 中；其余指标必须为空 |
| `version` | 否 | 仅 `PUT` 使用，用于乐观锁校验；建议传响应中的 `version`，不一致返回 `409` |

- `enabled` 不在请求体中：新建规则默认停用，启停走 `POST /{id}/enable` 与 `POST /{id}/disable`。
- 非法输入返回 `400 INVALID_PARAM`，错误信息包含具体字段名。
- 名称重复返回 `400`；超过 `max-rules` 时新建返回 `400`；版本冲突返回 `409 CONFLICT_STATE`。

## 状态与迁移

一轮评估读取所有已启用规则并应用以下规则：

1. **无样本**：状态不变（`last_value`、`last_sample_count` 清空），只更新 `last_evaluated_at`，不写历史。
2. **`OK` 或 `RESOLVED` 且条件成立**：`forSeconds <= 0` 时直接进入 `FIRING`（写 `FIRING` 历史）；否则进入 `PENDING`，记下 `pending_since`。
3. **`PENDING` 且条件成立**：当前时间达到 `pending_since + for_seconds` 时进入 `FIRING`，否则保持 `PENDING`。
4. **`PENDING` 且条件不成立**：回到 `OK`。
5. **`FIRING` 且条件不成立**：进入 `RESOLVED`，写 `RESOLVED` 历史，`reason` 为 `recovered`，并清空持续/通知时间与 `last_value`。
6. **`FIRING` 且条件成立**：保持 `FIRING`。仅当 `cooldownSeconds > 0` 且 `lastNotifiedAt` 为空或已到冷却时间时，更新 `lastNotifiedAt` 并发出重复提醒（事件/日志/计数 `event=repeat`，不写历史）。`cooldownSeconds = 0` 时不产生重复提醒。
7. `RESOLVED` 是刚恢复的历史快照；下一轮评估按 `OK` 语义处理，状态驱动可继续进入 `PENDING` 或 `FIRING`。

以下写操作会显式终结正在触发的规则：

| 操作 | 条件 | 写入历史的 `reason` |
| --- | --- | --- |
| `PUT` 修改规则 | 条件字段（`metric`/`operator`/`threshold`/`windowSeconds`/`forSeconds`/`scopeType`/`scopeValue`/`currency`）发生变化且当前状态为 `FIRING` | `rule_updated` |
| `POST /{id}/disable` | 规则当前状态为 `FIRING` | `rule_disabled` |
| `DELETE /{id}` | 规则当前状态为 `FIRING` | `rule_deleted` |

- 仅修改 `name`/`description`/`severity`/`cooldownSeconds` 不会终结 `FIRING`。
- 当前实现只对 `FIRING` 做条件变更重置；`PENDING` 状态在条件变化后不会立即重置为 `OK`，按后续评估自然迁移。
- 删除规则会删除规则与状态行，但**保留历史**；按规则查询已删除规则的历史仍可返回。
- 每次迁移做条件更新（`rule_id + state + version`）；并发下被其他写操作抢先时本轮迁移放弃，不写历史、不发事件。

## 评估调度与并发

- 评估调度开关为 `jairouter.monitoring.alert-rules.enabled`（默认 `true`）；关闭后只停止评估，规则 CRUD 与历史查询不受影响。
- 评估间隔取 `evaluation-interval-seconds`（默认 30 秒），并钳制在 `[10, 300]` 秒；`@Scheduled` 的固定延迟与初始延迟相同。
- 每轮通过调度锁（任务名 `alert-rule-evaluation`）保证同一时刻只有一个副本执行，拿不到锁则跳过本轮；锁按评估周期续租。
- 单条规则失败（异常、指标查询超时等）只记录警告日志并累加 `alert_rule_evaluation_failures_total{rule_id}`，不影响同一轮其它规则；每轮耗时记入评估耗时 Timer。
- 评估只做「评估时刻」的快照判定，不回溯补算；`for_seconds` 的实际生效粒度是评估间隔。

## 历史与出口

### 历史查询

- `GET /api/monitoring/alert-rules/history`：全局历史分页。
- `GET /api/monitoring/alert-rules/{id}/history`：单规则历史分页（规则删除后仍可用）。

查询参数：`from`、`to`（可选，ISO-8601；可带偏移，带偏移时换算为服务器时区；`from` 含、`to` 不含；`from` 晚于 `to` 返回 `400`）、`eventType`（可选，仅 `FIRING`/`RESOLVED`，其它值返回 `400`）、`page`（默认 0）、`size`（默认 20，最大 100）。结果按 `occurredAt` 倒序、`id` 倒序。历史记录字段：`id`、`ruleId`、`ruleName`、`severity`、`metric`、`operator`、`threshold`、`metricValue`、`windowSeconds`、`forSeconds`、`scopeType`、`scopeValue`、`currency`、`windowStart`、`windowEnd`、`occurredAt`、`eventType`、`reason`。

### 清理

- 每日 `04:00` 执行一次（`cron = "0 0 4 * * ?"`，阻塞调度池），使用调度锁 `alert-rule-history.cleanup`（租约 1 天）。
- 保留天数由 `history-retention-days`（默认 90，`[1, 3650]`）决定；删除 `occurredAt < now - retentionDays` 的记录，每批 1000 行、单轮最多 200000 行。

### Prometheus 指标

指标名前缀取 `monitoring.prefix`（默认 `jairouter`）加下划线，以下按默认前缀列出：

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `jairouter_alert_rule_state` | Gauge | `rule_id`、`severity` | 0 = `OK`/`RESOLVED`，1 = `PENDING`，2 = `FIRING`；续评估与迁移后刷新，规则删除时注销；严重度变化时重建新标签的 Gauge |
| `jairouter_alert_rule_events_total` | Counter | `rule_id`、`severity`、`event` | `event` 取 `firing`/`resolved`/`repeat` |
| `jairouter_alert_rule_evaluation_duration_seconds` | Timer | 无 | 一轮评估的总耗时 |
| `jairouter_alert_rule_evaluation_failures_total` | Counter | `rule_id` | 单条规则评估失败次数 |

### 结构化日志

通过 `DefaultStructuredLogger.logBusinessEvent` 输出业务事件（受 `jairouter.tracing.logging.structured-logging` 开关约束）：

- 事件名：`alert_rule_fired`、`alert_rule_resolved`、`alert_rule_repeat`。
- 数据字段：`ruleId`、`ruleName`、`severity`、`metric`、`value`、`threshold`、`operator`、`windowSeconds`、`forSeconds`、`windowStart`、`windowEnd`、`scopeType`、`scopeValue`。

触发、恢复与重复提醒**不写**安全审计；安全审计只在规则写操作时记录（见「权限与审计」）。`repeat` 事件与 Counter 只在 `cooldownSeconds > 0` 且到达冷却边界时产生，不写历史。

## HTTP API

基础路径 `/api/monitoring/alert-rules`，响应统一为 `RouterResponse`（`success`、`message`、`data`、`errorCode`、`timestamp`）。

| 方法与路径 | 说明 | 成功状态码 |
| --- | --- | --- |
| `GET /` | 分页列表：`page`（默认 0）、`size`（默认 20，最大 100）、`enabled`、`severity`、`metric`、`keyword`（匹配名称/描述，不区分大小写）；按 `id` 倒序 | 200 |
| `POST /` | 创建规则，请求体见「规则模型」；默认停用 | 201 |
| `GET /{id}` | 规则详情；不存在返回 404 | 200 |
| `PUT /{id}` | 修改规则（`version` 建议携带） | 200 |
| `DELETE /{id}` | 删除规则（保留历史）；返回被删规则视图 | 200 |
| `POST /{id}/enable` | 启用规则（幂等） | 200 |
| `POST /{id}/disable` | 停用规则（幂等） | 200 |
| `GET /metrics` | 可配置指标的目录（5 项及单位、真源、保留期、说明、是否需币种） | 200 |
| `GET /history` | 全局历史分页 | 200 |
| `GET /{id}/history` | 单规则历史分页 | 200 |

创建示例：

```bash
curl -X POST "http://localhost:8080/api/monitoring/alert-rules" \
  -H "X-Jairouter-Token: $API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "模型错误率过高",
    "description": "gpt-4o 5 分钟错误率持续 1 分钟超过 5%",
    "metric": "ERROR_RATE",
    "operator": "GTE",
    "threshold": 5.5,
    "windowSeconds": 300,
    "forSeconds": 60,
    "severity": "WARNING",
    "scopeType": "MODEL",
    "scopeValue": "gpt-4o",
    "cooldownSeconds": 600
  }'
```

错误码：参数非法 `400 INVALID_PARAM`；规则不存在 `404 NOT_FOUND`；乐观锁冲突 `409 CONFLICT_STATE`。

## 权限与审计

| 权限码 | 说明 | 默认角色 |
| --- | --- | --- |
| `monitoring:alertrules:read` | 查看规则、指标目录、历史 | ADMIN、OPERATOR、VIEWER |
| `monitoring:alertrules:write` | 创建、修改、删除、启停规则 | ADMIN、OPERATOR |

- `USER` 不授予上述任一权限码；规则是系统级配置，所有具备读权限的账号看到的是同一组规则。
- 写操作记录安全审计：`ALERT_RULE_CREATED`、`ALERT_RULE_UPDATED`、`ALERT_RULE_DELETED`、`ALERT_RULE_STATUS_CHANGED`，附加数据包含规则 `id`/`name` 及动作（`CREATE`/`UPDATE`/`DELETE`/`ENABLE`/`DISABLE`）；读操作不写审计。

## 配置

配置文件为 `config/monitor/alert-rules.yml`（由 `application.yml` 的 `spring.config.import` 导入），对应 `AlertRuleProperties`：

| 配置键 | 默认值 | 说明 |
| --- | --- | --- |
| `jairouter.monitoring.alert-rules.enabled` | `true` | 评估调度总开关；`false` 只停评估，不影响 CRUD |
| `jairouter.monitoring.alert-rules.evaluation-interval-seconds` | `30` | 评估间隔秒数；实际值钳制在 `[10, 300]` |
| `jairouter.monitoring.alert-rules.max-rules` | `200` | 新建规则的条数上限 |
| `jairouter.monitoring.alert-rules.history-retention-days` | `90` | 历史保留天数，范围 `[1, 3650]` |

业务指标类型的可用数据保留期由 `jairouter.call-history.retention-days`（默认 30）与 `jairouter.monitoring.token-usage.retention-days`（默认 90）决定（与业务指标分析共用）；Prometheus 指标前缀由 `monitoring.prefix`（默认 `jairouter`）决定。

```yaml
jairouter:
  monitoring:
    alert-rules:
      enabled: true
      evaluation-interval-seconds: 30
      max-rules: 200
      history-retention-days: 90
```

## 控制台页面

路由 `/monitoring/alert-rules`，菜单位置为「运行观测 / 告警规则」（英文 `Observability / Alert Rules`），入口要求 `monitoring:alertrules:read`。

- 列表：关键字、启用状态、严重度、指标筛选；显示指标/操作符/阈值、范围、状态（`OK`/`PENDING`/`FIRING`/`RESOLVED`）、启用开关、最近评估时间。
- 查看规则、指标目录、历史：具备读权限即可。
- 新建/编辑、删除确认、启用/停用开关：仅在具备 `monitoring:alertrules:write` 时可见/可操作；无写权限时为只读模式。
- 历史抽屉支持时间范围与事件类型过滤、分页；空数据时显示空状态提示。
- 表单校验：`ERROR_RATE` 阈值范围、`COST_AMOUNT` 必须选币种、非 `GLOBAL` 必须填写范围值、时长上下限与枚举必填；保存失败时保留抽屉并显示错误信息。

## 当前边界与验收口径

- v1 不包含通知推送通道（`webhook`/邮件/短信），出口仅为 Prometheus 指标与结构化日志。
- v1 不含耗时分布/分位、QPS、缓存命中、限流拒绝类指标；规则只覆盖上表 5 个指标。
- 不做历史回填：规则从启用后的下一轮评估开始产生状态与历史；首次评估前状态行不存在时按 `OK` 建档。
- 条件更新对 `PENDING` 不重置，详见「状态与迁移」。
- 业务事件日志是否落盘取决于结构化日志开关；Prometheus 指标依赖 `monitoring.prefix` 前缀。
- E2E 验收覆盖：创建规则 → 启用 → 造数 → 触发评估 → 断言历史 `FIRING` 与指标/日志 → 数据恢复 → 历史 `RESOLVED` → 停用；验收记录同时写明上述未实现项。
