package org.unreal.modelrouter.auth.security.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2008：Redis 内存用量 Gauge 与健康摘要中的 redisMemoryUsage 接入真实的 INFO memory 读数。
 */
@DisplayName("StorageHealthMetricsService Redis 内存用量采集测试")
class StorageHealthMetricsServiceTest {

    private SimpleMeterRegistry registry;
    private StorageHealthMetricsService service;
    private RedisTemplate<String, Object> redisTemplate;
    private RedisConnectionFactory connectionFactory;
    private RedisConnection connection;
    private RedisServerCommands serverCommands;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        registry = new SimpleMeterRegistry();
        service = new StorageHealthMetricsService(registry);
        service.init();
        redisTemplate = mock(RedisTemplate.class);
        connectionFactory = mock(RedisConnectionFactory.class);
        connection = mock(RedisConnection.class);
        serverCommands = mock(RedisServerCommands.class);
        ReflectionTestUtils.setField(service, "redisTemplate", redisTemplate);
        when(redisTemplate.getConnectionFactory()).thenReturn(connectionFactory);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.ping()).thenReturn("PONG");
        when(connection.serverCommands()).thenReturn(serverCommands);
    }

    private static Properties info(final String usedMemory) {
        final Properties properties = new Properties();
        if (usedMemory != null) {
            properties.setProperty("used_memory", usedMemory);
        }
        properties.setProperty("used_memory_human", "120.56K");
        return properties;
    }

    @Test
    @DisplayName("PING 成功后在同一个连接上读取 INFO memory 并写入摘要与 Gauge")
    void pingSuccessReadsUsedMemoryFromSameConnectionAndUpdatesGauge() {
        when(serverCommands.info("memory")).thenReturn(info("123456"));

        service.checkRedisHealth();

        assertEquals(123456L, service.getHealthSummary().get("redisMemoryUsage"));
        assertEquals(true, service.getHealthSummary().get("redisHealthy"));
        assertEquals(123456d, registry.get("jwt.storage.redis.memory.usage.bytes")
                .tag("component", "jwt-persistence").gauge().value(), 0.0001d);
        verify(connection).ping();
        verify(connection).serverCommands();
        verify(serverCommands).info("memory");
        verify(connection).close();
    }

    @Test
    @DisplayName("INFO memory 抛异常时保留上一次有效读数，不写 0 覆盖")
    void memoryInfoFailureKeepsLastValidValue() {
        when(serverCommands.info("memory")).thenReturn(info("123456"));
        service.checkRedisHealth();

        when(serverCommands.info("memory")).thenThrow(new RuntimeException("INFO failed"));
        service.checkRedisHealth();

        assertEquals(123456L, service.getHealthSummary().get("redisMemoryUsage"));
        assertEquals(true, service.getHealthSummary().get("redisHealthy"));
        assertEquals(123456d, registry.get("jwt.storage.redis.memory.usage.bytes")
                .tag("component", "jwt-persistence").gauge().value(), 0.0001d);
    }

    @Test
    @DisplayName("used_memory 无法解析时保留上一次有效读数")
    void malformedUsedMemoryKeepsLastValidValue() {
        when(serverCommands.info("memory")).thenReturn(info("123456"));
        service.checkRedisHealth();

        when(serverCommands.info("memory")).thenReturn(info("not-a-number"));
        service.checkRedisHealth();

        assertEquals(123456L, service.getHealthSummary().get("redisMemoryUsage"));
    }

    @Test
    @DisplayName("INFO memory 缺少 used_memory 或整体为空时保留上一次有效读数")
    void missingUsedMemoryKeepsLastValidValue() {
        when(serverCommands.info("memory")).thenReturn(info("123456"));
        service.checkRedisHealth();

        when(serverCommands.info("memory")).thenReturn(info(null));
        service.checkRedisHealth();
        assertEquals(123456L, service.getHealthSummary().get("redisMemoryUsage"));

        when(serverCommands.info("memory")).thenReturn(null);
        service.checkRedisHealth();
        assertEquals(123456L, service.getHealthSummary().get("redisMemoryUsage"));
    }

    @Test
    @DisplayName("负的 used_memory 不写入并保留上一次有效读数")
    void negativeUsedMemoryKeepsLastValidValue() {
        when(serverCommands.info("memory")).thenReturn(info("123456"));
        service.checkRedisHealth();

        when(serverCommands.info("memory")).thenReturn(info("-1"));
        service.checkRedisHealth();

        assertEquals(123456L, service.getHealthSummary().get("redisMemoryUsage"));
    }

    @Test
    @DisplayName("PING 非 PONG 时标记 Redis 不健康且不读取内存")
    void unexpectedPongMarksUnhealthyAndSkipsMemoryInfo() {
        when(connection.ping()).thenReturn("ERR");

        service.checkRedisHealth();

        assertEquals(false, service.getHealthSummary().get("redisHealthy"));
        assertEquals(0L, service.getHealthSummary().get("redisMemoryUsage"));
        verify(serverCommands, never()).info("memory");
        verify(connection).close();
    }

    @Test
    @DisplayName("未配置 Redis 模板时标记不健康且不读取内存")
    void missingRedisTemplateMarksUnhealthy() {
        final StorageHealthMetricsService withoutRedis = new StorageHealthMetricsService(registry);
        withoutRedis.init();

        withoutRedis.checkRedisHealth();

        assertEquals(false, withoutRedis.getHealthSummary().get("redisHealthy"));
        assertEquals(0L, withoutRedis.getHealthSummary().get("redisMemoryUsage"));
    }
}
