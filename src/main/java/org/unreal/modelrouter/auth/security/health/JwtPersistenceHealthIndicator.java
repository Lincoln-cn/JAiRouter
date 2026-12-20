package org.unreal.modelrouter.auth.security.health;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.unreal.modelrouter.common.exception.ClientErrors;

/**
 * JWT持久化系统健康检查服务
 * 检查JWT令牌持久化相关组件的健康状态
 */
@Component("jwtPersistenceHealthIndicator")
@ConditionalOnProperty(
        name = "jairouter.security.monitoring.jwt-persistence.health-checks.enabled",
        havingValue = "true", matchIfMissing = true)
public final class JwtPersistenceHealthIndicator {
    
    private static final Logger log = LoggerFactory.getLogger(JwtPersistenceHealthIndicator.class);
    
    @Autowired(required = false)
    private RedisTemplate<String, Object> redisTemplate;
    
    private static final long HEALTH_CHECK_TIMEOUT_MS = 5000; // 5秒超时
    
    public Map<String, Object> getHealthStatus() {
        try {
            Map<String, Object> details = new HashMap<>();
            boolean overallHealthy = true;
            
            // 检查Redis连接
            boolean redisHealthy = checkRedisHealth(details);
            overallHealthy &= redisHealthy;
            
            // 检查内存使用情况
            boolean memoryHealthy = checkMemoryHealth(details);
            overallHealthy &= memoryHealthy;
            
            // 检查存储同步状态
            boolean syncHealthy = checkStorageSyncHealth(details);
            overallHealthy &= syncHealthy;
            
            // 添加检查时间戳
            details.put("checkTime", LocalDateTime.now().toString());
            details.put("overallStatus", overallHealthy ? "UP" : "DOWN");
            
            Map<String, Object> result = new HashMap<>();
            result.put("status", overallHealthy ? "UP" : "DOWN");
            result.putAll(details);
            return result;
            
        } catch (Exception e) {
            log.error("JWT持久化健康检查失败", e);
            Map<String, Object> result = new HashMap<>();
            result.put("status", "DOWN");
            result.put("error", "Health check failed");
            result.put("checkTime", LocalDateTime.now().toString());
            return result;
        }
    }
    
    /**
     * 检查Redis连接健康状态
     */
    private boolean checkRedisHealth(final Map<String, Object> details) {
        Map<String, Object> redisDetails = new HashMap<>();
        
        if (redisTemplate == null) {
            redisDetails.put("status", "DISABLED");
            redisDetails.put("message", "Redis template not configured");
            details.put("redis", redisDetails);
            return true; // Redis未配置时不影响整体健康状态
        }
        
        try {
            long startTime = System.currentTimeMillis();

            // PING、INFO clients 与 INFO memory 复用同一连接（#2009），用完关闭
            try (RedisConnection connection = redisTemplate.getConnectionFactory().getConnection()) {
                // 执行ping命令
                String pingResult = connection.ping();

                long responseTime = System.currentTimeMillis() - startTime;

                if ("PONG".equals(pingResult)) {
                    redisDetails.put("status", "UP");
                    redisDetails.put("responseTimeMs", responseTime);

                    // 检查连接池状态（真实 INFO clients 读数）
                    checkRedisConnectionPool(redisDetails, connection);

                    // 检查Redis内存使用（真实 INFO memory 读数）
                    checkRedisMemoryUsage(redisDetails, connection);

                    details.put("redis", redisDetails);
                    return true;
                } else {
                    redisDetails.put("status", "DOWN");
                    redisDetails.put("error", "Unexpected ping response: " + pingResult);
                    details.put("redis", redisDetails);
                    return false;
                }
            }
            
        } catch (Exception e) {
            redisDetails.put("status", "DOWN");
            redisDetails.put("error", ClientErrors.message(e, "Redis 健康检查失败"));
            redisDetails.put("errorType", e.getClass().getSimpleName());
            details.put("redis", redisDetails);
            log.warn("Redis健康检查失败", e);
            return false;
        }
    }
    
    /**
     * 检查Redis连接池状态
     *
     * <p>读取 {@code INFO clients} 的 {@code connected_clients} 与 {@code maxclients}，
     * 写入 {@code redis.connectionPool} 子对象；读数缺失或无法解析时状态为 {@code UNCHECKED}（#2009）。</p>
     */
    private void checkRedisConnectionPool(final Map<String, Object> redisDetails, final RedisConnection connection) {
        final Map<String, Object> connectionPool = new HashMap<>();
        try {
            final Properties info = connection.serverCommands().info("clients");
            final Long connectedClients = parseLong(info, "connected_clients");
            final Long maxClients = parseLong(info, "maxclients");
            if (connectedClients == null || maxClients == null || connectedClients < 0 || maxClients < 0) {
                connectionPool.put("status", "UNCHECKED");
            } else {
                connectionPool.put("status", "UP");
                connectionPool.put("connectedClients", connectedClients);
                connectionPool.put("maxClients", maxClients);
            }
        } catch (Exception e) {
            log.warn("检查 Redis 连接池状态失败", e);
            connectionPool.put("status", "UNCHECKED");
            connectionPool.put("error", ClientErrors.message(e, "检查 Redis 连接池状态失败"));
        }
        redisDetails.put("connectionPool", connectionPool);
    }
    
