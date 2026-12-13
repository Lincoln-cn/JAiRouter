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

价格按 `effective_from` 生效：改价只影响之后的记录，已有记录保留当时的单价算出的成本。

## 数据在哪里

- 表 `token_usage`：`provider`、`model_name`、`prompt_tokens`、`completion_tokens`、`cost_amount`、`cost_currency`、`occurred_at`。
- 接口：`GET /api/token-usage/statistics`、`GET /api/token-usage/recent`（控制台「Token 用量分析」页用的就是这两个）。
- 控制台：**Token 用量分析**页可看按模型、按 API Key 的成本聚合。

对账要用全量明细，接口不够，直接查库导出 CSV。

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
