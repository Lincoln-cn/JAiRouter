package org.unreal.modelrouter.router.adapter.retry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.adapter.UpstreamResponseFormatException;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RetryPolicy 单元测试
 *
 * @author JAiRouter Team
 * @since v2.3.0
 */
class RetryPolicyTest {

    private RetryPolicy retryPolicy;

    @BeforeEach
    void setUp() {
        retryPolicy = new RetryPolicy();
    }

    @Test
    void testDefaultConstructor() {
        // When
        RetryPolicy policy = new RetryPolicy();

        // Then
        assertEquals(3, policy.getMaxRetries());
        assertEquals(Duration.ofMillis(100), policy.getInitialDelay());
        assertEquals(Duration.ofMillis(5000), policy.getMaxDelay());
        assertEquals(2.0, policy.getMultiplier());
    }

    @Test
    void testCustomConstructor() {
        // When
        RetryPolicy policy = new RetryPolicy(
                5,
                Duration.ofMillis(200),
                Duration.ofMillis(10000),
                3.0
        );

        // Then
        assertEquals(5, policy.getMaxRetries());
        assertEquals(Duration.ofMillis(200), policy.getInitialDelay());
        assertEquals(Duration.ofMillis(10000), policy.getMaxDelay());
        assertEquals(3.0, policy.getMultiplier());
    }

    @Test
    void testGetNextDelay_FirstRetry() {
        // When
        Duration delay = retryPolicy.getNextDelay(0);

        // Then
        assertEquals(Duration.ofMillis(100), delay);
    }

    @Test
    void testGetNextDelay_SecondRetry() {
        // When
        Duration delay = retryPolicy.getNextDelay(1);

        // Then
        assertEquals(Duration.ofMillis(200), delay);
    }

    @Test
    void testGetNextDelay_ThirdRetry() {
        // When
        Duration delay = retryPolicy.getNextDelay(2);

        // Then
        assertEquals(Duration.ofMillis(400), delay);
    }

    @Test
    void testGetNextDelay_ExceedMaxDelay() {
        // When - 第 10 次重试应该超过最大延迟
        Duration delay = retryPolicy.getNextDelay(10);

        // Then - 应该被限制在最大延迟
        assertEquals(Duration.ofMillis(5000), delay);
        assertTrue(delay.toMillis() <= 5000);
    }

    @Test
    void testGetNextDelay_ExponentialBackoff() {
        // Then
        Duration delay0 = retryPolicy.getNextDelay(0);
        Duration delay1 = retryPolicy.getNextDelay(1);
        Duration delay2 = retryPolicy.getNextDelay(2);
        Duration delay3 = retryPolicy.getNextDelay(3);

        // 验证指数增长
        assertTrue(delay1.toMillis() > delay0.toMillis());
        assertTrue(delay2.toMillis() > delay1.toMillis());
        assertTrue(delay3.toMillis() > delay2.toMillis());
    }

    @Test
    void testCanRetry_WithinLimit() {
        // When
        boolean result = retryPolicy.canRetry(0, new Exception("test"), org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat);

        // Then
        assertTrue(result);
    }

    @Test
    void testCanRetry_ExceedLimit() {
        // When
        boolean result = retryPolicy.canRetry(5, new Exception("test"), org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat);

        // Then
        assertFalse(result);
    }

    @Test
    void testCanRetry_chatAtMostTwoRetries() {
        Exception error = new Exception("test");
        assertTrue(retryPolicy.canRetry(0, error, org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat));
        assertTrue(retryPolicy.canRetry(1, error, org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat));
        assertFalse(retryPolicy.canRetry(2, error, org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat));
    }

    @Test
    void testCanRetry_ttsAtMostOneRetry() {
        Exception error = new Exception("test");
        assertTrue(retryPolicy.canRetry(0, error, org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.tts));
        assertFalse(retryPolicy.canRetry(1, error, org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.tts));
    }

    @Test
    void testCanRetry_upstreamResponseFormatErrorAllowsOneInstanceSwitchOnly() {
        // issue #1435: 上游 200 + 响应体不可解析（WAF 拦截页 / 网关错误页）——
        // 允许换实例重试 1 次，之后不再重试；不改 getMaxRetriesByServiceType 的语义
        final UpstreamResponseFormatException error =
                new UpstreamResponseFormatException("无法解析下游服务响应");

        assertTrue(retryPolicy.isRetryableForService(error,
                        org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat),
                "响应格式错误必须允许换实例重试（isRetryableForService=true）");
        assertTrue(retryPolicy.canRetry(0, error,
                        org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat),
                "retryCount=0（首次失败）必须允许重试一次");
        assertFalse(retryPolicy.canRetry(1, error,
                        org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat),
                "最多重试 1 次：retryCount=1 之后必须停止，不再换实例");
        assertFalse(retryPolicy.canRetry(2, error,
                        org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.chat),
                "retryCount>=1 一律停止");
    }

    @Test
    void testCanRetry_upstreamResponseFormatErrorMediaServiceSameCap() {
        // 媒体类服务 getMaxRetriesByServiceType 本来就是 1，特例不得改变其语义，
        // 但断言口径一致：格式错误最多 1 次重试
        final UpstreamResponseFormatException error =
                new UpstreamResponseFormatException("无法解析下游服务响应");

        assertTrue(retryPolicy.canRetry(0, error,
                org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.tts));
        assertFalse(retryPolicy.canRetry(1, error,
                org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType.tts));
    }

    @Test
    void testIsRetryable_TimeoutException() {
        // Given
        TimeoutException exception = new TimeoutException("Timeout");

        // When
        boolean result = retryPolicy.isRetryable(exception);

        // Then
        assertTrue(result);
    }

    @Test
    void testIsRetryable_ConnectException() {
        // Given
        java.net.ConnectException exception = new java.net.ConnectException("Connection refused");

        // When
        boolean result = retryPolicy.isRetryable(exception);

        // Then
        assertTrue(result);
    }

    @Test
    void testIsRetryable_SocketTimeoutException() {
        // Given
        java.net.SocketTimeoutException exception = new java.net.SocketTimeoutException("Read timed out");

        // When
        boolean result = retryPolicy.isRetryable(exception);

        // Then
        assertTrue(result);
    }

    @Test
    void testIsRetryable_DownstreamServiceException() {
        // Given
        org.unreal.modelrouter.common.exception.DownstreamServiceException exception =
            new org.unreal.modelrouter.common.exception.DownstreamServiceException(
                "Service unavailable",
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE
            );

        // When
        boolean result = retryPolicy.isRetryable(exception);

        // Then
        assertTrue(result);
    }

    @Test
    void testIsRetryable_HttpClientErrorException() {
        // Given
        org.springframework.web.client.HttpClientErrorException exception =
            new org.springframework.web.client.HttpClientErrorException(org.springframework.http.HttpStatus.BAD_REQUEST);

        // When
        boolean result = retryPolicy.isRetryable(exception);

        // Then
        assertFalse(result);
    }

}
