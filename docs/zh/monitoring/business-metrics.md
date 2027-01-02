# 业务指标分析

业务指标分析把已落库的调用历史（`api_call_history`）与 Token 用量（`token_usage`）聚合成 11 个固定口径的业务指标，供控制台「业务指标分析」页面（`/monitoring/business-metrics`）和四个只读 HTTP 端点使用。查询只读：不新建表、不改写样本、不写安全审计。

> 数据来自已经落库的样本行，而不是实时流式计数。调用历史由异步批量写入（缓冲队列满时会丢弃样本），Token 用量在请求结束后结算写入，两者都有写入延迟。因此同一窗口的数值与 Micrometer 实时指标（`/actuator/prometheus`）不会逐项相等。

## 指标口径

权威定义在 `BusinessMetricDefinition`；`GET /api/monitoring/business-metrics/catalog` 返回同样的目录与公式，页面据此展示。

| 指标 key | 名称 | 单位 | 真源 | 公式与说明 |
| --- | --- | --- | --- | --- |
| `request_count` | 请求量 | `requests` | `api_call_history` | `COUNT(*)`，窗口内已落库的请求行数；不含限流/配额拒绝（被拒绝的请求由 v3.13.1 的[限流拒绝统计](rejection-stats.md)单独计量） |
| `success_rate` | 成功率 | `percent` | `api_call_history` | `SUM(CASE WHEN is_success THEN 1 ELSE 0 END) / COUNT(*) * 100`；分母为 0 时返回 `null` |
| `error_rate` | 错误率 | `percent` | `api_call_history` | `SUM(CASE WHEN NOT is_success THEN 1 ELSE 0 END) / COUNT(*) * 100` |
| `error_count` | 错误数 | `requests` | `api_call_history` | `is_success = false` 的行数 |
| `latency_avg_ms` | 平均延迟 | `ms` | `api_call_history` | `AVG(response_time_ms)`；无样本或全为 `NULL` 时返回 `null`；不提供分位 |
| `prompt_tokens` | 输入 Token | `tokens` | `token_usage` | `SUM(prompt_tokens)`，只计非空值 |
| `completion_tokens` | 输出 Token | `tokens` | `token_usage` | `SUM(completion_tokens)`，只计非空值 |
| `total_tokens` | 总 Token | `tokens` | `token_usage` | `SUM(total_tokens)`，包含 `estimated = true` 的估算值 |
| `cost_amount` | 成本 | `currency` | `token_usage` | `SUM(cost_amount) WHERE cost_currency = :currency`；必须传 `currency`，不换算汇率，未定价（`cost_amount` 为 `NULL`）的行不计入 |
| `cost_per_request` | 单次请求成本 | `currency/request` | `token_usage`（派生） | `SUM(cost_amount) / COUNT(*) WHERE cost_currency = :currency`；`COUNT(*)` 是**同币种已定价**的 `token_usage` 行数 |
| `cost_per_1k_tokens` | 每千 Token 成本 | `currency/1k_tokens` | `token_usage`（派生） | `SUM(cost_amount) / SUM(total_tokens) * 1000 WHERE cost_currency = :currency`；分母是同币种已定价行的 `total_tokens` 之和 |

数值约定：

- `success_rate` / `error_rate` 是 0 到 100 的百分数，按 `HALF_UP` 保留 4 位小数；平均延迟保留 2 位小数；成本类金额与派生成本保留 8 位小数。
- 无样本或分母为 0 时 `value` 为 `null`（JSON 中显式输出 `null`），**不会回落成 0**。
- `sampleCount` 是真正参与该指标聚合的非空行数：请求量类指标是请求行数，平均延迟只计耗时非空的行，Token 只计对应字段非空的行，成本类只计指定币种且金额非空的行。
- 成本类指标只看传入的单一币种，不做跨币种合计；响应会回显实际使用的币种（`currency` 字段与 `meta.currency`）。

## 数据来源与保留期

| 真源表 | 保留期配置键 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `api_call_history` | `jairouter.call-history.retention-days` | 30 天 | 调用记录（异步批量写入，缓冲满时丢弃）；请求量、成功率、错误率、错误数、平均延迟来自这里 |
| `token_usage` | `jairouter.monitoring.token-usage.retention-days` | 90 天 | Token 用量与已结算成本；8 个 Token/成本指标来自这里 |

- 清理历史数据的后台任务与查询裁剪都读取这两个保留期配置。
- 一次查询涉及多个指标时，**裁剪边界取所选指标真源中较小的保留期**。只要查询里包含调用历史类指标，整个查询的有效窗口就只到 30 天前；只查 Token/成本指标时按 90 天处理。

## 查询窗口、时区与裁剪

