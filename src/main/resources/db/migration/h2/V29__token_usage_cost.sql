-- token_usage 记录成本（成本归属第 2 步）
--
-- 语义与 postgres/V29__token_usage_cost.sql 一致：写入用量时就地按「发生时间当时生效的
-- 价格」把金额算好落库，而不是查询时按当前价格回算 —— 一次改价不会改写历史成本。
--
-- 两列都可空，且必须可空：没配价格的模型算不出金额。NULL = 未知，0 = 真的免费，
-- 聚合时 NULL 不参与 SUM，两者在结果里能区分开。

ALTER TABLE token_usage ADD COLUMN IF NOT EXISTS cost_amount NUMERIC(18, 8);

ALTER TABLE token_usage ADD COLUMN IF NOT EXISTS cost_currency VARCHAR(8);
