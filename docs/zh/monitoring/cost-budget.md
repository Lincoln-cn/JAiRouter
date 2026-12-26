# 成本预算

成本预算是**软预算**：按范围、周期和币种为已记录的成本设一条线，越线时给出状态和告警信号。它**不会**拦截模型请求、拒绝调用或扣减配额；即使级别已经是 `EXCEEDED`，网关仍照常转发。需要按请求数或 Token 限额拒流时，请继续使用既有的请求配额（见[配额管理](../configuration/quota.md)）；按成本金额拒绝调用的成本硬上限不在 3.11 范围内。

> 预算依赖 `token_usage.cost_amount`。模型必须先配置单价（见[成本核算与对账](cost-accounting.md)）；没有价格的用量不计入预算，也不会被当成 0 计入金额。

## 预算维度

每个预算由四个维度唯一确定：`scopeType`、`scopeId`、`period`、`currency`。

| 字段 | 取值 | 说明 |
| --- | --- | --- |
| `scopeType` | `GLOBAL`、`API_KEY` | `GLOBAL` 覆盖平台内全部已定价成本；`API_KEY` 只汇总指定 API Key 的成本 |
| `scopeId` | `GLOBAL` 固定为 `*`；`API_KEY` 填 API Key 的 ID | API Key 的 ID 与 `token_usage.api_key_id` 一致，**不是密钥明文，也不是 Key 名称** |
| `period` | `DAILY`、`MONTHLY` | 按服务器本地时区的自然日或自然月滚动统计 |
| `currency` | `USD`、`CNY`、`EUR`、`JPY`、`GBP` | 写入时会去掉首尾空白并转为大写；不支持其他币种，也没有默认币种 |
| `limitAmount` | 大于 0 的十进制数 | 最多 8 位小数、10 位整数；API 响应为十进制 JSON 字符串，请求可传字符串或数字，推荐字符串 |
| `enabled` | 布尔值，默认 `true` | 停用后保留配置与状态查询，但不再参与巡检告警，其指标 Gauge 也会被移除 |

**金额的 JSON 表示**：预算响应里的 `limitAmount`、`spentAmount`、`remainingAmount`、`utilizationRatio` 一律是十进制 JSON 字符串，不是 JSON number。这样 `DECIMAL(18,8)` 的合法值在浏览器中解析时不会被 `Number` 舍入，也不会把极小值变成科学计数法。控制台从表单预填、校验到提交全程保持字符串。请求体仍兼容 JSON 字符串或数字（既有客户端不必立即迁移），但超出 JavaScript 安全整数或精度范围的数字可能在浏览器序列化前已经被舍入，因此新客户端应发送字符串。成本报表的 `byCurrency[].totalCost` 使用同一约定。

约定：

- **每个预算只看自己的币种**：不做汇率换算，不跨币种合计。同一币种可以有多条预算。
- **同一笔费用可能同时落在多条预算里**：例如一条 `GLOBAL` 预算和若干 `API_KEY` 预算。各预算独立计算，不能把多条预算的「已用」相加当成平台总成本。
- `(scopeType, scopeId, period, currency)` 唯一；重复创建或把预算改成与另一条重复都会返回 `409`。
- 停用不是删除：停用只关闭巡检告警；恢复启用后继续显示实时状态。删除则移除预算配置和它的告警去重状态，不改动任何历史用量记录。

## 用量与级别怎么算

### 统计窗口

- `DAILY`：服务器本地时区的当天 `00:00`（含）到次日 `00:00`（不含）。
- `MONTHLY`：服务器本地时区的当月 1 日 `00:00`（含）到下月 1 日 `00:00`（不含）。

状态响应里的 `windowStart`、`windowEnd` 就是本次计算使用的窗口。时区取决于部署环境的 JVM 默认时区（当前没有按预算单独配置时区的选项），跨时区对账时请先确认服务器时区。

### 已用、剩余与利用率

`spentAmount` 是窗口内 `token_usage` 满足以下条件的记录的成本之和：

