package org.unreal.modelrouter.persistence.jpa;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.unreal.modelrouter.auth.security.config.properties.JwtAccountProperties;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.persistence.jpa.entity.JwtAccountEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.JwtAccountRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import tools.jackson.databind.ObjectMapper;

/**
 * #1943：多副本同时首次启动时，JWT 账户初始化不能把「另一副本已创建同名账户」
 * 当成初始化失败（ERROR + 丢弃本副本剩下的账户），也不能吞掉真正的写入失败。
 */
@DisplayName("#1943 JWT 账户首次初始化的并发冲突处理")
class JpaDatabaseInitializerJwtAccountBootstrapTest {

    private JwtAccountRepository jwtAccountRepository;
    private JpaDatabaseInitializer initializer;
    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    @BeforeEach
    void setUp() {
        jwtAccountRepository = mock(JwtAccountRepository.class);
        final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        when(passwordEncoder.encode(anyString())).thenReturn("encoded");

        final SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.getJwt().setAccounts(List.of(account("admin", "ADMIN"), account("user", "USER")));

        initializer = new JpaDatabaseInitializer(
                mock(ConfigRepository.class),
                mock(ServiceConfigRepository.class),
                mock(ServiceInstanceRepository.class),
                jwtAccountRepository,
                new ModelRouterProperties(),
                mock(ConfigConverterHelper.class),
                mock(ApiKeyService.class),
                securityProperties,
                passwordEncoder,
                new ObjectMapper(),
                mock(Environment.class));

        logger = (Logger) LoggerFactory.getLogger(JpaDatabaseInitializer.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @Test
    @DisplayName("1943-001 同名账户被另一副本并发创建时按已存在跳过，继续初始化其余账户且不记 ERROR")
    void concurrentDuplicateIsSkippedAndOtherAccountsAreStillInitialized() {
        when(jwtAccountRepository.count()).thenReturn(0L);
        // 第一次 exists 检查时两边都还没有；save 撞唯一键后重查，另一副本已提交。
        when(jwtAccountRepository.existsByUsername("admin")).thenReturn(false, true);
        when(jwtAccountRepository.existsByUsername("user")).thenReturn(false);
        when(jwtAccountRepository.save(any(JwtAccountEntity.class))).thenAnswer(invocation -> {
            final JwtAccountEntity entity = invocation.getArgument(0);
            if ("admin".equals(entity.getUsername())) {
                throw new DataIntegrityViolationException(
                        "duplicate key value violates unique constraint \"jwt_accounts_username_key\"");
            }
            return entity;
        });

        try {
            invokeInitializeJwtAccounts();
            verify(jwtAccountRepository, times(2)).save(any(JwtAccountEntity.class));
            assertFalse(appender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR),
                    "并发创建同名账户不应记录 ERROR：" + appender.list);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @DisplayName("1943-002 写入失败且重查确认账户仍不存在时，保留原有 ERROR 诊断")
    void nonConcurrentIntegrityFailureStillLogsError() {
        when(jwtAccountRepository.count()).thenReturn(0L);
        when(jwtAccountRepository.existsByUsername("admin")).thenReturn(false);
        when(jwtAccountRepository.save(any(JwtAccountEntity.class)))
                .thenThrow(new DataIntegrityViolationException("value too long for column"));

        try {
            invokeInitializeJwtAccounts();
            assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR
                            && event.getFormattedMessage().contains("Failed to initialize JWT accounts")),
                    "真实写入失败仍应记录 ERROR：" + appender.list);
            verify(jwtAccountRepository, times(1)).save(any(JwtAccountEntity.class));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private void invokeInitializeJwtAccounts() {
        try {
            final Method method = JpaDatabaseInitializer.class.getDeclaredMethod("initializeJwtAccounts");
            method.setAccessible(true);
            method.invoke(initializer);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("调用 initializeJwtAccounts 失败", e);
        }
    }

    private static JwtAccountProperties account(final String username, final String role) {
        final JwtAccountProperties account = new JwtAccountProperties();
        account.setUsername(username);
        account.setPassword("{noop}password");
        account.setRoles(List.of(role));
        return account;
    }
}