- 时间范围是左闭右开区间 `[from, to)`，格式为 ISO-8601：可以带时区偏移（如 `2027-01-01T00:00:00+08:00` 或 `Z`），也可以不带偏移（按服务器本地时间解释）。
- 省略 `to` 时取当前时间；省略 `from` 时取 `to - 24 小时`。默认窗口是最近 24 小时。
- `from` 必须早于 `to`；请求跨度超过 `max-range-days`（默认 90 天）返回 400。
- 带偏移的时间会换算到服务器时区（`ZoneId.systemDefault()`）后再查询；不带偏移的时间直接视为服务器时区。
- 请求窗口会被裁剪：起点不能早于「当前时间减去保留期」，终点不能晚于「当前时间」。响应 `data.range` 同时给出请求窗口 `from`/`to`、实际查询窗口 `effectiveFrom`/`effectiveTo` 与 `clamped` 标记。
- 如果裁剪后有效窗口为空（例如整个范围早于保留期），接口返回 400，提示查询范围不在数据保留期内。
- 响应 `meta` 含 `timezone`（请求带偏移时为该偏移，否则为服务器时区）、`serverTimezone`（服务器时区）、`generatedAt`（本次计算时间）；传入币种时还有 `currency`。分桶边界一律按服务器时区对齐。

## 时间序列与分桶

`GET /api/monitoring/business-metrics/timeseries` 把每个指标拆成按时间对齐的桶（`data.bucket` 为实际使用的 `hour` 或 `day`）：

| `bucket` | 说明 |
| --- | --- |
| `auto`（默认） | 有效窗口不超过 2 天时按小时，否则按天 |
| `hour` | 仅支持有效窗口不超过 7 天；超过返回 400 |
| `day` | 按天；受 `max-range-days` 上限约束 |

- 桶从有效窗口起点向下取整（小时或天的开始）到有效窗口终点，起点为 `bucketStart`，结束（不含）为 `bucketEnd`；空桶保留为 `value = null`、`sampleCount = 0`，趋势图会显示为空缺而不是 0。
- `timeseries` 要求传入的时间偏移与服务器时区一致；带其他偏移（例如服务器在 `+08:00` 却传了 `Z`）会返回 400 并提示分桶只支持服务器时区，需要换算为服务器时区或不带偏移传入。`summary` 与 `breakdown` 没有这个限制。
- 响应 `series` 是「指标 key → 数据点数组」的映射。每个数据点包含 `bucketStart`、`bucketEnd`、`value`、`sampleCount`，请求了对比时还会有 `baselineValue` 与 `changePct`。

## 环比与同比（对比）

`summary` 与 `timeseries` 支持可选参数 `compare`；`breakdown` 不支持对比。

| 取值 | 基线窗口（基于裁剪后的有效窗口） |
| --- | --- |
| `prev_period` | 与有效窗口**等长**、紧邻其前的窗口 `[effectiveFrom - 长度, effectiveFrom)` |
| `prev_year` | 有效窗口整体减 1 个日历年（2 月 29 日落到 2 月 28 日） |

- 基线窗口同样按「当前时间减去保留期」到「当前时间」裁剪，结果放在 `comparison.range`。
- 基线被部分裁剪时 `baselineClamped = true`；基线完全落在保留期之外或不可用时 `comparison` 为 `null` 且 `baselineUnavailable = true`，不会伪造基线值。
- `changePct = (当前值 - 基线值) / |基线值| * 100`，按 `HALF_UP` 保留 4 位小数；当前值或基线值为 `null`、或者基线值为 0 时 `changePct` 为 `null`。
- `summary` 的对比结果在 `comparison.metrics[指标 key]`（`{ baseline, changePct }`）；`timeseries` 的对比结果直接挂在每个数据点上，`comparison` 只描述对比类型与基线窗口范围。时序桶对齐：基线桶数与当前桶数相同时逐位对齐，否则按时间锚点对齐后匹配。

## 维度过滤、分组与分页

- `filter` 是可重复的查询参数，格式为 `维度名:值`，值做精确匹配；不同维度之间为 AND。可重复传入多个维度，但**同一个维度重复出现会返回 400**。维度只能是 `serviceType`、`model`、`provider`、`apiKeyId`、`userId`，未知维度或格式错误返回 400。
- `breakdown` 必须指定 `groupBy`（取值同上五个维度之一）。响应行 `rows[]` 的 `key` 是维度值（可能为 `null`），`values` 是「指标 key → `MetricValue`」。
- `breakdown` 的 `sortBy` 默认 `value`（按 `metrics` 中第一个指标排序），也可以取 `name`（按分组键字典序）或本次请求过的任意指标 key，其他值返回 400；`sortOrder` 只能是 `asc` 或 `desc`（默认 `desc`）。`page` 从 0 开始，`size` 默认 20、范围 1–100；分页发生在分组聚合之后，`totalElements`/`totalPages` 描述全部分组。

