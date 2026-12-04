-- V24: token_usage 新增 estimated（token 用量是否为估算）列（#1386）
--
-- 背景：后端未提供 usage 时网关按文本估算 token 用量（中文 2 字/token、英文 4 字/token），
-- 但估算与实报在库里无法区分 —— 对账 / 按用量计费类统计只能全信或全不信。
--
-- 手法：estimated BOOLEAN NOT NULL DEFAULT FALSE（写法与 V6 的 jwt_accounts.deleted 对齐）——
-- 实报 usage 为 FALSE、按文本估算为 TRUE；存量行一律 FALSE（V24 之前无此口径，如实报处理），
-- 不改写历史数据。
--
-- 为什么另起一版：Flyway checksum 不可修改已应用迁移（参考 V15 的分权口径分离、V19 的审计
-- 事件类型宽化），该改动必须走新版本。

ALTER TABLE token_usage ADD COLUMN IF NOT EXISTS estimated BOOLEAN NOT NULL DEFAULT FALSE;
