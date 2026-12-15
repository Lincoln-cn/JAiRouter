-- 黑名单过期清理按 status = 'EXPIRED' AND expires_at < :threshold 过滤并按 expires_at 排序（#1897）。
-- 此前没有对应索引，清理分片会反复全表扫描。
--
-- ⚠️ 存量部署注意：本脚本在 Flyway 的事务里执行，只能写普通 CREATE INDEX；表很大时
-- 建索引期间写入会被阻塞到建完，请在维护窗口先手工执行：
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_security_blacklist_status_expires_at
--       ON security_blacklist (status, expires_at);
-- 手工建过之后下面的语句会因 IF NOT EXISTS 直接跳过，等于零成本。
create index if not exists idx_security_blacklist_status_expires_at
    on security_blacklist (status, expires_at);
