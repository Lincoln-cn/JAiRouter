package org.unreal.modelrouter.auth.security.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.unreal.modelrouter.auth.security.service.EnhancedJwtBlacklistService;

/**
 * 增强安全配置类
 * 配置增强的JWT安全服务
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "jairouter.security.jwt.enabled", havingValue = "true")
public class EnhancedSecurityConfiguration {
    
    /**
     * 配置增强的JWT黑名单服务。
     *
     * <p>门控键 {@code jairouter.security.jwt.blacklist-enabled}（默认开启）与
     * {@code jairouter.security.jwt.blacklist.redis.enabled}（默认关闭）<b>不是重复开关</b>
     * （#1378 核实结论）：前者开关「鉴权时的 JWT 黑名单校验」（本 Bean，Redis 直查
     * {@code jwt:blacklist:}，调用方 {@code DefaultJwtTokenValidator}）；后者开关
     * 「黑名单 Redis 后端与本地缓存同步」（{@code JwtBlacklistCacheManager}，并在
     * {@code JwtServiceConfiguration} 里选择黑名单服务的存储实现）。本 Bean 始终以 Redis
     * 为黑名单存储——若要在无 Redis 环境禁用黑名单校验，须把 {@code blacklist-enabled}
     * 显式设为 false。</p>
     */
    @Bean
    @ConditionalOnProperty(
            name = "jairouter.security.jwt.blacklist-enabled",
            havingValue = "true", matchIfMissing = true)
    public EnhancedJwtBlacklistService enhancedJwtBlacklistService(final ReactiveStringRedisTemplate redisTemplate) {
        log.info("配置增强的JWT黑名单服务");
        return new EnhancedJwtBlacklistService(redisTemplate);
    }
}