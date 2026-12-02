package org.unreal.modelrouter.config.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.web.util.UriUtils;

/**
 * SPA (单页应用) 资源配置
 *
 * <p>将 /admin/** 路径下的所有请求转发到静态资源或 index.html，让 Vue Router 处理前端路由。
 * 使用高优先级 Order(-1) 确保在 Spring Security 之前处理请求。</p>
 *
 * <p>缓存策略（v3.8.x）：构建产物 {@code /admin/assets/**} 的文件名带内容哈希，内容变则名变，
 * 因此给一年期 immutable 缓存；{@code index.html} 与 SPA 兜底响应必须每次回源校验，
 * 否则发版后浏览器仍按旧 index.html 引用已删除的 chunk。此前全部资源都走框架默认的
 * {@code no-store}，带哈希的 3 个超 1MB chunk 每次刷新都要全量重下。</p>
 *
 * <p>构建产物缺失时返回 404 而不是回落 index.html：浏览器拿到 {@code text/html} 的 .js
 * 会因 MIME 不符拒绝执行，页面白屏且控制台只留一条含糊的报错。</p>
 */
@Slf4j
@Configuration
public class SpaWebFluxConfig {

    // v3.1: 原 apiPathForwardFilter（/v1/** -> /api/v1/** 路径改写）已移除。
    // 该改写会把 OpenAI 标准路径转发给 UniversalController，但改写后请求体在解码阶段已为空
    // （日志: DecodingException "No content to map due to end-of-input"），导致 /v1/chat/completions
    // 恒返回 400；同时它也使新增的 OpenAiNativeController 无法被路由到。
    // 现在 /v1/** 由 OpenAiNativeController 直接提供服务（原生 JSON/SSE，无 RouterResponse 包裹），
    // 安全策略仍由 SecurityConfiguration 的 /v1/** authenticated() 规则约束。

    /** 静态资源所在 classpath 目录标记：规范化后仍须位于其子树下（issue #1348）. */
    private static final String ADMIN_DIR_MARKER = "/static/admin";

    /** 点段检查最多逐层解码的次数（覆盖双重等多重编码，也避免病态字符串死磕）. */
    private static final int MAX_DECODE_ROUNDS = 4;

    /** 构建产物目录：其中文件名均带 Vite 生成的内容哈希. */
    private static final String BUILD_ASSET_PREFIX = "/admin/assets/";

    /** 带哈希产物的缓存期（与主流 SPA 部署口径一致）. */
    private static final Duration ASSET_CACHE_TTL = Duration.ofDays(365);

    /**
     * 配置 SPA 资源路由
     *
     * <p>处理 /admin 路径的请求：静态资源存在则按扩展名返回，否则回落 index.html
     * （让 Vue Router 处理前端路由）；但 /admin/assets/** 下缺失的资源直接 404。</p>
     *
     * @return SPA 路由
     */
    @Bean
    @Order(-1)
    public RouterFunction<ServerResponse> spaRouterFunction() {
        return RouterFunctions.route()
                // 处理 favicon.ico 请求，返回 204 No Content 避免认证异常
                .GET("/favicon.ico", request -> ServerResponse.noContent().build())
                .GET("/admin", request -> serveIndexHtml())
                .GET("/admin/**", request -> {
                    final String path = request.path();

                    // 点段必须在资源查找之前拒绝：/admin/** 在安全链上是 permitAll，
                    // 匿名请求携带 ../ 会让 ClassPathResource 拼出 static/admin/../..
                    // 命中 classpath 根上的 application.yml 等配置（issue #1348）。
                    if (hasDotSegment(path)) {
                        log.warn("拒绝含点段的 /admin 路径: {}", path);
                        return ServerResponse.notFound().build();
                    }

                    // 尝试加载对应的静态资源
                    final ClassPathResource resource = new ClassPathResource("static" + path);
                    if (resource.exists() && resource.isReadable()) {
                        // 兜底：ClassPathResource 只防越出 classpath 根，不防 classpath 内
                        // 横向移动；拿到 URL 后规范化，仍须落在 static/admin/ 子树下。
                        if (!isUnderAdminDirectory(resource)) {
                            log.warn("拒绝越出 static/admin 子树的资源路径: {}", path);
                            return ServerResponse.notFound().build();
                        }
                        return ServerResponse.ok()
                                .contentType(getContentType(path))
                                .cacheControl(cacheControlFor(path))
                                .body(Mono.just(resource), ClassPathResource.class);
                    }

                    // 构建产物缺失时不能伪装成 index.html（MIME 不符会让脚本被拒绝执行）。
                    // 这里必须留下具体路径：Micrometer 把 URI 归一成 /admin/**，聚合指标无法还原
                    // 是哪个 chunk 404，日志是唯一能把两者对上号的地方（issue #1079）。
                    if (isBuildAsset(path)) {
                        log.warn("构建产物不存在: {}（若来自仍开着的旧页面，刷新即可；"
                                + "若反复出现，说明前端引用了打包产物里不存在的文件）", path);
                        // notFound() 返回的是 HeadersBuilder（没有 contentType）；要带响应体必须用 status(...)
                        return ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(MediaType.TEXT_PLAIN)
                                .bodyValue("静态资源不存在: " + path);
                    }

                    return serveIndexHtml();
                })
                .build();
    }

    /**
     * 返回 SPA 入口页面（必须每次回源校验缓存）.
     *
     * @return index.html，缺失时为 404
     */
    private Mono<ServerResponse> serveIndexHtml() {
        final ClassPathResource indexHtml = new ClassPathResource("static/admin/index.html");
        if (!indexHtml.exists()) {
            return ServerResponse.notFound().build();
        }
        return ServerResponse.ok()
                .contentType(MediaType.TEXT_HTML)
                .cacheControl(CacheControl.noStore())
                .body(Mono.just(indexHtml), ClassPathResource.class);
    }

