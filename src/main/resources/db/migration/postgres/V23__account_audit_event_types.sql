-- V23：账号与权限管理操作的审计事件类型（issue #1370）
--
-- 背景：创建账号、改密、软删除账号、启停账号、修改角色权限此前只有 log.info，
-- 不产生任何审计事件，security_audit 里查不到「谁在什么时候改了谁」；权限提升类
-- 操作没有留痕，事后合规审计无法闭环。
--
-- 本版只扩 security_audit.event_type 的库级取值：新增 ACCOUNT_CREATED /
-- ACCOUNT_PASSWORD_CHANGED / ACCOUNT_DELETED / ACCOUNT_STATUS_CHANGED /
-- PERMISSION_CHANGED（37 → 42 个）。PostgreSQL 的枚举是具名 check
-- （security_audit_event_type_check），先丢弃再重建；不补这一段，写这几类审计会报
-- 违反检查约束，而调用方按「审计失败只 warn」降级 ⇒ 审计轨迹静默缺项。
--
-- 为什么另起一版而不是改 V20：Flyway 对已应用迁移做 checksum 校验，改 V20 文件会让
-- 已部署的库启动时报 Migration checksum mismatch。V20 原样保留（它只保证当时的 37 个取值），
-- 事件类型与 Java 枚举的对齐由本版与 AuditEventTypeMigrationGuardTest 保证。
--
-- SQL 与 h2 侧同一份逻辑（两侧取值清单必须一致，见 MigrationScriptParityTest）。
alter table security_audit drop constraint if exists security_audit_event_type_check;

alter table security_audit add constraint security_audit_event_type_check check (event_type in (
        'JWT_TOKEN_ISSUED', 'JWT_TOKEN_REFRESHED', 'JWT_TOKEN_REVOKED',
        'JWT_TOKEN_VALIDATED', 'JWT_TOKEN_EXPIRED', 'API_KEY_CREATED',
        'API_KEY_USED', 'API_KEY_REVOKED', 'API_KEY_EXPIRED',
        'API_KEY_UPDATED', 'API_KEY_ROTATED', 'API_KEY_BATCH_IMPORT',
        'API_KEY_MISSING', 'API_KEY_INVALID', 'API_KEY_VALIDATION_FAILED',
        'SECURITY_ALERT', 'SUSPICIOUS_ACTIVITY', 'AUTHENTICATION_FAILED',
        'AUTHORIZATION_FAILED', 'BRUTE_FORCE_ATTEMPT', 'DATA_SANITIZATION',
        'RESPONSE_SANITIZATION', 'FULL_CONTENT_ACCESS', 'RECORD_LEVEL_CHANGE',
        'SLA_BOOTSTRAP_ISSUED', 'SLA_BOOTSTRAP_CONSUMED', 'SLA_REFRESH',
        'SLA_CREDENTIAL_REVOKED', 'LOGIN_GUARD_CONFIG_CHANGED', 'LOGIN_GUARD_UNLOCKED',
        'SYSTEM_CLEANUP', 'MONITORING_CONFIG_CHANGED', 'SYSTEM_MAINTENANCE',
        'SLA_ACCOUNT_CREATED', 'SLA_ACCOUNT_DISABLED', 'SLA_ACCOUNT_ENABLED',
        'ADAPTER_TEST_EXECUTED',
        'ACCOUNT_CREATED', 'ACCOUNT_PASSWORD_CHANGED', 'ACCOUNT_DELETED',
        'ACCOUNT_STATUS_CHANGED', 'PERMISSION_CHANGED'
));
