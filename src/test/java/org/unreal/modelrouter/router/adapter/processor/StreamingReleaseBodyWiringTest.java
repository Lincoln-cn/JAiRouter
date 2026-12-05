package org.unreal.modelrouter.router.adapter.processor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 流式错误分支的响应体释放（#1449）.
 *
 * <p>WebClient 在 {@code onStatus} 里直接抛错而不释放 body 时，连接不会归还会话池；
 * 上游连续 4xx/5xx 会耗尽连接。v1 面原本就调用 {@code releaseBody()}，legacy 面漏了，
 * 这里用源码结构守卫把「每个错误分支都必须释放」固定下来。</p>
 */
@DisplayName("流式错误分支必须释放上游响应体（#1449）")
class StreamingReleaseBodyWiringTest {

    private static final Path SOURCE = Path.of(
            "src/main/java/org/unreal/modelrouter/router/adapter/processor/StreamingRequestProcessor.java");

    @Test
    @DisplayName("三个 onStatus 错误分支都调用 releaseBody()")
    void everyErrorBranchReleasesBody() throws IOException {
        final String source = Files.readString(SOURCE, StandardCharsets.UTF_8);

        assertThat(source).isNotNull();
        for (final String marker : List.of(
                "onStatus(HttpStatusCode::isError",
                "onStatus(HttpStatusCode::is5xxServerError",
                "onStatus(HttpStatusCode::is4xxClientError")) {
            final int index = source.indexOf(marker);
            assertThat(index).as("缺少错误分支: %s", marker).isGreaterThanOrEqualTo(0);
            final String window = source.substring(index, Math.min(source.length(), index + 400));
            assertThat(window).as("%s 必须先释放上游响应体再抛错", marker).contains("releaseBody()");
        }
    }
}
