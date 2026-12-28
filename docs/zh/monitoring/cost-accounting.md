# 成本核算与对账

这一页说明网关记下来的成本是怎么算出来的、数据在哪里，以及怎么把它与供应商账单对齐。

> 前提：模型单价要先配进 `jairouter.cost.pricing.models`（见[应用配置](../configuration/application-config.md#成本价格costpricing)）。没配单价的调用不会产生成本数字，只会留空。

## 成本怎么算

一次调用的成本 = 输入部分 + 输出部分：

```
cost_amount = round(prompt_tokens × input_per_million / 1_000_000, 8)
            + round(completion_tokens × output_per_million / 1_000_000, 8)
```

四个约定：

- **单价的单位是「每百万 token」**，与供应商定价页的口径一致。
- **固定 8 位小数、四舍五入（HALF_UP）**。输入与输出各自先折算再加总，避免不同调用点的 scale 差异让 `SUM` 累积出偏差。
- **没配价格 = 空，不是 0**。空表示「算不出来」，0 表示「这个模型免费」——聚合时两者必须区分，否则对账会得出「账单有、本地没有」的错误结论。
- **`provider` 是实例的适配器类型名，不是供应商名**。`token_usage.provider` 写入的是被选中实例的 `adapterType`（如 `openai` / `azure` / `deepseek` / `bedrock` / `cohere`）；价格表里 `jairouter.cost.pricing.models[].provider` 必须与它逐字一致（不区分大小写），否则这次调用匹配不到价格、成本留空。

### 图片输入的估算与结算

实际用量和成本按上游返回的 `usage` 结算；配额预留阶段使用本地估算作保守预估。该估算对每个 `image_url` 图片块固定预留 **85 token**，不解析图片内容，也不代表模型真实消耗的视觉 token 数。因此不要用预留值代替 `prompt_tokens` 或据此核对供应商账单。图片路由必须使用支持视觉输入的适配器；详情见[路由规则配置](../configuration/routing-rules.md#vision-capability-routing)。

价格按 `effective_from` 生效：改价只影响之后的记录，已有记录保留当时的单价算出的成本。

## 数据在哪里

- 表 `token_usage`：`provider`、`model_name`、`prompt_tokens`、`completion_tokens`、`cost_amount`、`cost_currency`、`occurred_at`。
- 接口：`GET /api/token-usage/statistics`、`GET /api/token-usage/recent`、`GET /api/token-usage/cost-report`（控制台「Token 用量分析」页用到了它们）。
- 控制台：**Token 用量分析**页可看按模型、按 API Key 的成本聚合，以及按币种成本报表（含未定价与截断提示）。

对账要用全量明细，接口不够，直接查库导出 CSV。

## 按币种成本报表 {#cost-report-by-currency}

控制台「Token 用量分析」页的成本区块和接口 `GET /api/token-usage/cost-report` 使用同一份按币种报表。它回答「时间窗内每个币种花了多少、哪些用量没有价格」，是汇总视图，不替代上面的全量明细对账。

查询参数 `startTime`、`endTime` 都可选，格式为 ISO-8601 本地时间（例如 `2026-12-01T00:00:00`）：

- `endTime` 缺省取当前时间；`startTime` 缺省取 `当前时间 - 7 天`。两者独立补默认值；只要传了时间就使用传入值，不检查起止顺序。
- 时间边界与 `/statistics` 一致，底层是 `BETWEEN`，**两端都包含**；这与成本预算的 `[start, end)` 窗口不同，对账时不要混用同一组边界。

响应 `data` 的字段：

| 字段 | 含义 |
| --- | --- |
| `startTime`、`endTime` | 实际使用的窗口起止 |
| `byCurrency[]` | 每个币种一个桶：`currency`、`totalCost`（该币种已定价成本之和）、`requestCount`（已定价记录条数）、`totalTokens`（已定价记录的 `total_tokens` 之和） |
| `unpricedRequestCount` | 时间窗内 `cost_amount IS NULL` **或** `cost_currency IS NULL` 的记录条数 |
| `unpricedTotalTokens` | 上述未定价记录的 `total_tokens` 之和 |
| `truncated` | 本次受限读取是否只用了最近 20000 行（见下） |

`byCurrency[].totalCost` 和其他对外金额字段一样以**十进制 JSON 字符串**返回（例如 `"12.50000000"`）；客户端应按字符串展示或计算，不要先转成 JavaScript `number`，否则大额或小数位较多的成本会被舍入。

四个口径要点：

- **只把同时有金额和币种的记录放进币种桶**。`byCurrency` 为空数组表示窗口内没有已定价用量，不代表成本一定是 0（也可能全部是未定价）。
- **未定价不会混进任何币种桶**。它的条数和 token 数只体现在 `unpricedRequestCount`、`unpricedTotalTokens`，也不参与「已定价币种金额合计」。
- **不跨币种合计、不换汇**。各 `byCurrency[]` 独立存在；响应不给出跨币种总成本。
- **权限与数据范围**：拥有全局读权限 `monitoring:tokenusage:read` 时按 SQL 聚合全量数据，`truncated` 始终为 `false`。只拥有本人读权限 `monitoring:tokenusage:self:read` 时只统计当前账号自己的记录：按最近用量顺序最多读取 20000 行（`MAX_SCOPED_ROWS`）；若还有更多匹配行，`truncated=true`，此时币种桶、未定价条数与 token 数都只是这 20000 行的部分汇总。缩小时间范围后重查即可获得更准确的结果。恰好 20000 行且没有更多记录时 `truncated=false`。

成本预算（软预算告警）如何基于这些已定价金额按范围、周期与币种计算，见[成本预算](cost-budget.md)。

## 导出用量明细

H2（开发/演示环境）：

```sql
SELECT provider, model_name, prompt_tokens, completion_tokens, cost_amount, cost_currency, occurred_at
FROM token_usage
WHERE occurred_at >= TIMESTAMP '2026-12-01 00:00:00'
  AND occurred_at <  TIMESTAMP '2027-01-01 00:00:00';
```

PostgreSQL（生产环境）：

```sql
COPY (
  SELECT provider, model_name, prompt_tokens, completion_tokens, cost_amount, cost_currency, occurred_at
  FROM token_usage
  WHERE occurred_at >= TIMESTAMP '2026-12-01 00:00:00'
    AND occurred_at <  TIMESTAMP '2027-01-01 00:00:00'
) TO STDOUT WITH (FORMAT csv, HEADER true);
```

把结果存成 `usage.csv`，列名改成本仓库脚本认的名字即可（`provider`、`model`、`prompt_tokens`、`completion_tokens`、`cost_amount`、`cost_currency`）。

## 执行对账

仓库里有 `scripts/cost/reconcile-cost.py`，无第三方依赖：

```bash
# 1) 先确认公式口径没问题（用公开单价的固定样例，不需要任何密钥）
python scripts/cost/reconcile-cost.py --self-check

# 2) 与账单对齐
python scripts/cost/reconcile-cost.py --usage usage.csv --bill bill.json --threshold 0.01
```

账单文件按币种、供应商、模型三层组织：

```json
{
  "USD": {
    "openai": { "gpt-4o": 12.34, "gpt-4o-mini": 0.87 },
    "deepseek": { "deepseek-chat": 3.5 }
  }
}
```

输出是按 (供应商, 模型) 的差异表，`相对差` 超过 `--threshold`（默认 1%）的行会标「超阈值」，脚本退出码随之为 `1`。**「N 条无价格」提示**要单独看：它说明那部分用量根本没有参与成本计算，差异不是算错，是没算。

## 差异的常见原因

按实际遇到的频率排序：

1. **没配单价**——本地为空、账单有数。先查 `cost_amount IS NULL` 的记录数。
2. **提示缓存命中**——供应商对命中缓存的输入 token 收更低的价，网关目前只有一档输入单价，会把缓存命中的输入按原价算，本地偏高。
3. **批量接口与阶梯折扣**——批量 API 通常是五折左右，网关按标准价算，本地偏高。
4. **推理模型的思考 token**——有的供应商把推理 token 计入输出、有的单列。网关按供应商返回的 `completion_tokens` 记，口径差异会直接体现在差值上。
5. **音频与图像**——供应商按秒或按张计费，不在 token 口径内，网关不会为这类调用产生成本数字。
6. **币种与汇率**——配置的单价币种必须与账单币种一致；跨币种时网关不做换算，脚本按币种分组比较，不会把 USD 和 CNY 相加。
7. **账单滞后与时区**——供应商账单按 UTC 或美西时间切日，导出时间窗要与账单周期对齐再比。

第 2～5 条是**当前实现的已知边界**，不是缺陷：要在本地复现供应商的折后价，需要把折后单价直接配进价格表（例如把 `input_per_million` 填成账单实际单价），并在文档里注明。

## 建议的对账节奏

- **上线首月**：每周一次，主要盯「无价格」的记录和单价表是否覆盖了实际用到的模型。
- **稳定后**：每季度一次，重点看供应商调价与是否有新的计费口径（缓存、批量、推理 token）。

差异稳定集中在某一条原因上时，优先调价表或补文档说明，不要改计算公式——公式只要被改，历史记录与新记录就不可比了。
