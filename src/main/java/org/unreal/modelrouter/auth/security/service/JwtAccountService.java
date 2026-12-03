package org.unreal.modelrouter.auth.security.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.common.dto.CreateJwtAccountRequest;
import org.unreal.modelrouter.common.dto.JwtAccountDTO;
import org.unreal.modelrouter.common.util.SecurityUtils;
import org.unreal.modelrouter.persistence.jpa.entity.JwtAccountEntity;
import org.unreal.modelrouter.persistence.jpa.repository.JwtAccountRepository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * JWT 账户服务
 * v1.5.2: 使用 JPA 实现，使用 DTO 替代 Map
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JwtAccountService {

    private final JwtAccountRepository jwtAccountRepository;
    private final PasswordEncoder passwordEncoder;
    private final ObjectMapper objectMapper;
    /** issue #1370：账号变更审计。软依赖（可为 null）——审计缺失绝不能让账号服务起不来。 */
    private final SecurityAuditService securityAuditService;

    /**
     * 获取所有账户
     */
    public List<JwtAccountDTO> getAllAccounts() {
        return jwtAccountRepository.findAll()
                .stream()
                // issue #789：软删除的行等于「已不存在」，不能出现在账户列表里
                .filter(account -> !account.isDeletedAccount())
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * 获取单个账户
     */
    public JwtAccountDTO getAccount(final String username) {
        return jwtAccountRepository.findByUsername(username)
                .filter(account -> !account.isDeletedAccount())
                .map(this::convertToDTO)
                .orElseThrow(() -> new RuntimeException("Account not found: " + username));
    }

    /**
     * 创建账户
     */
    @Transactional
    public JwtAccountDTO createAccount(final CreateJwtAccountRequest request) {
        final Optional<JwtAccountEntity> existing = jwtAccountRepository.findByUsername(request.getUsername());
        if (existing.isPresent() && !existing.get().isDeletedAccount()) {
            throw new RuntimeException("Username already exists: " + request.getUsername());
        }

        try {
            // issue #789：同名行若已被软删除，就地复活 —— 直接再 save 会撞 username 唯一键，
            // 而「覆盖密码/角色/启用状态」正是创建方想要的语义。
            final boolean resurrected = existing.isPresent();
            final JwtAccountEntity entity = existing.orElseGet(() -> JwtAccountEntity.builder()
                    .username(request.getUsername())
                    .build());
            entity.setPassword(passwordEncoder.encode(request.getPassword()));
            entity.setRoles(objectMapper.writeValueAsString(request.getRoles()));
            entity.setEnabled(request.getEnabled() != null ? request.getEnabled() : true);
            entity.setDeleted(Boolean.FALSE);

            JwtAccountEntity saved = jwtAccountRepository.save(entity);
            log.info("Created JWT account: {} with enabled={}", request.getUsername(), entity.getEnabled());
            // issue #1370：写入成功后留痕。密码只在「创建」这一层被消费，绝不进事件内容。
            audit(AuditEventType.ACCOUNT_CREATED, "CREATE",
                    "创建 JWT 账号: " + request.getUsername(),
                    Map.of("account", request.getUsername(),
                            "roles", safeRoles(request.getRoles()),
                            "enabled", entity.getEnabled() != null ? entity.getEnabled() : true,
                            "resurrected", resurrected));
            return convertToDTO(saved);
        } catch (JacksonException e) {
            throw new RuntimeException("Failed to serialize roles", e);
        }
    }

    /**
     * 更新账户
     */
    @Transactional
    public JwtAccountDTO updateAccount(final String username, final CreateJwtAccountRequest request) {
        JwtAccountEntity entity = jwtAccountRepository.findByUsername(username)
                .filter(account -> !account.isDeletedAccount())
                .orElseThrow(() -> new RuntimeException("Account not found: " + username));

        boolean passwordChanged = false;
        if (request.getPassword() != null && !request.getPassword().isEmpty()) {
            entity.setPassword(passwordEncoder.encode(request.getPassword()));
            passwordChanged = true;
        }
        boolean rolesChanged = false;
        if (request.getRoles() != null) {
            try {
                entity.setRoles(objectMapper.writeValueAsString(request.getRoles()));
                rolesChanged = true;
            } catch (JacksonException e) {
                throw new RuntimeException("Failed to serialize roles", e);
            }
        }
        // issue #789：PUT 请求体里的 enabled 此前被静默丢弃 —— 控制台「取消启用」后 save 成功，
        // 但库里 enabled 没变，运行时不生效（#776/#778 抓的是同族的「写入成功但运行时不生效」）。
        Boolean enabledChange = null;
        if (request.getEnabled() != null) {
            entity.setEnabled(request.getEnabled());
            enabledChange = request.getEnabled();
        }

        JwtAccountEntity saved = jwtAccountRepository.save(entity);
        log.info("Updated JWT account: {}", username);
        // issue #1370：写入成功后按实际发生的变更留痕（一次 PUT 可能同时改多类）。
        // 密码类只记「已变更」，明文与哈希都绝不进 security_audit。
        if (passwordChanged) {
            audit(AuditEventType.ACCOUNT_PASSWORD_CHANGED, "PASSWORD_CHANGE",
                    "JWT 账号密码已变更: " + username + "（不记录密码内容）",
                    Map.of("account", username, "passwordChanged", true));
        }
        if (rolesChanged) {
            audit(AuditEventType.PERMISSION_CHANGED, "PERMISSION_CHANGE",
                    "JWT 账号角色变更: " + username,
                    Map.of("account", username, "roles", safeRoles(request.getRoles())));
        }
        if (enabledChange != null) {
            audit(AuditEventType.ACCOUNT_STATUS_CHANGED, "STATUS_CHANGE",
                    "JWT 账号启用状态变更: " + username + " -> " + enabledChange,
                    Map.of("account", username, "enabled", enabledChange));
        }
        return convertToDTO(saved);
    }

    /**
     * 删除账户
     */
    @Transactional
    public void deleteAccount(final String username) {
        jwtAccountRepository.findByUsername(username)
                .filter(account -> !account.isDeletedAccount())
                .ifPresentOrElse(entity -> {
                    // issue #789：软删除。物理删除会让 YAML 静态账户（默认 admin）在登录时重新
                    // 走 YAML 分支，等于「控制台删了还能登录」；保留行才能让删除持续生效。
                    entity.setDeleted(Boolean.TRUE);
                    jwtAccountRepository.save(entity);
                    log.info("Deleted JWT account (soft delete): {}", username);
                    // issue #1370：软删除同样是高危变更，必须留痕
                    audit(AuditEventType.ACCOUNT_DELETED, "DELETE",
                            "JWT 账号被软删除: " + username,
                            Map.of("account", username, "softDelete", true));
                }, () -> log.info("JWT account not found or already deleted: {}", username));
    }

    /**
     * 验证密码
     */
    public boolean verifyPassword(final String username, final String password) {
        return jwtAccountRepository.findByUsername(username)
                .filter(account -> !account.isDeletedAccount())
                .map(entity -> passwordEncoder.matches(password, entity.getPassword()))
                .orElse(false);
    }

    /**
     * 切换账户状态
     */
    @Transactional
    public JwtAccountDTO toggleAccountStatus(final String username, final boolean enabled) {
        JwtAccountEntity entity = jwtAccountRepository.findByUsername(username)
                .filter(account -> !account.isDeletedAccount())
                .orElseThrow(() -> new RuntimeException("Account not found: " + username));
        entity.setEnabled(enabled);
        JwtAccountEntity saved = jwtAccountRepository.save(entity);
        log.info("Toggled JWT account status: {} -> {}", username, enabled);
        // issue #1370：停用/启用账号是安全敏感操作（停用即踢出），必须留痕
        audit(AuditEventType.ACCOUNT_STATUS_CHANGED, "STATUS_CHANGE",
                "JWT 账号启用状态变更: " + username + " -> " + enabled,
                Map.of("account", username, "enabled", enabled));
        return convertToDTO(saved);
    }

    /**
     * 写入安全审计事件（issue #1370）。
     *
     * <p>降级口径与既有 config 审计一致：审计只告警、**绝不影响主流程** ——
     * {@code recordEvent} 的异步落库失败走 {@code log.warn}，事件构造期异常同样只 warn。
     * 事件内容只记「谁对哪个账号做了什么」，密码类操作一律只记「已变更」：
     * 明文与哈希都不得进入 {@code security_audit}。
     */
    private void audit(final AuditEventType eventType, final String action,
                       final String details, final Map<String, Object> data) {
        if (securityAuditService == null) {
            return;
        }
        try {
            final SecurityAuditEvent event = SecurityAuditEvent.builder()
                    .eventType(eventType.name())
                    .userId(resolveOperator())
                    .resource("jwt_accounts")
                    .action(action)
                    .success(true)
                    .details(details)
                    .additionalData(data)
                    .build();
            securityAuditService.recordEvent(event)
                    .subscribe(null, err -> log.warn("账号审计写入失败: {}", err.getMessage()));
        } catch (RuntimeException e) {
            log.warn("账号审计事件构造失败: {}", e.getMessage());
        }
    }

    /**
     * 操作者：与配置审计同口径从 SecurityContext 取；取不到（CLI/内部调用）回退 "system"。
     */
    private String resolveOperator() {
        try {
            return SecurityUtils.getCurrentUserId();
        } catch (RuntimeException e) {
            return "system";
        }
    }

    /** 角色列表空安全包装（{@link Map#of} 不接受 null 值）。 */
    private static List<String> safeRoles(final List<String> roles) {
        return roles == null ? List.of() : roles;
    }

    private JwtAccountDTO convertToDTO(final JwtAccountEntity entity) {
        List<String> roles = List.of();
        try {
            if (entity.getRoles() != null) {
                roles = objectMapper.readValue(entity.getRoles(), List.class);
            }
        } catch (JacksonException e) {
            log.warn("Failed to parse roles for user: {}", entity.getUsername());
        }

        return JwtAccountDTO.builder()
                .id(entity.getId())
                .username(entity.getUsername())
                .roles(roles)
                .enabled(entity.getEnabled() != null ? entity.getEnabled() : true)
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
