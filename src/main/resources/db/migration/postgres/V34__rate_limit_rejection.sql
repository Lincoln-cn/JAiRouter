-- V34：限流/配额拒绝事件表（v3.13.1 R，issue #2180）
--
-- 语义与 h2/V34__rate_limit_rejection.sql 一致。

CREATE TABLE IF NOT EXISTS rate_limit_rejection (
    id            BIGSERIAL PRIMARY KEY,
    occurred_at   TIMESTAMP     NOT NULL,
    event_date    VARCHAR(10)   NOT NULL,
    event_hour    INTEGER       NOT NULL,
    reason        VARCHAR(32)   NOT NULL,
    service_type  VARCHAR(32),
    model_name    VARCHAR(128),
    api_key_id    VARCHAR(64),
    user_id       VARCHAR(128),
    quota_metric  VARCHAR(32),
    quota_window  VARCHAR(16)
);

CREATE INDEX IF NOT EXISTS idx_rate_limit_rejection_occurred ON rate_limit_rejection (occurred_at);
CREATE INDEX IF NOT EXISTS idx_rate_limit_rejection_user_time ON rate_limit_rejection (user_id, occurred_at);
CREATE INDEX IF NOT EXISTS idx_rate_limit_rejection_key_time ON rate_limit_rejection (api_key_id, occurred_at);
CREATE INDEX IF NOT EXISTS idx_rate_limit_rejection_bucket ON rate_limit_rejection (event_date, event_hour);

-- ⚠️ rate_limit_rejection 是本次新建表，索引在这里即时创建不会等大表回填；
-- Flyway 事务内不能写 CONCURRENTLY，存量部署仍可按 V27/V32 的约定先在维护窗口手工预建：
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_rate_limit_rejection_occurred
--       ON rate_limit_rejection (occurred_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_rate_limit_rejection_user_time
--       ON rate_limit_rejection (user_id, occurred_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_rate_limit_rejection_key_time
--       ON rate_limit_rejection (api_key_id, occurred_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_rate_limit_rejection_bucket
--       ON rate_limit_rejection (event_date, event_hour);
