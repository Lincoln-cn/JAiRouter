package org.unreal.modelrouter.auth.security.util;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.common.constants.ServiceTypeConstants;

/**
 * API Key 权限值的统一归一化规则（#1586）.
 *
 * <p>单条创建（{@code ApiKeyService#validatePermissions}）与批量导入（{@code ApiKeyBatchService}）
 * 必须用同一份规则：权限值只接受服务类型，别名按枚举权威值存库（{@code imgGen} / {@code imgEdit}
 * 是驼峰，不能被转成小写），遗留格式（read/write/delete/admin）按「全部服务类型」处理，
 * 其余值一律丢弃并告警。</p>
 *
 * <p>之所以放在静态工具类而不是互相注入：{@code ApiKeyService} 已经依赖 {@code ApiKeyBatchService}，
 * 反向注入会形成循环依赖。</p>
 *
 * @since 3.9.5
 */
public final class ApiKeyPermissionRules {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyPermissionRules.class);

    private ApiKeyPermissionRules() {
    }

    /**
     * 归一化权限列表.
     *
     * @param permissions 原始权限列表，可为 {@code null}
     * @return 归一化后的权限列表；入参为 {@code null} 时返回 {@code null}（与旧实现保持一致）
     */
    public static List<String> normalize(final List<String> permissions) {
        if (permissions == null || permissions.isEmpty()) {
            return permissions;
        }
        final List<String> validPermissions = new ArrayList<>();
        for (String permission : permissions) {
            if (permission == null || permission.trim().isEmpty()) {
                continue;
            }
            final String trimmedPermission = permission.trim();
            if (ServiceTypeConstants.isValidServiceType(trimmedPermission)) {
                validPermissions.add(ServiceTypeConstants.toServiceType(trimmedPermission).getValue());
            } else if (isLegacyPermission(trimmedPermission.toLowerCase())) {
                log.warn("检测到旧权限格式 '{}'，将自动转换为全部服务类型权限。"
                        + "请更新 API Key 权限配置为服务类型（chat, embedding, rerank, tts, stt, imgGen, imgEdit）",
                        permission);
                return new ArrayList<>(ServiceTypeConstants.getServiceTypeList());
            } else {
                log.warn("忽略无效的权限值: {}", permission);
            }
        }
        return validPermissions;
    }

    private static boolean isLegacyPermission(final String permission) {
        return "read".equals(permission)
                || "write".equals(permission)
                || "delete".equals(permission)
                || "admin".equals(permission);
    }
}
