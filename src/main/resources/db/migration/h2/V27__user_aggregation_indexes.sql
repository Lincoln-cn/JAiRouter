-- 按用户做时间聚合的查询此前没有可用索引：token_usage 的 user_id 从不在任何索引里，
-- 用户维度聚合只能全表扫。补 (user_id, occurred_at) / (user_id, created_at) 复合索引（#1535）。
-- H2 不支持 CREATE INDEX CONCURRENTLY，本地/测试库直接建即可（#1581 的预建指引只针对 PostgreSQL）。
create index if not exists idx_token_usage_user_time
    on token_usage (user_id, occurred_at);

create index if not exists idx_api_call_history_user_time
    on api_call_history (user_id, created_at);
