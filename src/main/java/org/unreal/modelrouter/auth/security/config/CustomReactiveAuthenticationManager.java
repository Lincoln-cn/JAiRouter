package org.unreal.modelrouter.auth.security.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.SecurityAuthenticationException;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import org.unreal.modelrouter.auth.security.service.ActiveUserTracker;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import reactor.core.publisher.Mono;

/**
 * 自定义响应式认证管理器
 * 处理API Key和JWT令牌认证
 *
 * <p>issue #1404：认证成功出口统一调用 {@link ActiveUserTracker#touch(String)} 记录活跃主体。
 * 挂在这里（而不是各自的校验器里）是因为本类是 API Key 与 JWT 两条认证路径的**唯一汇聚点**
 * （multipart 分支也经 {@code authenticate}），一处即可覆盖两类主体。</p>
 */
@Slf4j
@RequiredArgsConstructor
public class CustomReactiveAuthenticationManager implements ReactiveAuthenticationManager {
    
    private final ApiKeyService apiKeyService;
    private final JwtTokenValidator jwtTokenValidator;
    private final SecurityProperties securityProperties;
    /** issue #1404：活跃主体追踪器，认证成功后 {@code touch} 一次 */
    private final ActiveUserTracker activeUserTracker;

    @Override
    public Mono<Authentication> authenticate(final Authentication authentication) throws AuthenticationException {
        return doAuthenticate(authentication).doOnNext(this::recordActiveUser);
    }

    /**
     * 记录一次成功认证的主体（issue #1404）。
     *
     * <p>挂在 {@code doOnNext} 上意味着**只有认证成功**才计入：失败路径是
     * {@code Mono.error}，{@code doOnNext} 不触发。</p>
     */
    private void recordActiveUser(final Authentication authenticated) {
        if (authenticated != null) {
            activeUserTracker.touch(authenticated.getName());
        }
    }

    private Mono<Authentication> doAuthenticate(final Authentication authentication) throws AuthenticationException {
        log.debug("开始认证，认证类型: {}", authentication.getClass().getSimpleName());
        
        // 如果是API Key认证
        if (authentication instanceof ApiKeyAuthentication) {
            return authenticateApiKey((ApiKeyAuthentication) authentication);
        } 
        // 如果是JWT认证
        else if (authentication instanceof JwtAuthentication) {
            return authenticateJwt((JwtAuthentication) authentication);
        }
        
        // 如果都不是，返回认证失败
        log.warn("不支持的认证类型: {}", authentication.getClass().getSimpleName());
        return Mono.error(new SecurityAuthenticationException(
                ErrorCode.UNSUPPORTED_AUTH_TYPE.code(), 
                "不支持的认证类型: " + authentication.getClass().getSimpleName()
        ));
    }
    
    /**
     * 认证API Key
     */
    private Mono<Authentication> authenticateApiKey(final ApiKeyAuthentication authentication) {
        // 检查API Key功能是否启用
        if (!securityProperties.getApiKey().isEnabled()) {
            log.debug("API Key认证未启用");
            return Mono.error(new SecurityAuthenticationException(
                    ErrorCode.API_KEY_DISABLED.code(), 
                    "API Key认证功能未启用"
            ));
        }
        
        String apiKey = (String) authentication.getCredentials();
        
        if (apiKey == null || apiKey.trim().isEmpty()) {
            log.debug("API Key为空");
            return Mono.error(new SecurityAuthenticationException(
                    ErrorCode.EMPTY_API_KEY.code(), 
                    "API Key不能为空"
            ));
        }

        // #693：此前调用单参重载，客户端 IP 恒为 null，配置了 IP 白名单的 Key 一律被判 401。
        return apiKeyService.validateApiKey(apiKey, authentication.getEndpoint(), authentication.getClientIp())
                .doOnNext(apiKeyInfo -> log.debug("API Key认证成功: {}", apiKeyInfo.getKeyId()))
                .map(apiKeyInfo -> {
                    // 创建已认证的Authentication对象
                    ApiKeyAuthentication authenticated = new ApiKeyAuthentication(
                            apiKeyInfo.getKeyId(),
                            apiKey,
                            apiKeyInfo.getPermissions()
                    );
                    authenticated.setAuthenticated(true);
                    authenticated.setDetails(apiKeyInfo);
                    return (Authentication) authenticated;
                })
                .doOnError(error -> log.debug("API Key认证失败: {}", error.getMessage()))
                .onErrorMap(throwable -> {
                    if (throwable instanceof org.unreal.modelrouter.common.exception.AuthenticationException) {
                        return throwable;
                    }
                    return new org.unreal.modelrouter.common.exception.AuthenticationException(
                            "API Key认证失败: " + throwable.getMessage(),
                            ErrorCode.API_KEY_AUTH_FAILED.code()
                    );
                });
    }
    
    /**
     * 认证JWT令牌
     */
    private Mono<Authentication> authenticateJwt(final JwtAuthentication authentication) {
        // 检查JWT功能是否启用
        if (!securityProperties.getJwt().isEnabled()) {
            log.debug("JWT认证未启用");
            return Mono.error(new SecurityAuthenticationException(
                    ErrorCode.JWT_DISABLED.code(), 
                    "JWT认证功能未启用"
            ));
        }
        
        String token = (String) authentication.getCredentials();
        
        if (token == null || token.trim().isEmpty()) {
            log.debug("JWT令牌为空");
            return Mono.error(new SecurityAuthenticationException(
                    ErrorCode.EMPTY_JWT_TOKEN.code(), 
                    "JWT令牌不能为空"
            ));
        }
        
        return jwtTokenValidator.validateToken(token)
                .doOnNext(validatedAuth -> log.debug("JWT令牌认证成功: {}", validatedAuth.getName()))
                .doOnError(error -> log.debug("JWT令牌认证失败: {}", error.getMessage()))
                .onErrorMap(throwable -> {
                    if (throwable instanceof org.unreal.modelrouter.common.exception.AuthenticationException) {
                        return throwable;
                    }
                    
                    // 检查是否是JWT过期相关的错误
                    String message = throwable.getMessage();
                    if (message != null && message.contains("expired")) {
                        return new org.unreal.modelrouter.common.exception.AuthenticationException(
                                "JWT令牌已过期，请重新获取",
                                ErrorCode.EXPIRED_JWT_TOKEN.code()
                        );
                    }
                    
                    return new org.unreal.modelrouter.common.exception.AuthenticationException(
                            "JWT令牌认证失败: " + throwable.getMessage(),
                            ErrorCode.JWT_AUTH_FAILED.code()
                    );
                });
    }
}