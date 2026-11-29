package org.unreal.modelrouter.router.adapter.request;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * 非流式请求的总时长上限（issue #1260）。
 *
 * <p>此前非流式链路只有 {@code jairouter.webclient.response-timeout-seconds}（默认 60 秒），
 * 那是 Reactor Netty 的「相邻两次网络读」上限，不是总时长 —— 上游每 59 秒吐 1 个字节，
 * 请求就能一直挂着，占着连接池 slot 与工作线程。本组用例守住新加的
 * {@link NonStreamingRequestProcessor#applyTotalTimeout(Mono)}。</p>
 */
class NonStreamingTotalTimeoutTest {

    /** 构造只需要四个依赖，applyTotalTimeout 一个都不用，故传 null 即可。 */
    private NonStreamingRequestProcessor newProcessor(final long totalTimeoutSeconds) {
        final NonStreamingRequestProcessor processor =
                new NonStreamingRequestProcessor(null, null, null, null);
        ReflectionTestUtils.setField(processor, "totalTimeoutSeconds", totalTimeoutSeconds);
        return processor;
    }

    private static boolean hasTimeoutCause(final Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof TimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    @Test
    @DisplayName("TMO-1260-001 上游永不返回时，总时长上限必须主动终止请求")
    void neverCompletingDownstreamIsTerminated() {
        final NonStreamingRequestProcessor processor = newProcessor(1L);

        final Mono<? extends ResponseEntity<?>> guarded = processor.applyTotalTimeout(Mono.never());

        final long startedAt = System.nanoTime();
        // block 的超时给到 10 秒：若处理器那 1 秒没生效，用它来兜底并暴露问题。
        final Throwable error = assertThrows(Throwable.class,
                () -> guarded.block(Duration.ofSeconds(10)));
        final long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        assertTrue(hasTimeoutCause(error),
                "应以 TimeoutException 结束（这样 ReactiveGlobalExceptionHandler 才映射成 504），实际：" + error);
        assertTrue(elapsedMillis < 5_000L,
                "应在处理器设定的 1 秒左右结束，而不是等到 block 的 10 秒兜底，实际耗时 " + elapsedMillis + "ms");
    }

    @Test
    @DisplayName("TMO-1260-002 正常返回时不应被超时打断")
    void fastResponsePassesThrough() {
        final NonStreamingRequestProcessor processor = newProcessor(600L);
        final Mono<ResponseEntity<String>> source = Mono.just(ResponseEntity.ok("ok"));

        StepVerifier.create(processor.applyTotalTimeout(source))
                .expectNextMatches(response -> "ok".equals(response.getBody()))
                .verifyComplete();
    }

    @Test
    @DisplayName("TMO-1260-003 配成 0 或负数表示不设上限（原样返回，不套 timeout）")
    void nonPositiveDisablesTheGuard() {
        final Mono<ResponseEntity<String>> source = Mono.just(ResponseEntity.ok("ok"));

        assertSame(source, newProcessor(0L).applyTotalTimeout(source),
                "total-timeout-seconds=0 时应原样返回，不额外套 timeout");
        assertSame(source, newProcessor(-1L).applyTotalTimeout(source),
                "负数同样表示禁用");
    }

    @Test
    @DisplayName("TMO-1260-004 默认值必须是 600 秒（不是 60）")
    void defaultIsTenMinutes() {
        final NonStreamingRequestProcessor processor = new NonStreamingRequestProcessor(null, null, null, null);
        final Object defaultValue = ReflectionTestUtils.getField(processor, "totalTimeoutSeconds");

        assertNotNull(defaultValue);
        assertTrue(((Long) defaultValue) >= 300L,
                "非流式生成长文本 3~5 分钟属正常场景，默认上限不能压到读间隔的 60 秒，实际 " + defaultValue);
    }
}