- `occurred_at >= windowStart` 且 `occurred_at < windowEnd`；
- `cost_currency` 等于预算币种；
- `cost_amount` 非空且 `cost_currency` 非空。

`GLOBAL` 预算不按 API Key 过滤；`API_KEY` 预算还会要求 `api_key_id` 等于 `scopeId`。**在预算创建之前、同一窗口内已经产生的用量也会计入**；单价之后调整也不会改写历史成本。未定价（`cost_amount IS NULL` 或 `cost_currency IS NULL`）的记录不进入 `spentAmount`，其数量与 token 数由成本报表单独给出。

派生字段：

- `remainingAmount = max(limitAmount - spentAmount, 0)`；超出部分不会让「剩余」变成负数。
- `utilizationRatio = spentAmount / limitAmount`，按 `HALF_UP` 保留 6 位小数。它是比率而不是百分比，且**可以大于 1**（例如 `1.5` 表示 150%）；控制台进度条只做显示截断，文本仍展示真实比率。
- `evaluatedAt` 是这次实时计算的时间；状态接口读时计算，不依赖后台巡检是否已经跑过。

### 级别判定

阈值比较使用精确十进制比较，不依赖已经四舍五入的 `utilizationRatio`：

| `level` | 含义 | 条件 |
| --- | --- | --- |
| `OK` | 正常 | `spentAmount < limitAmount × 80%` |
| `WARNING` | 预警 | `limitAmount × 80% <= spentAmount < limitAmount` |
| `EXCEEDED` | 超预算 | `spentAmount >= limitAmount` |

例如限额为 `100.00`：已用 `79.99` 是 `OK`，`80.00` 进入 `WARNING`，`99.99` 仍是 `WARNING`，`100.00` 进入 `EXCEEDED`，`150.00` 时比率为 `1.500000`、仍为 `EXCEEDED`。

停用的预算也返回状态（含 `enabled=false` 与实时算出的级别），但其不参与巡检，见下一节。

## 巡检、告警与指标

后台任务使用阻塞调度线程，按 `fixedDelay = 60 秒` 依次巡检所有**启用**预算；每个预算单独捕获失败，一条预算查询失败不会中断其余预算。对每条启用预算，它重新计算状态、刷新指标，并只在级别真正上升且从未在该窗口提醒过该级别时发出信号。

### 去重与发送时机

- 去重状态保存在 `cost_budget_state`：每个预算一行，记录当前窗口的 `alerted_level`（`0` 无、`1` `WARNING`、`2` `EXCEEDED`）。
- 同一预算、同一窗口内，每个级别最多提醒一次：`OK → WARNING → EXCEEDED` 最多各发一次；如果一次巡检直接从 `OK` 跳到 `EXCEEDED`，只发 `EXCEEDED`，不会再补发 `WARNING`。同一级别持续超线不会重复发送；级别回落到 `OK` 再回升时，同一窗口内也不会重发已经提醒过的级别。
- 进入新窗口时重置去重级别；巡检把新窗口的 `alerted_level` 置为 0 后重新开始。
- 停用再启用不会清掉同一窗口里的去重状态。修改范围类型、范围标识、周期或币种会删除这条预算的告警状态；只改限额或启用状态不会重置它。
- 更新通过数据库条件推进 `alerted_level`（比较并交换）：共享数据库的多个副本同时巡检时，只有推进成功的那个副本会记录计数、发布进程内事件并写告警日志。这是去重，不是可靠消息投递；在状态落库与写出信号之间进程退出可能错过那次信号。
- **没有恢复通知**：回落到 `OK` 不会发一条「已恢复」告警。

### 可观测信号

巡检命中新的级别时：

1. 写一条 `WARN` 结构化日志，消息形如 `Cost budget threshold reached: level=... budgetId=... scopeType=... period=... currency=... limit=... spent=... ratio=... windowStart=... windowEnd=...`。日志**不包含** `scopeId`，避免把 API Key 的 ID 写进日志。
2. 对应级别加一：`<prefix>budget_threshold_reached_total{level="warning"|"exceeded"}`。
3. 发布进程内 Spring 事件 `CostBudgetThresholdReachedEvent`，携带预算 ID、范围、周期、币种、限额、已用、级别、窗口起止与 `reachedAt`。仓库没有接邮件、Webhook、企业 IM 等外部推送通道；需要外部通知时请基于指标或日志另行配置。

