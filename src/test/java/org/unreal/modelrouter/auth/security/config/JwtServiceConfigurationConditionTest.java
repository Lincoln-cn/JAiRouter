package org.unreal.modelrouter.auth.security.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.unreal.modelrouter.auth.security.service.impl.JwtTokenIndexManager;
import org.unreal.modelrouter.persistence.store.StoreManager;

/**
 * JWT 持久化装配条件的大小写宽容性（#1585）.
 *
 * <p>环境变量常写成 {@code TRUE} / {@code True}；修正前用 {@code == 'true'} 精确比较，
 * 这类写法下两个持久化 Bean 都不会创建，令牌静默不落库。</p>
 *
 * @since 3.9.5
 */
@DisplayName("JWT 持久化装配条件（#1585）")
class JwtServiceConfigurationConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(JwtServiceConfiguration.class)
            .withBean(StoreManager.class, () -> mock(StoreManager.class))
            .withBean(JwtTokenIndexManager.class, () -> mock(JwtTokenIndexManager.class))
            .withBean("reactiveRedisTemplate", ReactiveRedisTemplate.class,
                    () -> mock(ReactiveRedisTemplate.class));

    @Test
    @DisplayName("true / TRUE / True 都会装配 StoreManager 实现")
    void storeManagerServiceCreatedForAnyCase() {
        for (String value : List.of("true", "TRUE", "True")) {
            runner.withPropertyValues("jairouter.security.jwt.persistence.enabled=" + value)
                    .run(context -> assertThat(context)
                            .hasBean("storeManagerJwtPersistenceService"));
        }
    }

    @Test
    @DisplayName("redis 开关写大写时也装配 Redis 实现")
    void redisServiceCreatedForUppercaseSwitch() {
        runner.withPropertyValues(
                        "jairouter.security.jwt.persistence.enabled=TRUE",
                        "jairouter.security.jwt.persistence.redis.enabled=TRUE")
                .run(context -> assertThat(context).hasBean("redisJwtPersistenceService"));
    }
}
