package org.unreal.modelrouter.common.dto;

/**
 * 审计事件类型枚举
 */
public enum AuditEventType {
    // JWT令牌相关事件
    JWT_TOKEN_ISSUED,       // JWT令牌颁发
    JWT_TOKEN_REFRESHED,    // JWT令牌刷新
    JWT_TOKEN_REVOKED,      // JWT令牌撤销
    JWT_TOKEN_VALIDATED,    // JWT令牌验证
    JWT_TOKEN_EXPIRED,      // JWT令牌过期
    
    // API Key相关事件
    API_KEY_CREATED,        // API Key创建
    API_KEY_USED,           // API Key使用
    API_KEY_REVOKED,        // API Key撤销
    API_KEY_EXPIRED,        // API Key过期
    API_KEY_UPDATED,        // API Key更新
    API_KEY_ROTATED,        // API Key轮换
    API_KEY_BATCH_IMPORT,   // API Key批量导入

    // API Key校验失败细分（由 ApiKeyService.validateApiKey 判定）
    API_KEY_MISSING,           // 请求未携带 API Key
    API_KEY_INVALID,           // API Key 无效
    API_KEY_VALIDATION_FAILED, // API Key 校验失败（其他原因）

    // 安全事件
    SECURITY_ALERT,         // 安全告警
    SUSPICIOUS_ACTIVITY,    // 可疑活动
    AUTHENTICATION_FAILED,  // 认证失败
    AUTHORIZATION_FAILED,   // 授权失败
    BRUTE_FORCE_ATTEMPT,    // 暴力破解尝试
    DATA_SANITIZATION,      // 数据脱敏处理
    RESPONSE_SANITIZATION,  // 响应体脱敏
    FULL_CONTENT_ACCESS,    // 解密查看FULL级别调用记录

    // 调用历史配置
    RECORD_LEVEL_CHANGE,    // 记录级别变更

    // 适配器测试（issue #1308）：运维测试工具的出站探测必须留痕（目标地址/私网标记/结果）
    ADAPTER_TEST_EXECUTED,  // 适配器连通性测试执行
    IP_BLACKLIST_BLOCKED,   // 来源 IP 命中安全黑名单，请求被拒绝（#1396）

    // SLA 接入（issue #1174）：一次性令牌的签发/消费、刷新、吊销
    SLA_BOOTSTRAP_ISSUED,   // 签发 SLA 一次性接入令牌
    SLA_BOOTSTRAP_CONSUMED, // SLA 一次性接入令牌被消费（换取长期凭据）
    SLA_REFRESH,            // SLA 用刷新凭据换新访问令牌
    SLA_CREDENTIAL_REVOKED, // SLA 凭据被吊销
    SLA_ACCOUNT_CREATED,    // SLA 账号被创建（issue #1220）
    SLA_ACCOUNT_DISABLED,   // SLA 账号被禁用（连带吊销凭据与停用主体）
    SLA_ACCOUNT_ENABLED,    // SLA 账号被重新启用（不自动恢复主体）

    // 登录保护（issue #1176）：锁定阈值变更与手动解锁
    LOGIN_GUARD_CONFIG_CHANGED, // 登录保护阈值变更
    LOGIN_GUARD_UNLOCKED,       // 登录锁定被手动解除

    // 账号与权限管理（issue #1370）：JWT 账号与 RBAC 权限变更必须留痕
    // 与 SLA_ACCOUNT_* 分开命名：那组是 SLA 服务账号（sla_service_accounts 表），
    // 这组是控制台 JWT 账号（jwt_accounts 表），两者不是同一实体，不能共用事件名。
    ACCOUNT_CREATED,            // 创建 JWT 账号（含复活同名软删除行）
    ACCOUNT_PASSWORD_CHANGED,   // JWT 账号密码已变更（绝不记录明文或哈希）
    ACCOUNT_DELETED,            // JWT 账号被软删除
    ACCOUNT_STATUS_CHANGED,     // JWT 账号启用/停用状态变更
    PERMISSION_CHANGED,         // 角色权限码集合变更（RBAC 权限提升类操作）

    // 系统事件
    SYSTEM_CLEANUP,         // 系统清理
    MONITORING_CONFIG_CHANGED, // 监控配置变更（含应急操作，含强制降级/熔断开合/清缓存）
    // 自定义告警规则管理（v3.13 A1，issue #2163）：规则 CRUD 与启停
    ALERT_RULE_CREATED,       // 告警规则创建
    ALERT_RULE_UPDATED,       // 告警规则更新
    ALERT_RULE_DELETED,       // 告警规则删除
    ALERT_RULE_STATUS_CHANGED, // 告警规则启停状态变更
    SYSTEM_MAINTENANCE      // 系统维护
}