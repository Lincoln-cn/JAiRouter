-- token_usage 记录成本（成本归属第 2 步）
--
-- 与 h2/V29__token_usage_cost.sql 语义一致：写入用量时就地按「发生时间当时生效的价格」
-- 把金额算好落库，而不是查询时再按当前价格回算 —— 改价不追溯历史成本。
--
-- 两列都可空，且必须可空：没有配置价格的模型算不出金额，NULL 表示「未知」，
-- 与 0（真的免费）区分开。聚合时注意 NULL 不参与 SUM。
--
-- 币种随行存储：同一张表里可能混着不同币种的价格行，聚合前必须先按币种分组。

ALTER TABLE token_usage ADD COLUMN IF NOT EXISTS cost_amount NUMERIC(18, 8);

ALTER TABLE token_usage ADD COLUMN IF NOT EXISTS cost_currency VARCHAR(8);