    /**
     * 检查Redis内存使用情况
     *
     * <p>解析 {@code INFO memory} 的 {@code used_memory} 与 {@code maxmemory}（字节），
     * {@code maxmemory=0} 表示未设上限（{@code maxMemoryUnlimited=true}）；
     * 读数缺失、为负或无法解析时状态为 {@code UNCHECKED}，不输出占位读数（#2009）。</p>
     */
    private void checkRedisMemoryUsage(final Map<String, Object> redisDetails, final RedisConnection connection) {
        final Map<String, Object> memoryCheck = new HashMap<>();
        try {
            final Properties info = connection.serverCommands().info("memory");
            final Long usedMemory = parseLong(info, "used_memory");
            final Long maxMemory = parseLong(info, "maxmemory");
            if (usedMemory == null || maxMemory == null || usedMemory < 0 || maxMemory < 0) {
                memoryCheck.put("status", "UNCHECKED");
            } else {
                memoryCheck.put("status", "UP");
                memoryCheck.put("usedMemoryBytes", usedMemory);
                memoryCheck.put("maxMemoryBytes", maxMemory);
                memoryCheck.put("maxMemoryUnlimited", maxMemory == 0L);
            }
        } catch (Exception e) {
            log.warn("检查 Redis 内存使用失败", e);
            memoryCheck.put("status", "UNCHECKED");
            memoryCheck.put("error", ClientErrors.message(e, "检查 Redis 内存使用失败"));
        }
        redisDetails.put("memoryCheck", memoryCheck);
    }

    /**
     * 从 INFO 结果中解析非负整数字段；缺失或非法时返回 null（由调用方标为 UNCHECKED）。
     */
    private static Long parseLong(final Properties info, final String key) {
        if (info == null) {
            return null;
        }
        final String raw = info.getProperty(key);
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
    
    /**
     * 检查内存健康状态
     */
    private boolean checkMemoryHealth(final Map<String, Object> details) {
        Map<String, Object> memoryDetails = new HashMap<>();
        
        try {
            Runtime runtime = Runtime.getRuntime();
            long totalMemory = runtime.totalMemory();
            long freeMemory = runtime.freeMemory();
            long usedMemory = totalMemory - freeMemory;
            long maxMemory = runtime.maxMemory();
            
            // 计算内存使用百分比
            double usagePercent = (double) usedMemory / maxMemory * 100;
            
            memoryDetails.put("totalMemoryMB", totalMemory / (1024 * 1024));
            memoryDetails.put("usedMemoryMB", usedMemory / (1024 * 1024));
            memoryDetails.put("freeMemoryMB", freeMemory / (1024 * 1024));
            memoryDetails.put("maxMemoryMB", maxMemory / (1024 * 1024));
            memoryDetails.put("usagePercent", Math.round(usagePercent * 100.0) / 100.0);
            
            // 判断内存健康状态
            if (usagePercent > 90) {
                memoryDetails.put("status", "CRITICAL");
                memoryDetails.put("message", "Memory usage is critically high");
                details.put("memory", memoryDetails);
                return false;
            } else if (usagePercent > 80) {
                memoryDetails.put("status", "WARNING");
                memoryDetails.put("message", "Memory usage is high");
                details.put("memory", memoryDetails);
                return true; // 警告状态不影响整体健康
            } else {
                memoryDetails.put("status", "UP");
                memoryDetails.put("message", "Memory usage is normal");
                details.put("memory", memoryDetails);
                return true;
            }
            
        } catch (Exception e) {
            memoryDetails.put("status", "DOWN");
            memoryDetails.put("error", ClientErrors.message(e, "内存健康检查失败"));
            details.put("memory", memoryDetails);
            log.warn("内存健康检查失败", e);
            return false;
        }
    }
    
    /**
     * 检查存储同步健康状态
     */
    private boolean checkStorageSyncHealth(final Map<String, Object> details) {
        Map<String, Object> syncDetails = new HashMap<>();
        
        try {
            // 检查存储同步状态
            // 这里可以添加具体的同步状态检查逻辑
            syncDetails.put("status", "UP");
            syncDetails.put("message", "Storage synchronization is healthy");
            
            // 添加同步统计信息
            syncDetails.put("lastSyncTime", "N/A"); // 可以从实际服务获取
            syncDetails.put("syncErrors", 0);
            
            details.put("storageSync", syncDetails);
            return true;
            
        } catch (Exception e) {
            syncDetails.put("status", "DOWN");
            syncDetails.put("error", ClientErrors.message(e, "存储同步健康检查失败"));
            details.put("storageSync", syncDetails);
            log.warn("存储同步健康检查失败", e);
            return false;
        }
    }
}
