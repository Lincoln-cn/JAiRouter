-- 模型价格表（成本归属第 1 步）
--
-- 与 h2/V10__model_pricing.sql 语义一致：按「供应商 + 模型」记录每百万 token 的
-- 输入/输出单价，带 effective_from 形成价格历史 —— 改价不覆写旧行，查价时按
-- 用量发生时间取当时生效的那一档，历史成本才能复现。
--
-- 价格不落进 token_usage：价格是配置，用量是事实，混在一张表里改价会篡改历史口径。

CREATE TABLE IF NOT EXISTS model_pricing (
    id                         BIGSERIAL PRIMARY KEY,
    provider                   VARCHAR(100)   NOT NULL,
    model_name                 VARCHAR(255)   NOT NULL,
    input_price_per_million    NUMERIC(18, 8) NOT NULL,
    output_price_per_million   NUMERIC(18, 8) NOT NULL,
    currency                   VARCHAR(8)     NOT NULL,
    effective_from             TIMESTAMP      NOT NULL,
    enabled                    BOOLEAN        NOT NULL DEFAULT TRUE,
    created_at                 TIMESTAMP      NOT NULL,
    updated_at                 TIMESTAMP      NOT NULL,
    CONSTRAINT uk_model_pricing_provider_model_effective
        UNIQUE (provider, model_name, effective_from)
);

-- 查价按 (provider, model_name) 取 effective_from 最大的一条。
--
-- ⚠️ 存量部署注意（#1581）：本脚本在 Flyway 的事务里执行，因此这里只能写普通 CREATE INDEX。
-- model_pricing 是本次新建的空表，建索引不会遇到长事务阻塞；但若将来在已有数据的大表上
-- 补类似索引，请先在维护窗口手工执行：
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_model_pricing_lookup
--       ON model_pricing (provider, model_name, effective_from);
-- 手工建过之后下面的语句会因 IF NOT EXISTS 直接跳过，等于零成本。
-- 不写 DESC：B-tree 双向可扫，而实体上的 @Index 无法表达排序方向，
-- 写 DESC 会让 H2BaselineMatchesEntityModelTest 的两次 schema 快照对不上。
CREATE INDEX IF NOT EXISTS idx_model_pricing_lookup
    ON model_pricing (provider, model_name, effective_from);
