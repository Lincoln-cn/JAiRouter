package org.unreal.modelrouter.persistence.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.unreal.modelrouter.auth.security.config.properties.JwtAccountProperties;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.persistence.jpa.repository.ConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.JwtAccountRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import tools.jackson.databind.ObjectMapper;

/**
 * #1888：首次初始化管理员口令的「是否已由外部设置」判定必须与启动门闩同口径
 * （经 Spring Environment 解析环境变量 / 系统属性 / 命令行参数），不能只看 System.getenv。
 */
@DisplayName("#1888 首次初始化管理员口令公告的来源判定")
class JpaDatabaseInitializerBootstrapPasswordSourceTest {

    @Test
    @DisplayName("1888-001 经系统属性（如 -DINITIAL_ADMIN_PASSWORD）设置时视为已设置，不再明文公告")
    void propertySourceIsTreatedAsExplicitlyConfigured() {
        final MockEnvironment environment = new MockEnvironment()
                .withProperty("INITIAL_ADMIN_PASSWORD", "StrongPassword#2026");
        final JpaDatabaseInitializer initializer = newInitializer(environment);

        final Optional<String> announced = initializer.resolveBootstrapPasswordToAnnounce(
                adminAccount("{noop}StrongPassword#2026"));

        assertTrue(announced.isEmpty(),
                "-D 传入的口令已被启动门闩接受，就不应再当作未设置而明文打印");
    }

    @Test
    @DisplayName("1888-002 未设置 INITIAL_ADMIN_PASSWORD 时仍按既有行为公告一次明文")
    void missingPropertyStillAnnouncesPlaintext() {
        final JpaDatabaseInitializer initializer = newInitializer(new MockEnvironment());

        final Optional<String> announced = initializer.resolveBootstrapPasswordToAnnounce(
                adminAccount("{noop}ChangeMeOnFirstStartup123456"));

        assertEquals(Optional.of("ChangeMeOnFirstStartup123456"), announced);
    }

    @Test
    @DisplayName("1888-003 非 ADMIN 账号不公告")
    void nonAdminAccountIsNotAnnounced() {
        final JpaDatabaseInitializer initializer = newInitializer(new MockEnvironment());
        final JwtAccountProperties account = adminAccount("{noop}secret");
        account.setRoles(List.of("USER"));

        assertTrue(initializer.resolveBootstrapPasswordToAnnounce(account).isEmpty());
    }

    private static JwtAccountProperties adminAccount(final String password) {
        final JwtAccountProperties account = new JwtAccountProperties();
        account.setUsername("admin");
        account.setPassword(password);
        account.setRoles(List.of("ADMIN"));
        return account;
    }

    private static JpaDatabaseInitializer newInitializer(final Environment environment) {
        return new JpaDatabaseInitializer(
                mock(ConfigRepository.class),
                mock(ServiceConfigRepository.class),
                mock(ServiceInstanceRepository.class),
                mock(JwtAccountRepository.class),
                new ModelRouterProperties(),
                mock(ConfigConverterHelper.class),
                mock(ApiKeyService.class),
                new SecurityProperties(),
                mock(PasswordEncoder.class),
                new ObjectMapper(),
                environment);
    }
}