每次巡检还会更新启用预算的三个 Gauge：

| 指标 | 类型 | 含义 | 标签 |
| --- | --- | --- | --- |
| `<prefix>budget_spend_amount` | Gauge | 当前窗口已用金额 | `budget_id`、`scope_type`、`period`、`currency` |
| `<prefix>budget_limit_amount` | Gauge | 预算限额 | 同上 |
| `<prefix>budget_utilization_ratio` | Gauge | 已用 / 限额（比率，不是百分比） | 同上 |

`<prefix>` 来自 `monitoring.prefix`（默认 `jairouter`），实际拼成 `jairouter_`；若把 `monitoring.prefix` 设为空字符串，则指标名没有前缀。指标与日志都不带 `scopeId`。只有启用、且对应的 API Key 仍存在（对 `API_KEY` 预算而言）的预算会出现在 Gauge 中；停用、删除或关联 API Key 被删除的预算会在下一次巡检后被移除。读状态接口不会刷新 Gauge，新启用或新创建的预算最迟在下一轮巡检（通常 60 秒内，耗时另计）出现。

配置管理接口的新建、更新、删除会立即移除对应预算的 Gauge；下一次巡检按最新配置重新建立或保持移除。阈值 Counter 不回退；进程重启后由 Micrometer 正常从 0 开始。

### 已知边界与延迟

- **软预算不参与请求路径**：不使用配额账本的预占/结算，也不会因预算状态改变 `failOpen`/`failClose`、限流或模型选择。
- **巡检有延迟**：巡检间隔是上一轮结束到下一轮开始的 `fixedDelay`，所以指标与提醒最多滞后一个巡检周期（60 秒）加执行时间。实时状态接口不受此延迟影响。
- **用量记账是异步且 best-effort**：`recordTokenUsage` 在请求主链路之外执行并吞掉异常只记 `ERROR` 日志，没有与请求同事务，也没有发件箱保证。若某次用量落库失败，它不会出现在 `token_usage`，预算和成本报表都看不到；预算数据也不会回溯补记未写入的用量。
- **API Key 删除后的预算**：其 `API_KEY` 预算行保留，状态接口仍按窗口内历史用量计算；但巡检跳过该预算（不告警、不建 Gauge）。管理员可停用、改限额或删除它。新建一个 `API_KEY` 预算，或把已有预算改绑到另一个 API Key 时，目标 API Key 必须存在（否则返回 `400`）；已删除 Key 的预算在保持原 `scopeId` 时可以继续更新其他字段。
- **不负责定价**：未定价用量被排除，不代表它不消耗供应商额度。请先用成本核算与对账页的办法补齐价格并关注未定价统计。
- 成本硬上限（超额拒流）、按用户/模型/服务等更细粒度、按预算配置不同时区或不同告警百分比，都不在 3.11 的实现范围内。

## 控制台

