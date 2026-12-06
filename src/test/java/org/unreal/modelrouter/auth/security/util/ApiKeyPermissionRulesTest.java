package org.unreal.modelrouter.auth.security.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.constants.ServiceTypeConstants;

/**
 * API Key 权限归一化规则（#1586）单元测试.
 *
 * @since 3.9.5
 */
@DisplayName("API Key 权限归一化（#1586）")
class ApiKeyPermissionRulesTest {

    @Test
    @DisplayName("非法权限值被丢弃，合法的服务类型按枚举权威值返回")
    void invalidValuesDropped() {
        final List<String> result = ApiKeyPermissionRules.normalize(
                new ArrayList<>(List.of("chat", "admin", "IMG_EDIT", "  embedding  ", "", "nope")));

        assertThat(result).containsExactly("chat", "imgEdit", "embedding");
    }

    @Test
    @DisplayName("遗留权限格式整表转为全部服务类型（与单条创建同口径）")
    void legacyFormatExpandsToAllServiceTypes() {
        final List<String> result = ApiKeyPermissionRules.normalize(List.of("ADMIN"));

        assertThat(result).containsExactlyInAnyOrderElementsOf(ServiceTypeConstants.getServiceTypeList());
    }

    @Test
    @DisplayName("null 与空列表原样返回")
    void nullAndEmptyPassThrough() {
        assertThat(ApiKeyPermissionRules.normalize(null)).isNull();
        assertThat(ApiKeyPermissionRules.normalize(List.of())).isEmpty();
    }
}
