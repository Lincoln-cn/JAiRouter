-- #1506：配置导入（DefaultConfigMigrationService#importServiceConfig）新建 service_config 行时
-- 没有写 config_key / version / is_latest，插入后是 (NULL, NULL, NULL)：
-- 读取方全部走 findFirstByServiceTypeAndIsLatestTrue，永远查不到这一行，导入等于没发生。
--
-- 本迁移补齐存量行：version 缺省补 1，is_latest 缺省补 FALSE，再为每个 service_type
-- 把「版本最大的一行」标成 latest（只在该类型当前还没有 latest 行时补，避免覆盖正常数据）。
--
-- #1569：缺陷期每次导入都会新建一行，同一 service_type 可能有多行同为「最大版本」。
-- 这里用 NOT EXISTS 只取其中 id 最小的一行，避免一次把同类多行同时标成 latest。
--
-- SQL 通用，H2 与 PostgreSQL 各一份（两侧内容相同）。

UPDATE service_config SET version = 1 WHERE version IS NULL;
UPDATE service_config SET is_latest = FALSE WHERE is_latest IS NULL;

UPDATE service_config SET is_latest = TRUE
 WHERE id IN (
     SELECT c.id FROM service_config c
      WHERE c.version = (
          SELECT MAX(c2.version) FROM service_config c2
           WHERE c2.service_type = c.service_type)
        AND NOT EXISTS (
          SELECT 1 FROM service_config c3
           WHERE c3.service_type = c.service_type
             AND c3.version = c.version
             AND c3.id < c.id)
 )
   AND service_type NOT IN (
       SELECT c4.service_type FROM service_config c4 WHERE c4.is_latest = TRUE
   );