- **配额运行时配置**页的「成本预算」区块：列出各预算的范围、周期、币种、限额与状态，可新建、编辑、启用/停用、删除。写操作依赖 `config:quota:write`，只读用户看不到写按钮。
- **配额用量监控**页的「成本预算状态」区块：展示已用、限额、剩余、利用率、级别（正常/预警/超预算）、窗口与评估时间，并标记已停用预算。按币种独立展示，不做换算或合计；只读用户也可在拥有 `monitoring:quota:read` 时查看。
- **Token 用量分析**页展示按币种成本报表，见[成本核算与对账](cost-accounting.md#cost-report-by-currency)。

## API

下面只展示 `RouterResponse` 的 `data` 部分；真实响应外层是项目统一的 `RouterResponse`。所有时间是不带时区偏移的 ISO-8601 本地时间，例如 `2026-12-26T03:00:00`。权限沿用既有的配额规则，没有新增权限码。

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `GET /api/config/quota/budgets` | `config:quota:read` | 列出预算；可选查询参数 `scopeType`、`scopeId`、`period`、`currency`、`enabled` |
| `POST /api/config/quota/budgets` | `config:quota:write` | 新建预算，成功返回 `201` |
| `PUT /api/config/quota/budgets/{id}` | `config:quota:write` | 更新预算；未出现在请求体或值为 `null` 的字段保持原值 |
| `DELETE /api/config/quota/budgets/{id}` | `config:quota:write` | 删除预算及其告警状态，成功返回空的 `data` |
| `GET /api/monitoring/quota/budgets` | `monitoring:quota:read` | 列出全部预算的实时状态（含已停用） |
| `GET /api/monitoring/quota/budgets/{id}` | `monitoring:quota:read` | 查询单个预算的实时状态；不存在返回 `404` |

错误语义：请求体缺失、枚举非法、币种不支持、金额不合法、`API_KEY` 的 `scopeId` 为空或指向不存在的 Key 等返回 `400`；预算不存在返回 `404`；维度冲突返回 `409`。配置更新对 `scopeType` 为 `GLOBAL` 时会把 `scopeId` 归一为 `*`；对 `API_KEY` 保持并校验 `scopeId` 对应的 Key 存在。

### 新建与局部更新示例

```bash
POST /api/config/quota/budgets
Content-Type: application/json

{
  "scopeType": "GLOBAL",
  "scopeId": "*",
  "period": "MONTHLY",
  "currency": "USD",
  "limitAmount": "100.00",
  "enabled": true
}
```

`201 Created` 的 `data`：

```json
{
  "id": 1,
  "scopeType": "GLOBAL",
  "scopeId": "*",
  "period": "MONTHLY",
  "currency": "USD",
  "limitAmount": "100.00",
  "enabled": true,
  "createdAt": "2026-12-26T03:00:00",
  "updatedAt": "2026-12-26T03:00:00"
}
```

为某个 API Key 建预算时填 `scopeType: "API_KEY"` 和该 Key 的 ID，例如：

```json
{
  "scopeType": "API_KEY",
  "scopeId": "key_abc123",
  "period": "DAILY",
  "currency": "CNY",
  "limitAmount": "20.00"
}
```

局部更新例如停用并把限额提到 `150.00`：

```bash
PUT /api/config/quota/budgets/1
Content-Type: application/json

{ "limitAmount": "150.00", "enabled": false }
```

### 状态响应示例

```json
{
  "budgetId": 1,
  "scopeType": "GLOBAL",
  "scopeId": "*",
  "period": "MONTHLY",
  "currency": "USD",
  "limitAmount": "100.00",
  "spentAmount": "83.20",
  "remainingAmount": "16.80",
  "utilizationRatio": "0.832000",
  "level": "WARNING",
  "enabled": true,
  "windowStart": "2026-12-01T00:00:00",
  "windowEnd": "2027-01-01T00:00:00",
  "evaluatedAt": "2026-12-26T03:00:00"
}
```

这是某一时刻的实时计算结果；`evaluatedAt` 在每次请求状态时更新。字段含义见上文「用量与级别怎么算」。

## 升级注意（PostgreSQL 存量部署）

v3.11 的 V32 迁移除新建 `cost_budget`、`cost_budget_state` 两张表外，还会在存量表 `token_usage` 上创建索引 `idx_token_usage_api_key_occurred (api_key_id, occurred_at)` 与 `idx_token_usage_currency_occurred (cost_currency, occurred_at)`。Flyway 事务里只能写普通 `CREATE INDEX`，大表建索引期间写入会被阻塞到建完。可在维护窗口先手工执行 `CREATE INDEX CONCURRENTLY IF NOT EXISTS ...` 创建同定义索引，再让迁移运行——脚本使用 `IF NOT EXISTS`，会跳过已存在的索引。`cost_budget` 两张是新表，没有这项阻塞。H2 与 PostgreSQL 的迁移脚本必须成对保持语义一致。
