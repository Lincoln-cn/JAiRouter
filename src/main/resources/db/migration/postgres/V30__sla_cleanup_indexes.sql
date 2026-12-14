-- SLA 凭据过期清理此前按 expires_at / revoked_at / used_at 过滤，但这些谓词列没有索引（#1857）。
-- 清理是周期任务，会按分片反复查询同一批谓词，补上单列索引。
--
-- ⚠️ 存量部署注意：本脚本在 Flyway 的事务里执行，只能写普通 CREATE INDEX；表很大时
-- 建索引期间写入会被阻塞到建完，请在维护窗口先手工执行：
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_sla_refresh_tokens_expires ON sla_refresh_tokens (expires_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_sla_refresh_tokens_revoked ON sla_refresh_tokens (revoked_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_sla_bootstrap_tokens_expires ON sla_bootstrap_tokens (expires_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_sla_bootstrap_tokens_used ON sla_bootstrap_tokens (used_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_sla_bootstrap_tokens_revoked ON sla_bootstrap_tokens (revoked_at);
-- 手工建过之后下面的语句会因 IF NOT EXISTS 直接跳过，等于零成本。
create index if not exists idx_sla_refresh_tokens_expires
    on sla_refresh_tokens (expires_at);

create index if not exists idx_sla_refresh_tokens_revoked
    on sla_refresh_tokens (revoked_at);

create index if not exists idx_sla_bootstrap_tokens_expires
    on sla_bootstrap_tokens (expires_at);

create index if not exists idx_sla_bootstrap_tokens_used
    on sla_bootstrap_tokens (used_at);

create index if not exists idx_sla_bootstrap_tokens_revoked
    on sla_bootstrap_tokens (revoked_at);
