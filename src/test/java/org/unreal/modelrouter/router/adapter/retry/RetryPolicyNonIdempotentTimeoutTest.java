package org.unreal.modelrouter.router.adapter.retry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.unreal.modelrouter.common.exception.DownstreamServiceException;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 按失败阶段判定重试（#1277）：响应读超时对 chat / embedding 不再重试。
 *
 * <p>判据：读超时意味着请求已完整写出、上游可能已经开始生成并计费，换实例重发会重复计费；
 * 建连失败（连接被拒 / 域名解析失败 / 无路由）意味着请求根本没写出去，任何服务都可安全重试。
 * 开关 {@code jairouter.router.retry.non-idempotent-timeout}（默认 {@code false}）可恢复旧行为。</p>
 *
 * <p>与 {@link RetryPolicyIdempotencyTest}（#827 媒体类）互补：那边守住媒体类不回归，
 * 这边覆盖 chat / embedding 的读超时与开关两种取值。</p>
 */
class RetryPolicyNonIdempotentTimeoutTest {

    private final RetryPolicy retryPolicy = new RetryPolicy();

    /**
     * 真实形态：Reactor Netty 读超时会被 Spring 包进 WebClientRequestException 才到达判定处。
     */
    private static WebClientRequestException wrappedReadTimeout() {
        return new WebClientRequestException(
                io.netty.handler.timeout.ReadTimeoutException.INSTANCE,
                HttpMethod.POST, URI.create("http://upstream:8080"), new HttpHeaders());
    }

    private static WebClientRequestException wrappedConnectRefused() {
        return new WebClientRequestException(
                new ConnectException("Connection refused"),
                HttpMethod.POST, URI.create("http://upstream:8080"), new HttpHeaders());
    }

    // ==================== 默认开关（false）：读超时不重试 ====================

    @Test
    @DisplayName("RP-1277-001: chat 读超时（SocketTimeoutException）默认不重试")
    void chatDoesNotRetryReadTimeoutByDefault() {
        assertFalse(retryPolicy.isRetryableForService(
                new SocketTimeoutException("Read timed out"),
                ModelServiceRegistry.ServiceType.chat));
    }

    @Test
    @DisplayName("RP-1277-002: chat 读超时（WebClientRequestException 包 Netty ReadTimeoutException，默认不重试）")
    void chatDoesNotRetryWrappedNettyReadTimeoutByDefault() {
        assertFalse(retryPolicy.isRetryableForService(
                wrappedReadTimeout(), ModelServiceRegistry.ServiceType.chat));
    }

    @Test
    @DisplayName("RP-1277-003: chat 读超时（java.util.concurrent.TimeoutException）默认不重试")
    void chatDoesNotRetryJdkTimeoutByDefault() {
        assertFalse(retryPolicy.isRetryableForService(
                new TimeoutException("timeout"),
                ModelServiceRegistry.ServiceType.chat));
    }

    @Test
    @DisplayName("RP-1277-004: embedding 读超时默认不重试")
    void embeddingDoesNotRetryReadTimeoutByDefault() {
        assertFalse(retryPolicy.isRetryableForService(
                new SocketTimeoutException("Read timed out"),
                ModelServiceRegistry.ServiceType.embedding));
        assertFalse(retryPolicy.isRetryableForService(
                wrappedReadTimeout(), ModelServiceRegistry.ServiceType.embedding));
    }

    // ==================== 建连失败：请求没写出去，仍可重试 ====================

    @Test
    @DisplayName("RP-1277-005: chat 连接被拒可以重试（请求没写出去）")
    void chatRetriesConnectFailure() {
        assertTrue(retryPolicy.isRetryableForService(
                new ConnectException("Connection refused"),
                ModelServiceRegistry.ServiceType.chat));
    }

    @Test
    @DisplayName("RP-1277-006: chat 被 WebClientRequestException 包装的连接被拒仍可重试（沿 cause 链）")
    void chatRetriesWrappedConnectFailure() {
        assertTrue(retryPolicy.isRetryableForService(
                wrappedConnectRefused(), ModelServiceRegistry.ServiceType.chat));
    }

    @Test
    @DisplayName("RP-1277-007: embedding 连接被拒可以重试")
    void embeddingRetriesConnectFailure() {
        assertTrue(retryPolicy.isRetryableForService(
                new ConnectException("Connection refused"),
                ModelServiceRegistry.ServiceType.embedding));
    }

    // ==================== 回归保护：#827 媒体类与 rerank 不受影响 ====================

