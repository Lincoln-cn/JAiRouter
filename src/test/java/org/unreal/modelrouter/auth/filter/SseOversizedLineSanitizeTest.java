package org.unreal.modelrouter.auth.filter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.unreal.modelrouter.auth.sanitization.SanitizationService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 超长单行的脱敏覆盖（issue #1291(b)）。
 *
 * <p>旧行为：单行超过 {@code maxBufferedBytes}（{@code maxLineBytes}）时整行直通不脱敏，
 * 只告警一次 —— 超长行里前半段垫的垃圾就能让全行的 PII 逃过脱敏。</p>
 *
 * <p>新行为：超长行按<b>可断点</b>（JSON 字符串字面量之外）切片逐段脱敏；只有「超长
 * 字符串值内」无法断开的部分直通并记 warn（值闭合后恢复脱敏）—— 结构部分一律照常脱敏。</p>
 */
class SseOversizedLineSanitizeTest {

    private static final DefaultDataBufferFactory FACTORY = new DefaultDataBufferFactory();

    private final SanitizationService sanitizationService = mock(SanitizationService.class);

    /**
     * 超长行的「值外」部分仍被脱敏（旧行为=整行直通，手机明文直接穿过去）。
     */
    @Test
    void oversizedLineStructurePartStillSanitized() {
        final List<String> warnings = new ArrayList<>();
        final String line = "data: {\"pad\":\"" + "x".repeat(3000) + "\",\"phone\":\"13800000000\"}\n\n";
        final String output = run(sanitizer(1024, warnings), line);
        assertThat(output).contains("***********");
        assertThat(output).doesNotContain("13800000000");
        assertThat(warnings).anySatisfy(w -> assertThat(w).contains("超过上限"));
    }

    /**
     * 超长单个字符串值内无法断开：值内直通 + warn（不静默、不误改 JSON 结构）。
     */
    @Test
    void oversizedStringValuePassesThroughWithWarn() {
        final List<String> warnings = new ArrayList<>();
        final String line = "data: {\"big\":\"" + "y".repeat(5000) + "\"}\n\n";
        final String output = run(sanitizer(1024, warnings), line);
        assertThat(output).isEqualTo(line);
        assertThat(warnings).anySatisfy(w -> assertThat(w).contains("超过上限"));
    }

    /**
     * 短行行为不变（回归）：照常脱敏、不产生超限告警。
     */
    @Test
    void shortLineBehaviorUnchanged() {
        final List<String> warnings = new ArrayList<>();
        final String line = "data: {\"phone\":\"13800000000\"}\n\n";
        final String output = run(sanitizer(4096, warnings), line);
        assertThat(output).contains("***********");
        assertThat(output).doesNotContain("13800000000");
        assertThat(warnings).isEmpty();
    }

    private SseResponseSanitizer sanitizer(final int maxLineBytes, final List<String> warnings) {
        when(sanitizationService.sanitizeResponse(anyString(), eq("application/json")))
                .thenAnswer(inv -> Mono.just(((String) inv.getArgument(0)).replace("13800000000", "***********")));
        return new SseResponseSanitizer(sanitizationService, FACTORY, maxLineBytes, warnings::add);
    }

    private static Flux<DataBuffer> buffers(final String chunk) {
        return Flux.just(FACTORY.wrap(chunk.getBytes(StandardCharsets.UTF_8)));
    }

    private static String run(final SseResponseSanitizer sanitizer, final String chunk) {
        final StringBuilder sb = new StringBuilder();
        sanitizer.sanitize(buffers(chunk))
                .doOnNext(buffer -> sb.append(buffer.toString(StandardCharsets.UTF_8)))
                .blockLast();
        return sb.toString();
    }
}
