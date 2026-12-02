-- #1349：按 MAX(version) 重算 config_data.is_latest（V21 的补偿迁移）。
--
-- 背景：V21（#1249）在清理重复行后重建 is_latest 时用的是 MAX(id)（插入顺序），
-- 而不是 MAX(version)（版本号最大）。存量数据里 version 与 id 顺序脱节时
-- （正是 V21 要修的重复版本场景），is_latest 会被标到旧版本行上；
-- 且 V21 第一步 UPDATE config_data SET is_latest = FALSE 先把原标记清空了，不可回滚。
--
-- 为什么另起一版而不是改 V21：Flyway 对已应用迁移做 checksum 校验，
-- 改 V21 文件会让已部署的库启动时报 Migration checksum mismatch。
-- 因此 V21 原样保留 —— 它只保证「同一 (config_key, version) 只留一行 + 唯一约束」，
-- 不保证 is_latest 指向版本号最大的行；is_latest 的正确性由本补偿迁移保证。
--
-- SQL 通用，H2 与 PostgreSQL 各一份（两侧内容相同）。

-- 先清空再按版本号重建：每个 config_key 取 version 最大的一行
-- （version 相同时取 id 更大的，保持与 V21 去重保留行一致）。
UPDATE config_data SET is_latest = FALSE;

UPDATE config_data cd SET is_latest = TRUE
 WHERE cd.id = (
     SELECT c2.id FROM config_data c2
      WHERE c2.config_key = cd.config_key
      ORDER BY c2.version DESC, c2.id DESC
      LIMIT 1
 );
