-- V33：自定义告警规则（v3.13 主题 A1，issue #2163）
--
-- 语义与 h2/V33__alert_rules.sql 一致：
--   alert_rule          规则定义（CRUD 主表）
--   alert_rule_state    运行态（每个规则一行，rule_id 即 alert_rule.id，不建外键）
--   alert_rule_history  触发/恢复历史（规则删除后保留，rule_id 不建外键）
--
-- 与设计文档的一处偏差：历史表「值」列命名为 metric_value 而不是 value —
-- H2 2.x 把 VALUE 列为保留字（PostgreSQL 模式与 MySQL 模式均报语法错误），
-- 为保持 H2/PostgreSQL 同构 DDL 与 JPA 映射，两库统一用 metric_value。
--
-- 不建外键，沿用既有风格。security_audit.event_type 扩 4 个告警规则管理事件（43 → 47），
-- 手法与 V25 相同（H2 重设 enum 类型，PostgreSQL 重建 check 约束）。

CREATE TABLE IF NOT EXISTS alert_rule (
    id               BIGSERIAL PRIMARY KEY,
    name             VARCHAR(128)    NOT NULL,
    description      VARCHAR(512),
    metric           VARCHAR(32)     NOT NULL,
    operator         VARCHAR(8)      NOT NULL,
    threshold        NUMERIC(18, 8)  NOT NULL,
    window_seconds   INTEGER         NOT NULL DEFAULT 300,
    for_seconds      INTEGER         NOT NULL DEFAULT 0,
    severity         VARCHAR(16)     NOT NULL,
    enabled          BOOLEAN         NOT NULL DEFAULT FALSE,
    scope_type       VARCHAR(16)     NOT NULL,
    scope_value      VARCHAR(128),
    cooldown_seconds INTEGER         NOT NULL DEFAULT 0,
    currency         VARCHAR(8),
    created_by       VARCHAR(64)     NOT NULL,
    updated_by       VARCHAR(64)     NOT NULL,
    created_at       TIMESTAMP       NOT NULL,
    updated_at       TIMESTAMP       NOT NULL,
    version          BIGINT          NOT NULL DEFAULT 0,
    CONSTRAINT uk_alert_rule_name UNIQUE (name)
);

CREATE TABLE IF NOT EXISTS alert_rule_state (
    rule_id            BIGINT PRIMARY KEY,
    state              VARCHAR(16)     NOT NULL,
    pending_since      TIMESTAMP,
    firing_since       TIMESTAMP,
    last_evaluated_at  TIMESTAMP,
    last_value         NUMERIC(18, 8),
    firing_value       NUMERIC(18, 8),
    last_notified_at   TIMESTAMP,
    last_sample_count  BIGINT,
    version            BIGINT          NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS alert_rule_history (
    id              BIGSERIAL PRIMARY KEY,
    rule_id         BIGINT          NOT NULL,
    rule_name       VARCHAR(128)    NOT NULL,
    severity        VARCHAR(16)     NOT NULL,
    metric          VARCHAR(32)     NOT NULL,
    operator        VARCHAR(8)      NOT NULL,
    threshold       NUMERIC(18, 8)  NOT NULL,
    metric_value    NUMERIC(18, 8)  NOT NULL,
    window_seconds  INTEGER         NOT NULL,
    for_seconds     INTEGER         NOT NULL,
    scope_type      VARCHAR(16)     NOT NULL,
    scope_value     VARCHAR(128),
    currency        VARCHAR(8),
    window_start    TIMESTAMP       NOT NULL,
    window_end      TIMESTAMP       NOT NULL,
    occurred_at     TIMESTAMP       NOT NULL,
    event_type      VARCHAR(16)     NOT NULL,
    reason          VARCHAR(32)
);

CREATE INDEX IF NOT EXISTS idx_alert_rule_history_rule_time
    ON alert_rule_history (rule_id, occurred_at);

CREATE INDEX IF NOT EXISTS idx_alert_rule_history_occurred
    ON alert_rule_history (occurred_at);

-- ⚠️ alert_rule_history 是本次新建表，索引在这里即时创建不会等大表回填；
-- Flyway 事务内不能写 CONCURRENTLY，存量部署仍可按 V27/V32 的约定先在维护窗口手工预建：
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_alert_rule_history_rule_time
--       ON alert_rule_history (rule_id, occurred_at);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_alert_rule_history_occurred
--       ON alert_rule_history (occurred_at);

alter table security_audit drop constraint if exists security_audit_event_type_check;

alter table security_audit add constraint security_audit_event_type_check check (event_type in (
        'JWT_TOKEN_ISSUED', 'JWT_TOKEN_REFRESHED', 'JWT_TOKEN_REVOKED', 'JWT_TOKEN_VALIDATED', 'JWT_TOKEN_EXPIRED', 'API_KEY_CREATED',
        'API_KEY_USED', 'API_KEY_REVOKED', 'API_KEY_EXPIRED', 'API_KEY_UPDATED', 'API_KEY_ROTATED', 'API_KEY_BATCH_IMPORT',
        'API_KEY_MISSING', 'API_KEY_INVALID', 'API_KEY_VALIDATION_FAILED', 'SECURITY_ALERT', 'SUSPICIOUS_ACTIVITY', 'AUTHENTICATION_FAILED',
        'AUTHORIZATION_FAILED', 'BRUTE_FORCE_ATTEMPT', 'DATA_SANITIZATION', 'RESPONSE_SANITIZATION', 'FULL_CONTENT_ACCESS', 'RECORD_LEVEL_CHANGE',
        'SLA_BOOTSTRAP_ISSUED', 'SLA_BOOTSTRAP_CONSUMED', 'SLA_REFRESH', 'SLA_CREDENTIAL_REVOKED', 'LOGIN_GUARD_CONFIG_CHANGED', 'LOGIN_GUARD_UNLOCKED',
        'SYSTEM_CLEANUP', 'MONITORING_CONFIG_CHANGED', 'SYSTEM_MAINTENANCE', 'SLA_ACCOUNT_CREATED', 'SLA_ACCOUNT_DISABLED', 'SLA_ACCOUNT_ENABLED',
        'ADAPTER_TEST_EXECUTED', 'ACCOUNT_CREATED', 'ACCOUNT_PASSWORD_CHANGED', 'ACCOUNT_DELETED', 'ACCOUNT_STATUS_CHANGED', 'PERMISSION_CHANGED',
        'IP_BLACKLIST_BLOCKED',
        'ALERT_RULE_CREATED', 'ALERT_RULE_UPDATED', 'ALERT_RULE_DELETED', 'ALERT_RULE_STATUS_CHANGED'
)) NOT VALID;

alter table security_audit validate constraint security_audit_event_type_check;
