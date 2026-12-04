-- V25：IP 黑名单拦截使用独立审计事件类型（issue #1396）
--
-- 背景：auth/filter/IpBlacklistEnforcementFilter 命中黑名单时复用 SUSPICIOUS_ACTIVITY，
-- 与「异常行为检测」混在一起，事后按类型统计分不出来「有多少次是明确的黑名单拦截」。
--
-- 本版只扩 security_audit.event_type 的库级取值：新增 IP_BLACKLIST_BLOCKED（42 → 43 个）。
-- 手法与 V7、V15、V16、V17、V20、V23 相同。为什么不改 V23：Flyway checksum 校验，
-- 改已应用迁移会让已部署的库启动失败。
--
-- 版本号跳过 V24：同期另一条并行分支占用 V24（token_usage 估算标记），
-- Flyway 允许版本号存在空档，两侧合并不冲突。

alter table security_audit drop constraint if exists security_audit_event_type_check;

alter table security_audit add constraint security_audit_event_type_check check (event_type in (
        'JWT_TOKEN_ISSUED', 'JWT_TOKEN_REFRESHED', 'JWT_TOKEN_REVOKED', 'JWT_TOKEN_VALIDATED', 'JWT_TOKEN_EXPIRED', 'API_KEY_CREATED',
        'API_KEY_USED', 'API_KEY_REVOKED', 'API_KEY_EXPIRED', 'API_KEY_UPDATED', 'API_KEY_ROTATED', 'API_KEY_BATCH_IMPORT',
        'API_KEY_MISSING', 'API_KEY_INVALID', 'API_KEY_VALIDATION_FAILED', 'SECURITY_ALERT', 'SUSPICIOUS_ACTIVITY', 'AUTHENTICATION_FAILED',
        'AUTHORIZATION_FAILED', 'BRUTE_FORCE_ATTEMPT', 'DATA_SANITIZATION', 'RESPONSE_SANITIZATION', 'FULL_CONTENT_ACCESS', 'RECORD_LEVEL_CHANGE',
        'SLA_BOOTSTRAP_ISSUED', 'SLA_BOOTSTRAP_CONSUMED', 'SLA_REFRESH', 'SLA_CREDENTIAL_REVOKED', 'LOGIN_GUARD_CONFIG_CHANGED', 'LOGIN_GUARD_UNLOCKED',
        'SYSTEM_CLEANUP', 'MONITORING_CONFIG_CHANGED', 'SYSTEM_MAINTENANCE', 'SLA_ACCOUNT_CREATED', 'SLA_ACCOUNT_DISABLED', 'SLA_ACCOUNT_ENABLED',
        'ADAPTER_TEST_EXECUTED', 'ACCOUNT_CREATED', 'ACCOUNT_PASSWORD_CHANGED', 'ACCOUNT_DELETED', 'ACCOUNT_STATUS_CHANGED', 'PERMISSION_CHANGED',
        'IP_BLACKLIST_BLOCKED'
));
