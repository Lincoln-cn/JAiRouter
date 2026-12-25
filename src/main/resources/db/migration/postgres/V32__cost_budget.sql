-- 成本预算与成本报表（v3.11 主题 B）
--
-- 与 h2/V32__cost_budget.sql 语义一致：预算按「范围 × 周期 × 币种」存储限额，
-- 金额为原币种金额、不做跨币种折算；软预算只做告警与报表，不参与请求放行。
--
-- 统计窗口一律 [start, end)：历史 sumCostByCurrencyByTimeRange 用 BETWEEN 两端闭，
-- 新查询不复用它；新索引服务于成本预算聚合与成本报表：
--   - API_KEY 维度：api_key_id + occurred_at（GLOBAL 用 cost_currency + occurred_at）
--   - 币种报表：cost_currency + occurred_at
--
-- ⚠️ 存量部署注意：token_usage 是存量表，本脚本在 Flyway 事务里只能写普通 CREATE INDEX。
-- 大表建索引期间写入会被阻塞到建完；可在维护窗口先手工执行：
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_token_usage_api_key_occurred
--       ON token_usage (api_key_id, occurred_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_token_usage_currency_occurred
--       ON token_usage (cost_currency, occurred_at);
-- 手工建过之后下面的 IF NOT EXISTS 会直接跳过。cost_budget 两张是新表，无需该处理。

CREATE TABLE IF NOT EXISTS cost_budget (
    id             BIGSERIAL      PRIMARY KEY,
    scope_type     VARCHAR(16)    NOT NULL,
    scope_id       VARCHAR(255)   NOT NULL,
    period         VARCHAR(16)    NOT NULL,
    currency       VARCHAR(8)     NOT NULL,
    limit_amount   NUMERIC(18, 8) NOT NULL,
    enabled        BOOLEAN        NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMP      NOT NULL,
    updated_at     TIMESTAMP      NOT NULL,
    CONSTRAINT uk_cost_budget_scope
        UNIQUE (scope_type, scope_id, period, currency)
);

-- 越线提醒状态：一个预算一行（budget_id 即 cost_budget.id，不建外键）。
-- alerted_level：0 无、1 WARNING、2 EXCEEDED；window_start 用于窗口切换时重置提醒级别。
CREATE TABLE IF NOT EXISTS cost_budget_state (
    budget_id      BIGINT     PRIMARY KEY,
    window_start   TIMESTAMP  NOT NULL,
    alerted_level  SMALLINT   NOT NULL DEFAULT 0,
    updated_at     TIMESTAMP  NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_token_usage_api_key_occurred
    ON token_usage (api_key_id, occurred_at);

CREATE INDEX IF NOT EXISTS idx_token_usage_currency_occurred
    ON token_usage (cost_currency, occurred_at);