    @Test
    @DisplayName("RP-1277-008: tts 读超时维持不重试（#827 回归保护）")
    void ttsStillDoesNotRetryReadTimeout() {
        assertFalse(retryPolicy.isRetryableForService(
                new SocketTimeoutException("Read timed out"),
                ModelServiceRegistry.ServiceType.tts));
    }

    @Test
    @DisplayName("RP-1277-009: rerank 读超时维持原行为可重试（#1277 只点名 chat / embeddings）")
    void rerankKeepsRetryingReadTimeout() {
        assertTrue(retryPolicy.isRetryableForService(
                new SocketTimeoutException("Read timed out"),
                ModelServiceRegistry.ServiceType.rerank));
    }

    @Test
    @DisplayName("RP-1277-010: chat 非超时的下游 5xx 仍可重试（读超时分支不误伤其它失败）")
    void chatStillRetriesServerError() {
        assertTrue(retryPolicy.isRetryableForService(
                new DownstreamServiceException("上游 503", HttpStatus.SERVICE_UNAVAILABLE),
                ModelServiceRegistry.ServiceType.chat));
    }

    // ==================== 开关 true：恢复旧行为 ====================

    @Test
    @DisplayName("RP-1277-011: 开关 true 时 chat 读超时恢复重试")
    void chatRetriesReadTimeoutWhenSwitchEnabled() {
        retryPolicy.setNonIdempotentTimeoutRetry(true);
        assertTrue(retryPolicy.isRetryableForService(
                wrappedReadTimeout(), ModelServiceRegistry.ServiceType.chat));
        assertTrue(retryPolicy.isRetryableForService(
                new SocketTimeoutException("Read timed out"),
                ModelServiceRegistry.ServiceType.chat));
    }

    @Test
    @DisplayName("RP-1277-012: 开关 true 时 embedding 读超时恢复重试")
    void embeddingRetriesReadTimeoutWhenSwitchEnabled() {
        retryPolicy.setNonIdempotentTimeoutRetry(true);
        assertTrue(retryPolicy.isRetryableForService(
                wrappedReadTimeout(), ModelServiceRegistry.ServiceType.embedding));
    }

    @Test
    @DisplayName("RP-1277-013: 开关 true 也放行不了 tts 读超时（媒体类保护优先于开关）")
    void ttsStillDoesNotRetryEvenWhenSwitchEnabled() {
        retryPolicy.setNonIdempotentTimeoutRetry(true);
        assertFalse(retryPolicy.isRetryableForService(
                new SocketTimeoutException("Read timed out"),
                ModelServiceRegistry.ServiceType.tts));
    }

    @Test
    @DisplayName("RP-1277-014: 开关两种取值下建连失败都可重试（开关不影响建连分支）")
    void connectFailureAlwaysRetryableRegardlessOfSwitch() {
        assertFalse(retryPolicy.isRetryableForService(
                wrappedReadTimeout(), ModelServiceRegistry.ServiceType.chat));
        assertTrue(retryPolicy.isRetryableForService(
                new ConnectException("Connection refused"),
                ModelServiceRegistry.ServiceType.chat));
        retryPolicy.setNonIdempotentTimeoutRetry(true);
        assertTrue(retryPolicy.isRetryableForService(
                new ConnectException("Connection refused"),
                ModelServiceRegistry.ServiceType.chat));
    }

    // ==================== 阶段判定辅助方法 ====================

    @Test
    @DisplayName("RP-1277-015: 响应读超时判定认 Netty / JDK 超时（含包装），不认建连失败与 5xx")
    void responseReadTimeoutClassification() {
        assertTrue(RetryPolicy.isResponseReadTimeout(wrappedReadTimeout()));
        assertTrue(RetryPolicy.isResponseReadTimeout(new SocketTimeoutException("Read timed out")));
        assertTrue(RetryPolicy.isResponseReadTimeout(new TimeoutException("timeout")));
        // Netty TimeoutException 构造器包私有，外部只能取得其子类单例
        assertTrue(RetryPolicy.isResponseReadTimeout(
                io.netty.handler.timeout.WriteTimeoutException.INSTANCE));
        assertFalse(RetryPolicy.isResponseReadTimeout(new ConnectException("Connection refused")));
        assertFalse(RetryPolicy.isResponseReadTimeout(
                new DownstreamServiceException("上游 502", HttpStatus.BAD_GATEWAY)));
        assertFalse(RetryPolicy.isResponseReadTimeout(new IllegalStateException("boom")));
    }
}
