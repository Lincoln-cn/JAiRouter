package org.unreal.modelrouter.router.ratelimit;

import jakarta.annotation.PostConstruct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1641 守卫：{@link RateLimitManager} 只能有一个 {@code @PostConstruct}。
 *
 * <p>JSR-250 规定一个类只应有一个生命周期方法；Spring 6 对同类多个生命周期方法按类文件
 * 顺序调用、不报错，但执行顺序没有契约。此前 {@code initClientIpCache} 与
 * {@code reinitializeDistributedLimiters} 各挂一个，一旦有人把客户端缓存的读取挪进
 * 「重建分布式限流器」，顺序就变成隐式依赖。现在合并为
 * {@code initializeAfterInjection}，本测试钉住「只有一个」。</p>
 */
@DisplayName("#1641 RateLimitManager 生命周期方法唯一性守卫")
class RateLimitManagerLifecycleGuardTest {

    @Test
    @DisplayName("声明的方法里恰好一个 @PostConstruct，且名字是 initializeAfterInjection")
    void hasExactlyOnePostConstruct() {
        final List<String> annotated = Arrays.stream(RateLimitManager.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(PostConstruct.class))
                .map(Method::getName)
                .sorted()
                .toList();

        assertEquals(List.of("initializeAfterInjection"), annotated,
                "RateLimitManager 应只有一个 @PostConstruct（先建客户端缓存、再重建分布式限流器）");
    }

    @Test
    @DisplayName("合并后的入口仍保留两个包级方法，供测试与既有代码驱动")
    void keepsBothInitMethods() {
        assertTrue(Arrays.stream(RateLimitManager.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("initClientIpCache")));
        assertTrue(Arrays.stream(RateLimitManager.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("reinitializeDistributedLimiters")));
    }
}