## HTTP 接口

基础路径 `/api/monitoring/business-metrics`，全部为 `GET`，需要登录认证：

| 端点 | 必填参数 | 可选参数 | `data` 结构 |
| --- | --- | --- | --- |
| `/catalog` | 无 | 无 | `items[]`：`key`、`name`、`unit`、`source`、`retentionDays`、`dimensions`、`requiresCurrency`、`derived`、`expression`、`note` |
| `/summary` | `metrics` | `from`、`to`、`filter`（可重复）、`currency`、`compare` | `range`、`currency`、`metrics`（指标 key → `{ value, sampleCount, unit }`）、`comparison`、`baselineClamped`、`baselineUnavailable` |
| `/timeseries` | `metrics` | `from`、`to`、`filter`、`currency`、`bucket`、`compare` | `range`、`currency`、`bucket`、`series`、`comparison`、`baselineClamped`、`baselineUnavailable` |
| `/breakdown` | `metrics`、`groupBy` | `from`、`to`、`filter`、`currency`、`sortBy`、`sortOrder`、`page`、`size` | `range`、`currency`、`groupBy`、`rows`、`totalElements`、`totalPages`、`page`、`size` |

- `metrics` 是逗号分隔的指标 key，必填；重复的 key 会去重；空项、未知指标或个数超过 `max-metrics`（默认 11）返回 400。
- 成本类指标（`cost_amount`、`cost_per_request`、`cost_per_1k_tokens`）必须传 `currency`，否则返回 400；支持的币种只有 `USD`、`CNY`、`EUR`、`JPY`、`GBP`（忽略大小写与首尾空白后转大写）。
- 响应外层是统一包装 `RouterResponse`：`success`、`message`、`data`、`meta`（时间戳等）；失败时 `data` 为空并带 `errorCode`。

示例：

```bash
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/monitoring/business-metrics/summary?metrics=request_count,success_rate,latency_avg_ms&from=2027-01-01T00:00:00&to=2027-01-02T00:00:00&compare=prev_period"
```

响应（节选，省略外层包装的其它字段）：

```json
{
  "data": {
    "range": {
      "from": "2027-01-01T00:00:00",
      "to": "2027-01-02T00:00:00",
      "effectiveFrom": "2027-01-01T00:00:00",
      "effectiveTo": "2027-01-02T00:00:00",
      "clamped": false
    },
    "currency": null,
    "metrics": {
      "request_count": { "value": 120, "sampleCount": 120, "unit": "requests" },
      "success_rate": { "value": 97.5, "sampleCount": 120, "unit": "percent" }
    },
    "comparison": {
      "compare": "prev_period",
      "range": { "from": "...", "to": "...", "effectiveFrom": "...", "effectiveTo": "...", "clamped": false },
      "metrics": {
        "request_count": { "baseline": { "value": 100, "sampleCount": 100, "unit": "requests" }, "changePct": 20.0 }
      }
    },
    "baselineClamped": false,
    "baselineUnavailable": false
  },
  "meta": {
    "timezone": "Asia/Shanghai",
    "serverTimezone": "Asia/Shanghai",
    "generatedAt": "2027-01-02T12:00:00"
  }
}
```

错误语义：

- 400 `INVALID_PARAM`：指标为空/未知/超数量，过滤条件格式错误或重复，时间格式错误、`from >= to`、跨度超限、窗口完全不在保留期，缺少或不支持的 `currency`，`bucket` / `compare` / `groupBy` / `sortBy` / `sortOrder` / `page` / `size` 非法，或 `timeseries` 时区偏移与服务器不一致等。
- 401 / 403：未认证或没有对应的业务指标读权限。
- 503 `SERVICE_NOT_AVAILABLE`：功能被 `enabled=false` 关闭，或查询超过 `query-timeout-ms`（默认 10000 毫秒）；超时提示缩小时间范围后重试。
- 任意一个指标的查询失败都会让整次请求失败，不会把失败指标静默写成 0。

## 权限与数据范围

| 权限码 | 含义 | 默认角色模板 |
| --- | --- | --- |
| `monitoring:businessmetrics:read` | 全局视图：所有用户与全部 API Key 的数据 | ADMIN、OPERATOR、VIEWER |
| `monitoring:businessmetrics:self:read` | 本人视图：仅本人（`user_id` 为登录用户）及其创建的 API Key 的数据 | 仅 USER（ADMIN 的全局权限不受限） |

