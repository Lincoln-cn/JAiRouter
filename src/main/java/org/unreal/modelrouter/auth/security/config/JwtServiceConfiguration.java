package org.unreal.modelrouter.auth.security.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.unreal.modelrouter.auth.security.service.JwtBlacklistService;
import org.unreal.modelrouter.auth.security.service.JwtPersistenceService;
import org.unreal.modelrouter.auth.security.service.impl.JwtBlacklistServiceImpl;
import org.unreal.modelrouter.auth.security.service.impl.JwtTokenIndexManager;
import org.unreal.modelrouter.auth.security.service.impl.JwtTokenPersistenceServiceImpl;
import org.unreal.modelrouter.auth.security.service.impl.RedisJwtBlacklistServiceImpl;
import org.unreal.modelrouter.auth.security.service.impl.RedisJwtTokenPersistenceServiceImpl;
import org.unreal.modelrouter.persistence.store.StoreManager;

/**
 * JWT服务配置类
 * 根据配置选择使用Redis或StoreManager实现
 */
@Slf4j
@Configuration
public class JwtServiceConfiguration {

    /**
     * 主要的JWT持久化服务 - Redis实现
     * 当Redis启用时使用
     */
    @Bean
    @Primary
    // #1502：Redis 实现同样必须先满足「持久化总开关」。此前只看 redis.enabled，
    // 于是 persistence.enabled=false 也能装配出持久化服务，与控制台/文档的语义相反。
    @ConditionalOnExpression(
            "'${jairouter.security.jwt.persistence.enabled:false}' == 'true'"
                    + " and '${jairouter.security.jwt.persistence.redis.enabled:false}' == 'true'")
    public JwtPersistenceService redisJwtPersistenceService(
            final ReactiveRedisTemplate<String, String> redisTemplate,
            final StoreManager storeManager) {

        log.info("Initializing Redis-based JWT persistence service");
        return new RedisJwtTokenPersistenceServiceImpl(redisTemplate, storeManager);
    }

    /**
     * 备用的JWT持久化服务 - StoreManager实现
     * 当Redis未启用时使用
     */
    @Bean
    @Primary
    // #1502：这里手工 new 会绕过 JwtTokenPersistenceServiceImpl 类上的 @ConditionalOnProperty，
    // 所以「持久化总开关」必须在本方法上再判一次，否则 persistence.enabled=false 时照样启用持久化。
    @ConditionalOnExpression(
            "'${jairouter.security.jwt.persistence.enabled:false}' == 'true'"
                    + " and '${jairouter.security.jwt.persistence.redis.enabled:false}' != 'true'")
    public JwtPersistenceService storeManagerJwtPersistenceService(
            final StoreManager storeManager,
            final JwtTokenIndexManager indexManager) {

        log.info("Initializing StoreManager-based JWT persistence service");
        return new JwtTokenPersistenceServiceImpl(storeManager, indexManager);
    }
    
    /**
     * 主要的JWT黑名单服务 - Redis实现
     * 当Redis启用时使用
     */
    @Bean
    @Primary
    @ConditionalOnProperty(name = "jairouter.security.jwt.blacklist.redis.enabled", havingValue = "true")
    public JwtBlacklistService redisJwtBlacklistService(
            final ReactiveRedisTemplate<String, String> redisTemplate,
            final StoreManager storeManager) {
        
        log.info("Initializing Redis-based JWT blacklist service");
        return new RedisJwtBlacklistServiceImpl(redisTemplate, storeManager);
    }
    
    /**
     * 备用的JWT黑名单服务 - StoreManager实现
     * 当Redis未启用时使用
     */
    @Bean
    @Primary
    @ConditionalOnProperty(
            name = "jairouter.security.jwt.blacklist.redis.enabled",
            havingValue = "false", matchIfMissing = true)
    public JwtBlacklistService storeManagerJwtBlacklistService(final StoreManager storeManager) {
        
        log.info("Initializing StoreManager-based JWT blacklist service");
        return new JwtBlacklistServiceImpl(storeManager);
    }
    
    /**
     * JWT服务健康检查器
     */
    @Bean
    @ConditionalOnProperty(name = "jairouter.security.jwt.persistence.enabled", havingValue = "true")
    public JwtServiceHealthChecker jwtServiceHealthChecker(
            final JwtPersistenceService persistenceService,
            final JwtBlacklistService blacklistService) {
        
        return new JwtServiceHealthChecker(persistenceService, blacklistService);
    }
    
    /**
     * JWT服务健康检查器实现
     */
    public static class JwtServiceHealthChecker {
        private final JwtPersistenceService persistenceService;
        private final JwtBlacklistService blacklistService;
        
        public JwtServiceHealthChecker(
                final JwtPersistenceService persistenceService,
                final JwtBlacklistService blacklistService) {
            this.persistenceService = persistenceService;
            this.blacklistService = blacklistService;
        }
        
        /**
         * 检查JWT服务是否健康
         */
        public boolean isHealthy() {
            try {
                // 检查持久化服务健康状态
                boolean persistenceHealthy = persistenceService != null;
                
                // 检查黑名单服务健康状态
                boolean blacklistHealthy = blacklistService != null;
                
                return persistenceHealthy && blacklistHealthy;
            } catch (Exception e) {
                log.error("JWT service health check failed: {}", e.getMessage(), e);
                return false;
            }
        }
    }
}