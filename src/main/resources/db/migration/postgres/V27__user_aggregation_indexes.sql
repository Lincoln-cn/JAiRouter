-- 按用户做时间聚合的查询此前没有可用索引：token_usage 的 user_id 从不在任何索引里，
-- 用户维度聚合只能全表扫。补 (user_id, occurred_at) / (user_id, created_at) 复合索引（#1535）。
--
-- ⚠️ 存量部署注意（#1581）：本脚本在 Flyway 的事务里执行，因此这里只能写普通 CREATE INDEX，
-- 大表上建索引期间写入会被阻塞到建完。表已经很大时，请在维护窗口先手工执行：
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_token_usage_user_time ON token_usage (user_id, occurred_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_api_call_history_user_time ON api_call_history (user_id, created_at);
-- 手工建过之后下面的语句会因 IF NOT EXISTS 直接跳过，等于零成本。
create index if not exists idx_token_usage_user_time
    on token_usage (user_id, occurred_at);

create index if not exists idx_api_call_history_user_time
    on api_call_history (user_id, created_at);
