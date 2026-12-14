-- SLA 凭据过期清理此前按 expires_at / revoked_at / used_at 过滤，但这些谓词列没有索引（#1857）。
-- 清理是周期任务，会按分片反复查询同一批谓词，补上单列索引。
-- H2 不支持 CREATE INDEX CONCURRENTLY，本地/测试库直接建即可。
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
