package org.unreal.modelrouter.router.cache;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.event.ConfigSyncEvent;

/**
 * 实例/服务配置刷新时失效响应缓存（issue #1654 第 1 条）。
 *
 * <p>响应缓存的键只含「服务类型 + 模型名 + 请求内容」，不含上游权重版本或实例身份。
 * 上游换权重、换实例地址（{@link org.unreal.modelrouter.config.core.InstanceConfigService#refreshRuntimeConfig()}
 * 会发布 {@link ConfigSyncEvent}）之后，旧条目仍会在 TTL 内被回放，调用方拿到的是
 * 变更前模型生成的答案。</p>
 *
 * <p>这里在收到配置刷新事件时整体失效响应缓存：缓存是纯优化，清空的代价远小于
 * 「把旧上游的输出当作新配置的结果返回」。仅当响应缓存启用时才执行
 * （{@link ResponseCacheService#invalidateAll()} 自身也会在禁用时 no-op）。</p>
 *
 * @author JAiRouter Team
 * @since 3.15.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResponseCacheConfigRefreshInvalidator {

    private final ResponseCacheService responseCacheService;

    /**
     * 处理配置同步事件。
     *
     * <p>处理 {@code REFRESH}、{@code ROLLBACK} 与 {@code INSTANCE_UPDATE}：实例/模型
     * 配置变化会改变上游输出（模型名、权重、参数），旧条目继续回放会让调用方在 TTL 内
     * 拿到过期内容。{@code MIGRATE} 只动存储位置，不影响已经返回给客户端的内容。</p>
     *
     * @param event 配置同步事件
     */
    @EventListener
    public void onConfigSync(final ConfigSyncEvent event) {
        if (event == null) {
            return;
        }
        if (!event.isRefresh() && !event.isRollback() && !event.isInstanceUpdate()) {
            return;
        }
        try {
            final boolean executed = responseCacheService.invalidateAll();
            if (executed) {
                log.info("配置同步事件 {} 触发响应缓存整体失效（避免旧上游输出在 TTL 内被回放）",
                        event.syncType());
            } else {
                log.debug("配置同步事件 {} 到达，但响应缓存未启用，跳过失效", event.syncType());
            }
        } catch (RuntimeException e) {
            // 失效失败不能阻断配置刷新本身：缓存条目的 TTL 仍会兜底
            log.warn("配置同步事件 {} 触发响应缓存失效失败（TTL 兜底）: {}",
                    event.syncType(), e.getMessage());
        }
    }
}
