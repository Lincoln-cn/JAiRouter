package org.unreal.modelrouter.common.filter;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * 管理端静态资源的存在性开关（issue #1653 第 11 条）。
 *
 * <p>安全配置对 {@code /admin/**} 是匿名放行（前端 SPA 自己处理登录）。对纯 API
 * 部署或"不想对外暴露控制台"的部署来说，这个路径仍然可访问，能下载到前端包、也能
 * 通过指纹判断版本。默认行为保持可访问；设置
 * {@code jairouter.admin.console-enabled: false} 后本过滤器把 {@code /admin}
 * 与 {@code /admin/**} 一律返回 <b>404</b>（不用 403 —— 403 等于承认"这里有个受保护
 * 的控制台"，404 才是"什么都没部署"）。</p>
 *
 * <p>过滤器只在开关为 false 时注册，顺序放在最前，先于安全链与静态资源处理器。</p>
 */
@Component
@ConditionalOnProperty(name = "jairouter.admin.console-enabled", havingValue = "false")
public class AdminConsoleAvailabilityFilter implements WebFilter, Ordered {

    private static final String ADMIN_PREFIX = "/admin";

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final WebFilterChain chain) {
        final String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (path.equals(ADMIN_PREFIX) || path.startsWith(ADMIN_PREFIX + "/")) {
            exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
            return exchange.getResponse().setComplete();
        }
        return chain.filter(exchange);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
