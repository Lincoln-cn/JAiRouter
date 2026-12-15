-- 黑名单过期清理按 status = 'EXPIRED' AND expires_at < :threshold 过滤并按 expires_at 排序（#1897）。
-- 此前没有对应索引，清理分片会反复全表扫描。H2 不支持 CREATE INDEX CONCURRENTLY，直接建即可。
create index if not exists idx_security_blacklist_status_expires_at
    on security_blacklist (status, expires_at);
