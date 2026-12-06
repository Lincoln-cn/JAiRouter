package org.unreal.modelrouter.router.checker;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.unreal.modelrouter.common.util.UrlSecurityValidator;

/**
 * HTTP 探活（v3.5.4，#650）。
 *
 * <p>TCP 只能证明端口能连上：进程僵死、鉴权配置错、上游 5xx 都仍会被判「健康」。
 * 开启 {@code jairouter.health-check.mode=http} 后会真正请求一次实例路径，
 * 判定规则是「能拿到响应且状态码 &lt; 500」——4xx 说明网关链路是通的（鉴权/参数问题不是实例可用性问题），
 * 其中 404 / 405 也算健康（端点不存在或方法不允许，但进程在处理请求），5xx 与连接/超时才判不健康。</p>
 *
 * <p>#833 起该模式成为默认：默认请求 {@code /v1/models}，可用
 * {@code jairouter.health-check.http-path} 改成上游自己的健康端点。</p>
 *
 * @since v3.5.4
 */
public class HttpHealthProbe {

    static {
        // #1595：健康检查需要「先解析、再按解析结果连接」以消除 TOCTOU；
        // java.net.http 默认禁止显式设置 Host 头，这里放开（仅本属性、仅影响 java.net.http）。
        String current = System.getProperty("jdk.httpclient.allowRestrictedHeaders");
        if (current == null || current.isBlank()) {
            System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
        } else if (!current.toLowerCase(java.util.Locale.ROOT).contains("host")) {
            System.setProperty("jdk.httpclient.allowRestrictedHeaders", current + ",host");
        }
    }

    /**
     * 一次探活的结果。
     *
     * @param healthy 是否健康
     * @param detail  写进日志/数据库错误字段的说明
     */
    public record Result(boolean healthy, String detail) {
    }

    private final HttpClient client;

    public HttpHealthProbe(final int timeoutMs) {
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 对 {@code baseUrl + path} 发起一次 GET。
     */
    public Result probe(final String baseUrl, final String path, final int timeoutMs) {
        // #1519：探活同样会对外发起请求，必须与业务出站共用同一套危险地址判据，
        // 否则可以借健康检查把请求打到云元数据（169.254.169.254 / fd00:ec2::/64）等受保护地址。
        URI target = join(baseUrl, path);
        FinalTarget resolved = resolveTarget(target);
        if (resolved.blocked() != null) {
            return new Result(false, "探活目标命中受保护地址: " + resolved.blocked());
        }
        HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(resolved.requestUri())
                    .timeout(Duration.ofMillis(timeoutMs))
                    .GET();
            if (resolved.hostHeader() != null) {
                builder.header("Host", resolved.hostHeader());
            }
            request = builder.build();
        } catch (IllegalArgumentException e) {
            return new Result(false, "无效的 base-url: " + baseUrl);
        }

        try {
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            int status = response.statusCode();
            if (status < 500) {
                return new Result(true, "HTTP " + status);
            }
            return new Result(false, "HTTP " + status);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, "HTTP 探活被中断");
        } catch (IOException | RuntimeException e) {
            // #604：只捕获可预期的失败（连接被拒 / 超时 / 协议错），其余异常继续冒泡
            return new Result(false, "HTTP 探活失败: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()));
        }
    }

    /**
     * 解析探活目标的主机名，返回其中命中的危险地址（链路本地 / 云元数据网段），未命中返回 null。
     *
     * @param uri 完整探活 URI
     * @return 危险地址的字面量，空表示放行
     */
    static String findBlockedAddress(final URI uri) {
        return resolveTarget(uri).blocked();
    }

    /**
     * 解析并构造真正用于连接的地址（#1595）。
     *
     * <p>健康检查原先「校验时解析一次、连接时再解析一次」，攻击者控制的 DNS 可在两次解析之间
     * 返回内网地址（DNS rebinding）。这里把解析结果直接用作连接目标：http 场景把 URI 的 host
     * 换成已校验的 IP 字面量，并把原始 authority 放进 Host 头；https 因 SNI 与证书校验绑定主机名，
     * 只能沿用原逻辑（残余窗口记录在 #1595）。</p>
     *
     * @param uri 原始探活 URI
     * @return 连接目标、Host 头与命中的危险地址
     */
    static FinalTarget resolveTarget(final URI uri) {
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return new FinalTarget(uri, null, null);
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            // 解析失败交给后续连接阶段报错，避免在这里把「DNS 抖动」误判为攻击
            return new FinalTarget(uri, null, null);
        }
        for (InetAddress address : addresses) {
            if (UrlSecurityValidator.isDangerousResolvedAddress(address)) {
                return new FinalTarget(uri, null, address.getHostAddress());
            }
        }
        if (!shouldConnectDirectly(uri, addresses.length)) {
            return new FinalTarget(uri, null, null);
        }
        URI direct = directUri(uri, addresses[0]);
        String authority = uri.getRawAuthority() == null ? host : uri.getRawAuthority();
        return new FinalTarget(direct, authority, null);
    }

    /**
     * 判断能否按「已解析地址」直连：仅 http 且解析出地址时可行。
     *
     * @param uri         原始探活 URI
     * @param addressCount 解析出的地址数量
     * @return 是否可按地址直连
     */
    static boolean shouldConnectDirectly(final URI uri, final int addressCount) {
        return addressCount > 0 && "http".equalsIgnoreCase(uri.getScheme());
    }

    /**
     * 用已校验的地址替换 URI 的主机部分，保留端口、路径与查询串。
     *
     * @param uri     原始探活 URI
     * @param address 已校验地址
     * @return 直连 URI
     */
    static URI directUri(final URI uri, final InetAddress address) {
        int port = uri.getPort();
        return URI.create("http://" + address.getHostAddress()
                + (port < 0 ? "" : ":" + port)
                + (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
    }

    /**
     * 一次探活的连接目标。
     *
     * @param requestUri 实际请求的 URI
     * @param hostHeader 需要显式发送的 Host 头（直连时保留原始 authority），否则 null
     * @param blocked    命中的受保护地址，null 表示未命中
     */
    record FinalTarget(URI requestUri, String hostHeader, String blocked) {
    }

    static URI join(final String baseUrl, final String path) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (path == null || path.isBlank()) {
            return URI.create(base);
        }
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        return URI.create(base + normalizedPath);
    }
}
