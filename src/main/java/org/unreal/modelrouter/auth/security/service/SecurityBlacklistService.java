package org.unreal.modelrouter.auth.security.service;

import org.springframework.data.domain.Page;
import org.unreal.modelrouter.common.dto.AddBlacklistRequest;
import org.unreal.modelrouter.common.dto.BlacklistEntryDTO;
import org.unreal.modelrouter.common.dto.BlacklistStatsDTO;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistType;

/**
 * 统一安全黑名单服务接口
 *
 * <p><b>各维度的参与拦截情况（issue #1342）</b>：</p>
 * <ul>
 *   <li><b>IP 维度参与拦截</b>：由 {@code IpBlacklistEnforcementFilter} 在请求链路上调用
 *       {@link #isIpInBlacklist(String)}；拦截行为受配置开关
 *       {@code jairouter.security.blacklist.ip-enforcement-enabled} 控制，默认关闭
 *       （只记录、不拦截，与历史行为一致）。</li>
 *   <li><b>DEVICE 维度仅记录、不参与拦截</b>：当前没有可靠的设备标识来源
 *       （{@code X-Device-Id} 之类的请求头可由客户端任意伪造），因此
 *       {@link #isDeviceInBlacklist(String)} 只被管理侧/查询使用，不参与任何拦截判定。</li>
 *   <li><b>TOKEN 维度不在本接口</b>：新增 `TOKEN` 条目会被拒绝（issue #1863），令牌封禁请走
 *       {@code JwtBlacklistService} 另一套机制（{@code /api/auth/jwt/revoke}）；历史 `TOKEN`
 *       台账行仍可查询/移除。</li>
 * </ul>
 */
public interface SecurityBlacklistService {

    /**
     * 添加到黑名单
     *
     * <p>issue #1863：{@code TOKEN} 类型不在本台账管理范围，传入时抛
     * {@link IllegalArgumentException}。</p>
     */
    BlacklistEntryDTO addToBlacklist(AddBlacklistRequest request, String addedBy);

    /**
     * 从黑名单移除
     */
    boolean removeFromBlacklist(Long id);

    /**
     * 从黑名单移除（根据类型和目标值）
     */
    boolean removeFromBlacklist(BlacklistType type, String targetValue);

    /**
     * 检查是否在黑名单中
     */
    boolean isInBlacklist(BlacklistType type, String targetValue);

    /**
     * 检查Token哈希是否在黑名单中
     */
    boolean isTokenHashInBlacklist(String tokenHash);

    /**
     * 检查IP是否在黑名单中
     *
     * <p>issue #1342：这是 IP 黑名单参与请求拦截的唯一判定点（由
     * {@code IpBlacklistEnforcementFilter} 调用）。实现侧带本地缓存（60 秒），
     * 名单写入/删除时主动失效对应 IP。</p>
     */
    boolean isIpInBlacklist(String ipAddress);

    /**
     * 检查设备是否在黑名单中
     *
     * <p><b>仅记录、不参与拦截</b>（issue #1342）：设备标识（{@code X-Device-Id} 之类请求头）
     * 可由客户端任意伪造，因此该维度只做记录，没有请求链路调用方。</p>
     */
    boolean isDeviceInBlacklist(String deviceIdentifier);

    /**
     * 获取黑名单条目详情
     */
    BlacklistEntryDTO getBlacklistEntry(Long id);

    /**
     * 分页查询黑名单
     */
    Page<BlacklistEntryDTO> getBlacklistPage(BlacklistType type, String status, int page, int size);

    /**
     * 获取黑名单统计信息
     */
    BlacklistStatsDTO getBlacklistStats();

    /**
     * 清理过期条目
     */
    int cleanupExpiredEntries();

    /**
     * 批量添加到黑名单
     */
    int batchAddToBlacklist(Iterable<AddBlacklistRequest> requests, String addedBy);
}
