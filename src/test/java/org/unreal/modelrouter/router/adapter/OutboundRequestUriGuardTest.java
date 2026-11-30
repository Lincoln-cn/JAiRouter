package org.unreal.modelrouter.router.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.SecurityException;
import org.springframework.http.HttpStatus;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * issue #1280 出站侧纵深防御：展开后的目标 URI 与 baseUrl 不同源必须拒绝出站。
 *
 * <p>展开方式与 WebClient 完全一致（同一个 {@code DefaultUriBuilderFactory}），
 * 断言判定的就是真实会发出的目标地址：绝对 URL path 会丢弃 baseUrl（已实测）。</p>
 */
@DisplayName("出站 URL 同源断言")
class OutboundRequestUriGuardTest {

    private static final String BASE = "http://127.0.0.1:8080";

    @Test
    @DisplayName("相对路径（/ 开头）→ 同源展开")
    void resolvesSlashRelativePath() {
        URI uri = OutboundRequestUriGuard.resolveSameOriginUri(BASE, "/v1/chat/completions");
        assertEquals("http://127.0.0.1:8080/v1/chat/completions", uri.toString());
    }

    @Test
    @DisplayName("相对路径（非 / 开头）→ 同源展开")
    void resolvesBareRelativePath() {
        URI uri = OutboundRequestUriGuard.resolveSameOriginUri(BASE, "v1/chat/completions");
        assertEquals("http://127.0.0.1:8080/v1/chat/completions", uri.toString());
    }

    @Test
    @DisplayName("null/空白 path → 同源展开为 baseUrl")
    void blankPathStaysSameOrigin() {
        assertEquals("http://127.0.0.1:8080",
                OutboundRequestUriGuard.resolveSameOriginUri(BASE, null).toString());
        assertEquals("http://127.0.0.1:8080",
                OutboundRequestUriGuard.resolveSameOriginUri(BASE, "  ").toString());
    }

    @Test
    @DisplayName("绝对 URL path 丢弃 baseUrl → SecurityException（400 + INVALID_BASE_URL）")
    void rejectsAbsoluteUrlPath() {
        SecurityException ex = assertThrows(SecurityException.class,
                () -> OutboundRequestUriGuard.resolveSameOriginUri(BASE,
                        "http://169.254.169.254/latest/meta-data/"));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getHttpStatus());
        assertEquals(ErrorCode.INVALID_BASE_URL.code(), ex.getErrorCode());
    }

    @Test
    @DisplayName("协议相对 path（//host/...）→ 拒绝")
    void rejectsProtocolRelativePath() {
        assertThrows(SecurityException.class,
                () -> OutboundRequestUriGuard.resolveSameOriginUri(BASE, "//169.254.169.254/x"));
    }

    @Test
    @DisplayName("跨 host（端口相同）→ 拒绝")
    void rejectsCrossHost() {
        assertThrows(SecurityException.class,
                () -> OutboundRequestUriGuard.resolveSameOriginUri(BASE, "http://evil.example.com:8080/x"));
    }

    @Test
    @DisplayName("跨端口（host 相同）→ 拒绝")
    void rejectsCrossPort() {
        assertThrows(SecurityException.class,
                () -> OutboundRequestUriGuard.resolveSameOriginUri(BASE, "http://127.0.0.1:9090/x"));
    }

    @Test
    @DisplayName("跨 scheme（host/port 相同）→ 拒绝")
    void rejectsCrossScheme() {
        assertThrows(SecurityException.class,
                () -> OutboundRequestUriGuard.resolveSameOriginUri(BASE, "https://127.0.0.1:8080/x"));
    }

    @Test
    @DisplayName("默认端口归一：http://host 与 http://host:80 同源")
    void normalizesDefaultPort() {
        URI uri = OutboundRequestUriGuard.resolveSameOriginUri("http://example.com", "http://example.com:80/x");
        assertEquals("http://example.com:80/x", uri.toString());
    }

    @Test
    @DisplayName("baseUrl 缺失 → IllegalArgumentException")
    void rejectsBlankBaseUrl() {
        assertThrows(IllegalArgumentException.class,
                () -> OutboundRequestUriGuard.resolveSameOriginUri(null, "/x"));
        assertThrows(IllegalArgumentException.class,
                () -> OutboundRequestUriGuard.resolveSameOriginUri("  ", "/x"));
    }
}