- 只有 `self:read` 的调用方，返回数据会按 `user_id = 当前登录用户 OR api_key_id IN (该用户创建的 API Key)` 过滤；该用户没有创建过 API Key 时只剩 `user_id` 条件。
- 菜单与路由入口按是否持有任一业务指标读权限显示。查询是只读操作，不产生安全审计事件。
- 权限码总数与角色模板的完整口径见 [RBAC 权限矩阵](../security/rbac-permissions.md)。

## 配置

模块配置文件 `config/monitor/business-metrics.yml`（由 `application.yml` 的 `spring.config.import` 引入）：

```yaml
jairouter:
  monitoring:
    business-metrics:
      enabled: true
      query-timeout-ms: 10000
      max-range-days: 90
      max-metrics: 11
```

| 配置键 | 默认值 | 说明 |
| --- | --- | --- |
| `jairouter.monitoring.business-metrics.enabled` | `true` | 关闭后所有业务指标端点返回 503（权限校验仍然先执行） |
| `jairouter.monitoring.business-metrics.query-timeout-ms` | `10000` | 单次查询整体超时（毫秒），超时返回 503 |
| `jairouter.monitoring.business-metrics.max-range-days` | `90` | 请求跨度上限（天）；取值不大于 0 时不限制 |
| `jairouter.monitoring.business-metrics.max-metrics` | `11` | 单次查询最多指标数；取值不大于 0 时不限制 |

保留期不在这份配置里：调用历史读 `jairouter.call-history.retention-days`，Token 用量读 `jairouter.monitoring.token-usage.retention-days`，两者同时作用于清理任务与业务指标查询裁剪。

## 控制台页面

「运行观测 → 业务指标分析」页面（路由 `/monitoring/business-metrics`）调用上述 API：

- **时间范围**：最近 24 小时、7 天、30 天、90 天或自定义起止时间；自定义时间以服务器本地时间（不带偏移）提交。
- **筛选**：指标多选（默认请求量、成功率、平均延迟、成本），服务类型、模型、上游、API Key、调用方五个单值精确筛选，时间粒度自动/小时/天，对比不对比/环比/同比，币种选择。
- **汇总**：汇总卡片显示指标值与样本数；值为 `null` 时显示「—」而不是 0。查询汇总与时序时页面还会一并请求单位成本指标（`cost_per_request`、`cost_per_1k_tokens`），用于下方独立的「单位成本」卡片。
- **趋势图**：每个指标一条折线；请求了对比时，存在基线数据的指标会画出虚线基线系列；空桶保持空缺（不连成 0 线）。
- **分组明细**：按上述五个维度之一分组，可按值、名称或已选指标排序，并分页浏览；页面分页与筛选变化会重新查询。
- **提示条**：展示服务器时区、窗口裁剪与基线裁剪/基线不可用提示、数据来源说明，以及当前口径边界提示。

## 当前边界

以下内容不在本页与四个端点的范围内，页面与文档均不展示为已支持：

- 延迟分位（P50 / P95 / P99）、QPS/RPS 等速率指标；
- 响应缓存命中率（请求量来自已落库调用记录，不含被拒绝的请求；数据面 `/v1/**` 的 429 限流/配额拒绝计数由 v3.13.1 的[限流拒绝统计](rejection-stats.md)单独提供）；
- 跨币种汇率换算或跨币种合计；
- 同一维度的多值（IN）过滤、任意自定义时间粒度；
- 导出报表、异步任务或自定义保留期。

## 常见问题

- **查询返回 400「查询范围不在数据保留期内」**：请求窗口整体早于对应真源的保留期。检查所查指标是否含调用历史类（30 天），或改用更近的时间范围。
- **`timeseries` 返回 400 提示分桶仅支持服务器时区**：`from`/`to` 带了与服务器时区不一致的偏移。改为不带偏移的服务器本地时间，或把时间换算到服务器时区后去掉偏移。
- **成本类指标返回 400「成本类指标必须指定 currency 参数」**：成本指标必须显式传 `currency`，且只能是 `USD`/`CNY`/`EUR`/`JPY`/`GBP`。
- **卡片或折线是「—」/ `null`**：该窗口没有匹配样本、样本缺少对应字段（如没有耗时的记录、没有定价的记录），或分母为 0。查看 `sampleCount` 可判断是哪种情况。
- **对比结果缺失**：看 `baselineUnavailable` 与 `baselineClamped`；同比窗口通常早于 90/30 天保留期，因此默认保留期下 `prev_year` 很可能不可用。
- **数据比实时监控少一点**：两处口径不同。业务指标只统计已落库样本，调用历史是异步批量写入且队列满时丢弃；实时 Micrometer 指标按请求即时计数。
