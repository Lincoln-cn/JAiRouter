package org.unreal.modelrouter.auth.security.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 安全黑名单配置属性（issue #1342）。
 *
 * <p><b>IP 维度</b>：{@code ip-enforcement-enabled} 默认 {@code false}（只记录、不拦截，
 * 与历史行为完全一致）。开启后，<strong>认证成功</strong>的请求若来源 IP 在
 * {@code security_blacklist} 的 IP 名单（{@code blacklist_type=IP} 且状态 ACTIVE、未过期）中，
 * 将在进入路由之前被拒绝（HTTP 403），并记录一条审计事件。</p>
 *
 * <p><b>DEVICE 维度仅记录、不参与拦截</b>：当前没有可靠的设备标识来源（{@code X-Device-Id}
 * 之类的请求头可由客户端任意伪造），因此设备黑名单只做记录，不参与任何拦截判定
 * （{@code SecurityBlacklistService#isDeviceInBlacklist} 没有请求链路调用方）。</p>
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "jairouter.security.blacklist")
public class BlacklistConfig {

    /**
     * 是否启用 IP 黑名单请求拦截（默认 {@code false}：只记录、不拦截）。
     *
     * <p>开启后：来源 IP 在 IP 名单中的<strong>已认证</strong>请求在进入路由前被 403 拒绝，
     * 并记审计事件；未认证请求（匿名放行路径）不触发黑名单查询。判定结果有本地缓存
     * （60 秒），名单写入/删除会主动失效对应 IP 的缓存。</p>
     *
     * <p>注意：本开关只影响 <strong>IP</strong> 维度。DEVICE 维度仅记录、不参与拦截
     * （设备标识可伪造，见类 javadoc）。</p>
     */
    private boolean ipEnforcementEnabled = false;
}
