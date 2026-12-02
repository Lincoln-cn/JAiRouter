package org.unreal.modelrouter.auth.security.config.properties;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * 安全配置属性类
 * 映射application.yml中的jairouter.security配置
 */
@Component
@Validated
@ConfigurationProperties(prefix = "jairouter.security")
public class SecurityProperties {

    /**
     * 是否启用安全功能
     */
    private boolean enabled = false;

    /**
     * R3-P1：Swagger / OpenAPI 文档是否允许匿名访问（默认 false：需认证）。
     */
    private boolean docsPublic = false;

    /**
     * API Key配置
     */
    @Valid
    @NotNull
    private ApiKeyConfig apiKey = new ApiKeyConfig();

    /**
     * JWT配置
     */
    @Valid
    @NotNull
    private JwtConfig jwt = new JwtConfig();

    /**
     * 数据脱敏配置
     */
    @Valid
    @NotNull
    private SanitizationConfig sanitization = new SanitizationConfig();

    /**
     * 审计配置
     */
    @Valid
    @NotNull
    private AuditConfig audit = new AuditConfig();

    /**
     * 缓存配置
     */
    @Valid
    @NotNull
    private CacheConfig cache = new CacheConfig();

    /**
     * 安全黑名单配置（issue #1342）
     */
    @Valid
    @NotNull
    private BlacklistConfig blacklist = new BlacklistConfig();

    public SecurityProperties() {
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isDocsPublic() {
        return this.docsPublic;
    }

    public void setDocsPublic(final boolean docsPublic) {
        this.docsPublic = docsPublic;
    }

    public @Valid @NotNull ApiKeyConfig getApiKey() {
        return this.apiKey;
    }

    public void setApiKey(@Valid @NotNull final ApiKeyConfig apiKey) {
        this.apiKey = apiKey;
    }

    public @Valid @NotNull JwtConfig getJwt() {
        return this.jwt;
    }

    public void setJwt(@Valid @NotNull final JwtConfig jwt) {
        this.jwt = jwt;
    }

    public @Valid @NotNull SanitizationConfig getSanitization() {
        return this.sanitization;
    }

    public void setSanitization(@Valid @NotNull final SanitizationConfig sanitization) {
        this.sanitization = sanitization;
    }

    public @Valid @NotNull AuditConfig getAudit() {
        return this.audit;
    }

    public void setAudit(@Valid @NotNull final AuditConfig audit) {
        this.audit = audit;
    }

    public @Valid @NotNull CacheConfig getCache() {
        return this.cache;
    }

    public void setCache(@Valid @NotNull final CacheConfig cache) {
        this.cache = cache;
    }

    public @Valid @NotNull BlacklistConfig getBlacklist() {
        return this.blacklist;
    }

    public void setBlacklist(@Valid @NotNull final BlacklistConfig blacklist) {
        this.blacklist = blacklist;
    }

    public String toString() {
        return "SecurityProperties(enabled=" + this.isEnabled() + ", apiKey=" + this.getApiKey() + ", jwt=" + this.getJwt() + ", sanitization=" + this.getSanitization() + ", audit=" + this.getAudit() + ", cache=" + this.getCache() + ", blacklist=" + this.getBlacklist() + ")";
    }

}