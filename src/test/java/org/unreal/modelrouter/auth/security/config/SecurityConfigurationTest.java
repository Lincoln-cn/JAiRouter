package org.unreal.modelrouter.auth.security.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.service.ActiveUserTracker;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.auth.security.service.SecurityBlacklistService;
import org.springframework.test.context.TestPropertySource;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.permission.PermissionAuthorizationManager;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.when;

/**
 * SecurityConfiguration 测试类
 */
@ExtendWith(MockitoExtension.class)
@TestPropertySource(properties = {
        "jairouter.security.enabled=true"
})
class SecurityConfigurationTest {

    @Mock
    private SecurityProperties securityProperties;

    @Mock
    private ApiKeyService apiKeyService;

    @Mock
    private JwtTokenValidator jwtTokenValidator;

    @Mock
    private PermissionAuthorizationManager permissionAuthorizationManager;

    @Mock
    private ApplicationContext applicationContext;

    @Mock
    private SecurityBlacklistService securityBlacklistService;

    @Mock
    private SecurityAuditService securityAuditService;

    @Test
    void testReactiveAuthenticationManagerCreation() {
        // Given
        SecurityConfiguration securityConfiguration = new SecurityConfiguration(
                securityProperties, apiKeyService, permissionAuthorizationManager, applicationContext
        );
        securityConfiguration.setJwtTokenValidator(jwtTokenValidator);

        // When
        ReactiveAuthenticationManager authManager = securityConfiguration.reactiveAuthenticationManager(new ActiveUserTracker());

        // Then
        assertNotNull(authManager);
        assertInstanceOf(CustomReactiveAuthenticationManager.class, authManager);
    }

    @Test
    void testSecurityWebFilterChainCreation() {
        // Given
        SecurityConfiguration securityConfiguration = new SecurityConfiguration(
                securityProperties, apiKeyService, permissionAuthorizationManager, applicationContext
        );
        securityConfiguration.setJwtTokenValidator(jwtTokenValidator);
        
        ReactiveAuthenticationManager authManager = securityConfiguration.reactiveAuthenticationManager(new ActiveUserTracker());
        ServerHttpSecurity http = ServerHttpSecurity.http();
        ServerAuthenticationConverter authConverter = securityConfiguration.serverAuthenticationConverter();

        // When
        SecurityWebFilterChain filterChain = securityConfiguration.securityWebFilterChain(
                http, authManager, authConverter, securityBlacklistService, securityAuditService
        );

        // Then
        assertNotNull(filterChain);
    }

    @Test
    void testSecurityPropertiesInjection() {
        // Given
        SecurityConfiguration securityConfiguration = new SecurityConfiguration(
                securityProperties, apiKeyService, permissionAuthorizationManager, applicationContext
        );
        securityConfiguration.setJwtTokenValidator(jwtTokenValidator);

        // When & Then
        assertNotNull(securityConfiguration);
    }
}
