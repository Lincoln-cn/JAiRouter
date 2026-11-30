package org.unreal.modelrouter.router.adapter;

import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.SecurityException;
import org.springframework.http.HttpStatus;
import org.springframework.web.util.DefaultUriBuilderFactory;

import java.net.URI;

/**
 * 出站请求 URL 同源断言（纵深防御，issue #1280）。
 *
 * <p>实例的 {@code path} 会与 {@code baseUrl} 一起拼成出站请求 URL。Spring 的 URI 构造在
 * path 是绝对 URL 时会忽略 baseUrl、直接把 path 当成目标地址（已实测：WebClient 与
 * {@link DefaultUriBuilderFactory} 在 {@code path = "http://169.254.169.254/..."} 时的展开结果
 * 完全丢弃 baseUrl），云元数据等被 {@code UrlSecurityValidator} 显式封禁的地址可借此绕过。</p>
 *
 * <p>写入侧已有 {@code InstancePathValidator} 拦截非法 path；本类是出站侧的第二道闸门：
 * 展开后的目标 URI 只要与 baseUrl 不同源（scheme + host + port 不一致）就拒绝出站，
 * 防止其他写入路径（直接改库、配置下发等）绕过写入侧校验后照常发请求。</p>
 *
 * <p>展开方式与 WebClient 完全一致（同一个 {@link DefaultUriBuilderFactory}），
 * 保证断言判定的就是真实会发出的目标地址。</p>
 */
public final class OutboundRequestUriGuard {

    private OutboundRequestUriGuard() {
    }

    /**
     * 按 WebClient 相同的展开规则展开 {@code baseUrl + path}，并断言展开结果与 baseUrl 同源。
     *
     * @param baseUrl 实例 baseUrl（出站请求的期望目标）
     * @param path    实例 path（相对路径；null/空白视为空路径）
     * @return 展开后与 baseUrl 同源的目标 URI，可直接交给 {@code WebClient.uri(...)}
     * @throws SecurityException            展开结果与 baseUrl 不同源（拒绝出站，400 + INVALID_BASE_URL）
     * @throws IllegalArgumentException     baseUrl 缺失，或 path 无法按 URI 规则展开
     */
    public static URI resolveSameOriginUri(final String baseUrl, final String path) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("出站同源断言需要非空 baseUrl");
        }
        final URI base = URI.create(baseUrl.trim());
        final URI expanded = new DefaultUriBuilderFactory(baseUrl.trim())
                .uriString(path == null ? "" : path)
                .build();
        if (!isSameOrigin(base, expanded)) {
            throw new SecurityException(
                    "实例 path 展开后与 baseUrl 不同源，拒绝出站请求: baseUrl=" + baseUrl
                            + ", path=" + path + ", 实际目标=" + expanded,
                    ErrorCode.INVALID_BASE_URL.code(),
                    HttpStatus.BAD_REQUEST);
        }
        return expanded;
    }

    /**
     * 同源判定：scheme + host + port 一致（host 忽略大小写，端口按 scheme 默认端口归一）。
     */
    private static boolean isSameOrigin(final URI base, final URI actual) {
        return eqIgnoreCase(base.getScheme(), actual.getScheme())
                && eqIgnoreCase(base.getHost(), actual.getHost())
                && effectivePort(base) == effectivePort(actual);
    }

    private static boolean eqIgnoreCase(final String a, final String b) {
        return a == null ? b == null : a.equalsIgnoreCase(b);
    }

    /**
     * 端口归一：{@code -1}（未显式指定）按 scheme 默认端口计，避免
     * {@code http://h} 与 {@code http://h:80} 被误判为不同源。
     */
    private static int effectivePort(final URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            return 80;
        }
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            return 443;
        }
        return -1;
    }
}
