package org.unreal.modelrouter.auth.security.model;

import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.unreal.modelrouter.common.constants.ServiceTypeConstants;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * API Key认证对象
 * 实现Spring Security的Authentication接口
 */
@Getter
@Setter
public final class ApiKeyAuthentication implements Authentication {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthentication.class);
    
    private final String principal;
    private final String credentials;
    private final Collection<? extends GrantedAuthority> authorities;
    private boolean authenticated = false;
    private Object details;

    /**
     * 发起本次请求的客户端 IP（#693）。
     *
     * <p>由 {@link org.unreal.modelrouter.auth.filter.DefaultAuthenticationConverter} 从请求上下文解析后填入，
     * 供认证链执行 IP 白名单判定与审计；不经过请求上下文直接构造（如单测）时为 {@code null}。</p>
     */
    private String clientIp;

    /** 本次请求的路径，仅用于审计事件（#693）。 */
    private String endpoint;
    
    /**
     * 构造函数 - 用于未认证的请求
     */
    public ApiKeyAuthentication(final String apiKey) {
        this.principal = null;
        this.credentials = apiKey;
        this.authorities = List.of();
    }
    
    /**
     * 构造函数 - 携带请求上下文（#693）。
     *
     * <p>认证链需要客户端 IP 才能执行 IP 白名单判定；此前单参构造只带 Key 值，白名单恒收到 null。</p>
     *
     * @param apiKey   未认证的 API Key 原值
     * @param clientIp 客户端 IP
     * @param endpoint 请求路径
     */
    public ApiKeyAuthentication(final String apiKey, final String clientIp, final String endpoint) {
        this(apiKey);
        this.clientIp = clientIp;
        this.endpoint = endpoint;
    }

    /**
     * 构造函数 - 用于已认证的请求
     *
     * <p>#1454：permissions 来自 API Key 记录，必须只认合法服务类型。此前直接把每个值
     * 拼成 {@code ROLE_<大写>}，库里出现 {@code ADMIN} 就会得到 {@code ROLE_ADMIN}、
     * 直接获得管理面权限；这里按 {@link ServiceTypeConstants} 的白名单过滤并写 warn。</p>
     */
    public ApiKeyAuthentication(final String keyId, final String apiKey, final List<String> permissions) {
        this.principal = keyId;
        this.credentials = apiKey;
        this.authorities = toServiceAuthorities(permissions);
    }

    /**
     * 把 permissions 转成服务类型 authorities（{@code ROLE_CHAT} 等）。
     */
    private static List<GrantedAuthority> toServiceAuthorities(final List<String> permissions) {
        if (permissions == null || permissions.isEmpty()) {
            return List.of();
        }
        final Set<String> serviceTypes = new LinkedHashSet<>();
        for (String permission : permissions) {
            if (permission == null || permission.isBlank()) {
                continue;
            }
            // #1454：库中权限值不再任意映射成 ROLE_<值>，只接受合法服务类型与 admin。
            // admin 是既有受支持口径（ServiceRequestHandler#hasServicePermission 认 ROLE_ADMIN）。
            if ("admin".equalsIgnoreCase(permission.trim())) {
                serviceTypes.add("admin");
                continue;
            }
            if (!ServiceTypeConstants.isValidServiceType(permission)) {
                log.warn("API Key 权限值既不是服务类型也不是 admin，已忽略: {}", permission);
                continue;
            }
            serviceTypes.add(ServiceTypeConstants.toServiceType(permission).getValue());
        }
        return serviceTypes.stream()
                .map(serviceType -> new SimpleGrantedAuthority("ROLE_" + serviceType.toUpperCase(Locale.ROOT)))
                .collect(Collectors.toList());
    }
    
    @Override
    public String getName() {
        return principal != null ? principal : "anonymous";
    }
    
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities;
    }
    
    @Override
    public Object getCredentials() {
        return credentials;
    }
    
    @Override
    public Object getDetails() {
        return details;
    }
    
    @Override
    public Object getPrincipal() {
        return principal;
    }
    
    @Override
    public boolean isAuthenticated() {
        return authenticated;
    }
    
    @Override
    public void setAuthenticated(final boolean isAuthenticated) throws IllegalArgumentException {
        this.authenticated = isAuthenticated;
    }
    
    @Override
    public String toString() {
        return "ApiKeyAuthentication{" 
        + "principal='" + principal + '\''
        + ", authenticated=" + authenticated
                + ", authorities=" + authorities
                + '}';
    }
}