package org.unreal.modelrouter.auth.security.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.unreal.modelrouter.auth.security.service.JwtPersistenceService;
import org.unreal.modelrouter.auth.security.service.impl.CompositeJwtPersistenceServiceImpl;
import org.unreal.modelrouter.auth.security.service.impl.JwtCleanupServiceImpl;
import org.unreal.modelrouter.auth.security.service.impl.JwtTokenIndexManager;
import org.unreal.modelrouter.auth.security.service.impl.JwtTokenPersistenceServiceImpl;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JWT 持久化的两个开关语义（#1501 / #1502）。
 *
 * <p>此前的两个缺陷：</p>
 * <ol>
 *   <li>{@code persistence.enabled=false} 时 StoreManager 实现照样被装配 —— 条件只看
 *       {@code persistence.redis.enabled}，而 {@code storeManagerJwtPersistenceService} 手工 {@code new}
 *       又绕过了实现类上的 {@link ConditionalOnProperty}。配置说「关」，运行时是「开」。</li>
 *   <li>复合策略的 {@code @Qualifier} 被 Lombok 丢弃，且两个 qualifier 名都写错
 *       （{@code jwtTokenPersistenceService} 这个 bean 不存在），只能靠 {@code @Primary} 兜底 ——
 *       「Redis 优先」实际上没有生效。</li>
 * </ol>
 *
 * <p>本测试同时钉住「条件」与「注解」两层，因为第二类缺陷正是注解在编译期丢失、单测不会报错的那种。</p>
 */
@DisplayName("JWT 持久化开关语义与复合策略装配（#1501 / #1502）")
class JwtPersistenceSwitchSemanticsTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(JwtServiceConfiguration.class)
            .withBean(StoreManager.class, () -> Mockito.mock(StoreManager.class))
            .withBean(JwtTokenIndexManager.class, () -> Mockito.mock(JwtTokenIndexManager.class))
            .withBean("reactiveStringRedisTemplate", ReactiveRedisTemplate.class,
                    () -> Mockito.mock(ReactiveRedisTemplate.class));

    @Test
    @DisplayName("默认配置（总开关关闭、Redis 关闭）不装配任何持久化实现")
    void noPersistenceBeanWhenDisabled() {
        runner.run(context -> assertEquals(0,
                context.getBeanNamesForType(JwtPersistenceService.class).length,
                "persistence.enabled 默认 false，不能因为 redis.enabled=false 就顺手把 StoreManager 实现装上"));
    }

    @Test
    @DisplayName("总开关打开、Redis 关闭时装配 StoreManager 实现")
    void storeManagerBeanWhenEnabledWithoutRedis() {
        runner.withPropertyValues("jairouter.security.jwt.persistence.enabled=true")
                .run(context -> {
                    String[] names = context.getBeanNamesForType(JwtPersistenceService.class);
                    assertEquals(1, names.length);
                    assertEquals("storeManagerJwtPersistenceService", names[0]);
                });
    }

    @Test
    @DisplayName("总开关打开、Redis 打开时装配 Redis 实现")
    void redisBeanWhenEnabledWithRedis() {
        runner.withPropertyValues(
                        "jairouter.security.jwt.persistence.enabled=true",
                        "jairouter.security.jwt.persistence.redis.enabled=true")
                .run(context -> {
                    String[] names = context.getBeanNamesForType(JwtPersistenceService.class);
                    assertEquals(1, names.length);
                    assertEquals("redisJwtPersistenceService", names[0]);
                });
    }

    @Test
    @DisplayName("总开关关闭时，即使 Redis 打开也不装配持久化实现")
    void redisSwitchAloneDoesNotEnablePersistence() {
        runner.withPropertyValues("jairouter.security.jwt.persistence.redis.enabled=true")
                .run(context -> assertEquals(0,
                        context.getBeanNamesForType(JwtPersistenceService.class).length,
                        "redis.enabled 只是子开关，不能单独把持久化打开"));
    }

    @Test
    @DisplayName("复合策略的构造器保留 @Qualifier 且指向真实 bean 名（#1501）")
    void compositeConstructorKeepsQualifiers() {
        Constructor<?>[] constructors = CompositeJwtPersistenceServiceImpl.class.getDeclaredConstructors();
        assertEquals(1, constructors.length, "复合策略应只有一个显式构造器（不再依赖 Lombok 生成）");
        Parameter[] params = constructors[0].getParameters();
        assertEquals(3, params.length);

        Qualifier redis = params[0].getAnnotation(Qualifier.class);
        Qualifier fallback = params[1].getAnnotation(Qualifier.class);
        assertNotNull(redis, "Redis 注入点必须带 @Qualifier，否则会退化为按 @Primary 解析");
        assertNotNull(fallback, "兜底注入点必须带 @Qualifier");
        assertEquals("redisJwtTokenPersistenceService", redis.value(),
                "必须指向 RedisJwtTokenPersistenceServiceImpl 上的 @Service 名");
        assertEquals("jwtTokenPersistenceServiceImpl", fallback.value(),
                "必须指向 JwtTokenPersistenceServiceImpl 的默认 bean 名（此前写漏了 Impl）");
    }

    @Test
    @DisplayName("清理任务与复合策略都受持久化总开关约束（#1502）")
    void dependentBeansRequirePersistenceEnabled() {
        assertTrue(Arrays.stream(JwtCleanupServiceImpl.class.getAnnotation(ConditionalOnProperty.class).name())
                        .anyMatch("jairouter.security.jwt.persistence.enabled"::equals),
                "清理任务构造器必填 JwtPersistenceService，必须与总开关同生共死");
        assertTrue(Arrays.stream(CompositeJwtPersistenceServiceImpl.class.getAnnotation(ConditionalOnProperty.class).name())
                        .anyMatch("jairouter.security.jwt.persistence.enabled"::equals),
                "复合策略依赖 Redis 与 StoreManager 两个实现，总开关关闭时不能单独存活");
        assertNotNull(JwtTokenPersistenceServiceImpl.class.getAnnotation(ConditionalOnProperty.class),
                "实现类自身的条件注解仍需保留（组件扫描路径也依赖它）");
    }
}