    /**
     * 判断是否为带内容哈希的构建产物.
     *
     * @param path 请求路径
     * @return {@code true} 表示位于构建产物目录
     */
    private boolean isBuildAsset(final String path) {
        return path.startsWith(BUILD_ASSET_PREFIX);
    }

    /**
     * 按路径给出缓存策略.
     *
     * @param path 请求路径
     * @return 构建产物为一年期 immutable，其余为 no-store
     */
    private CacheControl cacheControlFor(final String path) {
        return isBuildAsset(path)
                ? CacheControl.maxAge(ASSET_CACHE_TTL).cachePublic().immutable()
                : CacheControl.noStore();
    }

    /**
     * 根据文件扩展名获取 Content-Type
     *
     * @param path 请求路径
     * @return 对应媒体类型，未知扩展名按 HTML 处理（仅 SPA 兜底路径）
     */
    private MediaType getContentType(final String path) {
        String lowerPath = path.toLowerCase();

        if (lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs")) {
            return MediaType.parseMediaType("application/javascript");
        }
        if (lowerPath.endsWith(".css")) {
            return MediaType.parseMediaType("text/css");
        }
        if (lowerPath.endsWith(".html")) {
            return MediaType.TEXT_HTML;
        }
        if (lowerPath.endsWith(".json")) {
            return MediaType.APPLICATION_JSON;
        }
        if (lowerPath.endsWith(".xml")) {
            return MediaType.APPLICATION_XML;
        }
        if (lowerPath.endsWith(".svg")) {
            return MediaType.parseMediaType("image/svg+xml");
        }
        if (lowerPath.endsWith(".png")) {
            return MediaType.IMAGE_PNG;
        }
        if (lowerPath.endsWith(".jpg") || lowerPath.endsWith(".jpeg")) {
            return MediaType.IMAGE_JPEG;
        }
        if (lowerPath.endsWith(".gif")) {
            return MediaType.IMAGE_GIF;
        }
        if (lowerPath.endsWith(".ico")) {
            return MediaType.parseMediaType("image/x-icon");
        }
        if (lowerPath.endsWith(".woff") || lowerPath.endsWith(".woff2")) {
            return MediaType.parseMediaType("font/woff2");
        }
        if (lowerPath.endsWith(".ttf")) {
            return MediaType.parseMediaType("font/ttf");
        }

        // 默认返回 HTML
        return MediaType.TEXT_HTML;
    }

    /**
     * 判断请求路径是否含点段（{@code .} 或 {@code ..}）.
     *
     * <p>按原样与百分号解码后的形式各切一次（{@code %2e}/{@code %2f} 可拼出点段），
     * 并把 {@code \} 也当分隔符（{@link ClassPathResource} 内部会把 {@code \} 规范成
     * {@code /}）。路径以 {@code /} 开头，切分产生的空段直接跳过。</p>
     *
     * @param path 请求路径
     * @return {@code true} 表示存在点段，必须拒绝
     */
    private boolean hasDotSegment(final String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        // 逐层解码直到稳定：中间层（客户端/代理/WebTestClient 夹具）可能把 % 再编码成
        // %25，形成双重编码的点段（%252f）。每层都切段检查，最多 MAX_DECODE_ROUNDS 层。
        String candidate = path;
        for (int round = 0; round < MAX_DECODE_ROUNDS; round++) {
            if (containsDotSegment(candidate)) {
                return true;
            }
            final String decoded;
            try {
                decoded = UriUtils.decode(candidate, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                // 非法百分号序列：无法再解码出新内容，而 ClassPathResource 本身不做
                // 解码，不会由此形成穿越，按当前（已检查过的）结果继续。
                return false;
            }
            if (decoded.equals(candidate)) {
                return false;
            }
            candidate = decoded;
        }
        return containsDotSegment(candidate);
    }

    /**
     * 按 {@code /} 切段查找点段（空段跳过）.
     *
     * @param path 待检查路径
     * @return {@code true} 表示含 {@code .} 或 {@code ..} 段
     */
    private boolean containsDotSegment(final String path) {
        for (final String segment : path.replace('\\', '/').split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (".".equals(segment) || "..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 兜底校验：资源 URL 规范化后仍位于 classpath 的 {@code static/admin/} 子树下.
     *
     * <p>判据用「规范化后仍含 {@code /static/admin} 标记」而不是逐个 classpath 根做绝对
     * 前缀比较：classpath 可能有多根（test-classes、BOOT-INF/classes、目录部署），
     * 绝对前缀在多根并存或 base 目录 URL 解析不到时会误杀正常资源；而越界结果
     * （application.yml、config/** 等）规范化后不再含该标记，一律拒绝。</p>
     *
     * @param resource 已通过 exists/isReadable 的资源
     * @return {@code true} 表示仍在 static/admin 子树下
     */
    private boolean isUnderAdminDirectory(final ClassPathResource resource) {
        final URL url;
        try {
            url = resource.getURL();
        } catch (IOException ex) {
            log.warn("无法解析静态资源 URL，按越界拒绝: {}", ex.toString());
            return false;
        }
        final String normalized;
        try {
            normalized = url.toURI().normalize().toString();
        } catch (URISyntaxException ex) {
            // URL 含空格等无法直接转 URI 的字符：退回标记判据
            return url.toString().contains(ADMIN_DIR_MARKER);
        }
        return normalized.contains(ADMIN_DIR_MARKER);
    }
}
