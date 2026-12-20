package org.unreal.modelrouter.auth.security.health;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2009：Redis 连接池与内存检查应读取真实 INFO clients / INFO memory 读数，
 * 读数缺失或非法时如实标为 UNCHECKED，不再输出固定的 "Available" 占位串。
 */
class JwtPersistenceHealthIndicatorRedisProbeTest {

    private JwtPersistenceHealthIndicator indicator;
    private RedisTemplate<String, Object> redisTemplate;
    private RedisConnectionFactory connectionFactory;
    private RedisConnection connection;
    private RedisServerCommands serverCommands;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        indicator = new JwtPersistenceHealthIndicator();
        redisTemplate = mock(RedisTemplate.class);
        connectionFactory = mock(RedisConnectionFactory.class);
        connection = mock(RedisConnection.class);
        serverCommands = mock(RedisServerCommands.class);
        when(redisTemplate.getConnectionFactory()).thenReturn(connectionFactory);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.serverCommands()).thenReturn(serverCommands);
        when(connection.ping()).thenReturn("PONG");
        ReflectionTestUtils.setField(indicator, "redisTemplate", redisTemplate);
    }

    @AfterEach
    void tearDown() {
        ReflectionTestUtils.setField(indicator, "redisTemplate", null);
    }

    private static Properties props(final String... keyValues) {
        Properties properties = new Properties();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            properties.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return properties;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redisSection() {
        Map<String, Object> result = indicator.getHealthStatus();
        Object redis = result.get("redis");
        assertInstanceOf(Map.class, redis);
        return (Map<String, Object>) redis;
    }

    @Test
    void readsClientsAndMemoryFromTheSameConnection() {
        Properties clients = props("connected_clients", "12", "maxclients", "10000");
        Properties memory = props("used_memory", "1048576", "maxmemory", "0");
        when(serverCommands.info("clients")).thenReturn(clients);
        when(serverCommands.info("memory")).thenReturn(memory);

        Map<String, Object> redis = redisSection();

        assertEquals("UP", redis.get("status"));
        assertTrue(redis.get("responseTimeMs") instanceof Long);

        Map<String, Object> pool = (Map<String, Object>) redis.get("connectionPool");
        assertEquals("UP", pool.get("status"));
        assertEquals(12L, pool.get("connectedClients"));
        assertEquals(10000L, pool.get("maxClients"));

        Map<String, Object> memoryCheck = (Map<String, Object>) redis.get("memoryCheck");
        assertEquals("UP", memoryCheck.get("status"));
        assertEquals(1048576L, memoryCheck.get("usedMemoryBytes"));
        assertEquals(0L, memoryCheck.get("maxMemoryBytes"));
        assertEquals(Boolean.TRUE, memoryCheck.get("maxMemoryUnlimited"));

        verify(serverCommands).info("clients");
        verify(serverCommands).info("memory");
        verify(connectionFactory, times(1)).getConnection();
        verify(connection, times(1)).close();
    }

    @Test
    void fixedMaxMemoryIsNotReportedAsUnlimited() {
        when(serverCommands.info("clients")).thenReturn(props("connected_clients", "3", "maxclients", "128"));
        when(serverCommands.info("memory")).thenReturn(props("used_memory", "1024", "maxmemory", "209715200"));

        Map<String, Object> redis = redisSection();

        Map<String, Object> memoryCheck = (Map<String, Object>) redis.get("memoryCheck");
        assertEquals("UP", memoryCheck.get("status"));
        assertEquals(1024L, memoryCheck.get("usedMemoryBytes"));
        assertEquals(209715200L, memoryCheck.get("maxMemoryBytes"));
        assertEquals(Boolean.FALSE, memoryCheck.get("maxMemoryUnlimited"));
    }

    @Test
    void clientsInfoFailureMarksConnectionPoolUncheckedOnly() {
        when(serverCommands.info("clients")).thenThrow(new RuntimeException("clients info unavailable"));
        when(serverCommands.info("memory")).thenReturn(props("used_memory", "2048", "maxmemory", "4096"));

        Map<String, Object> redis = redisSection();

        assertEquals("UP", redis.get("status"));
        Map<String, Object> pool = (Map<String, Object>) redis.get("connectionPool");
        assertEquals("UNCHECKED", pool.get("status"));
        assertNotNull(pool.get("error"));
        assertNull(pool.get("connectedClients"));
        assertNull(pool.get("maxClients"));

        Map<String, Object> memoryCheck = (Map<String, Object>) redis.get("memoryCheck");
        assertEquals("UP", memoryCheck.get("status"));
        assertEquals(2048L, memoryCheck.get("usedMemoryBytes"));
        assertEquals(4096L, memoryCheck.get("maxMemoryBytes"));
    }

    @Test
    void memoryInfoFailureMarksMemoryUncheckedOnly() {
        when(serverCommands.info("clients")).thenReturn(props("connected_clients", "4", "maxclients", "64"));
        when(serverCommands.info("memory")).thenThrow(new RuntimeException("memory info unavailable"));

        Map<String, Object> redis = redisSection();

        assertEquals("UP", redis.get("status"));
        Map<String, Object> pool = (Map<String, Object>) redis.get("connectionPool");
        assertEquals("UP", pool.get("status"));
        assertEquals(4L, pool.get("connectedClients"));
        assertEquals(64L, pool.get("maxClients"));

        Map<String, Object> memoryCheck = (Map<String, Object>) redis.get("memoryCheck");
        assertEquals("UNCHECKED", memoryCheck.get("status"));
        assertNotNull(memoryCheck.get("error"));
        assertNull(memoryCheck.get("usedMemoryBytes"));
        assertNull(memoryCheck.get("maxMemoryBytes"));
    }

    @Test
    void missingOrMalformedReadingsAreUncheckedWithoutPlaceholderNumbers() {
        when(serverCommands.info("clients")).thenReturn(props("connected_clients", "abc", "maxclients", "100"));
        when(serverCommands.info("memory")).thenReturn(props("used_memory", "123", "maxmemory", "-1"));

        Map<String, Object> redis = redisSection();

        Map<String, Object> pool = (Map<String, Object>) redis.get("connectionPool");
        assertEquals("UNCHECKED", pool.get("status"));
        assertNull(pool.get("connectedClients"));
        assertNull(pool.get("maxClients"));

        Map<String, Object> memoryCheck = (Map<String, Object>) redis.get("memoryCheck");
        assertEquals("UNCHECKED", memoryCheck.get("status"));
        assertNull(memoryCheck.get("usedMemoryBytes"));
        assertNull(memoryCheck.get("maxMemoryBytes"));
        assertNull(memoryCheck.get("maxMemoryUnlimited"));
    }

    @Test
    void nullInfoPayloadsAreUnchecked() {
        when(serverCommands.info(anyString())).thenReturn(null);

        Map<String, Object> redis = redisSection();

        assertEquals("UP", redis.get("status"));
        Map<String, Object> pool = (Map<String, Object>) redis.get("connectionPool");
        assertEquals("UNCHECKED", pool.get("status"));
        Map<String, Object> memoryCheck = (Map<String, Object>) redis.get("memoryCheck");
        assertEquals("UNCHECKED", memoryCheck.get("status"));
    }

    @Test
    void nonPongResponseSkipsProbesAndClosesConnection() {
        when(connection.ping()).thenReturn("LOADING");

        Map<String, Object> result = indicator.getHealthStatus();
        Map<String, Object> redis = (Map<String, Object>) result.get("redis");

        assertEquals("DOWN", redis.get("status"));
        assertTrue(String.valueOf(redis.get("error")).contains("Unexpected ping response: LOADING"));
        assertFalse(redis.containsKey("connectionPool"));
        assertFalse(redis.containsKey("memoryCheck"));
        assertEquals("DOWN", result.get("status"));
        verify(connection, never()).serverCommands();
        verify(serverCommands, never()).info(anyString());
        verify(connection, times(1)).close();
    }

    @Test
    void pingFailureReportsRedisDownAndClosesConnection() {
        when(connection.ping()).thenThrow(new RuntimeException("connection refused"));

        Map<String, Object> redis = redisSection();

        assertEquals("DOWN", redis.get("status"));
        assertNotNull(redis.get("error"));
        assertEquals("RuntimeException", redis.get("errorType"));
        assertFalse(redis.containsKey("connectionPool"));
        assertFalse(redis.containsKey("memoryCheck"));
        verify(serverCommands, never()).info(anyString());
        verify(connection, times(1)).close();
    }
}
