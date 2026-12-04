package org.unreal.modelrouter.monitor.callhistory.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 摘要列正则遮蔽规则测试（issue #1414）。
 *
 * <p>每条正则形态（手机号 / 身份证 / sk- 密钥 / Bearer Token / 邮箱）至少一条正向遮蔽断言，
 * 附「无敏感内容不改写」与空值安全断言。</p>
 */
@DisplayName("SummarySanitizer 摘要遮蔽规则测试 (#1414)")
class SummarySanitizerTest {

    @Test
    @DisplayName("手机号被遮蔽")
    void phoneIsRedacted() {
        String result = SummarySanitizer.sanitize("联系人电话 13800138000，住址北京");

        assertFalse(result.contains("13800138000"), "手机号不得出现在遮蔽结果中: " + result);
        assertTrue(result.contains("[REDACTED:phone]"), "应留下手机号占位: " + result);
        assertTrue(result.contains("联系人电话"), "非敏感上下文应保留: " + result);
    }

    @Test
    @DisplayName("18 位身份证被遮蔽（不被拆成 11 位手机号段）")
    void idCardIsRedactedWhole() {
        String result = SummarySanitizer.sanitize("证件号 110101199001011234 已登记");

        assertFalse(result.contains("110101199001011234"), "身份证不得出现: " + result);
        assertFalse(result.contains("110101199001011"), "身份证不得被拆段残留: " + result);
        assertTrue(result.contains("[REDACTED:idcard]"), "应留下身份证占位: " + result);
    }

    @Test
    @DisplayName("sk- 开头的密钥被遮蔽")
    void skTokenIsRedacted() {
        String result = SummarySanitizer.sanitize("{\"apiKey\":\"sk-A1b2C3d4E5f6G7h8I9j0\"}");

        assertFalse(result.contains("sk-A1b2C3d4E5f6G7h8I9j0"), "密钥不得出现: " + result);
        assertTrue(result.contains("[REDACTED:token]"), "应留下 Token 占位: " + result);
    }

    @Test
    @DisplayName("Bearer Token 被遮蔽（大小写不敏感，不拆残邮箱形态）")
    void bearerTokenIsRedacted() {
        String upper = SummarySanitizer.sanitize("Authorization: Bearer abc.def-123");
        assertFalse(upper.contains("abc.def-123"), "Bearer Token 不得出现: " + upper);
        assertTrue(upper.contains("[REDACTED:token]"), "应留下 Token 占位: " + upper);

        String lower = SummarySanitizer.sanitize("authorization: bearer xyz987");
        assertFalse(lower.contains("xyz987"), "小写 bearer 同样遮蔽: " + lower);
    }

    @Test
    @DisplayName("邮箱被遮蔽（含长数字本地部分时不被拆成身份证占位）")
    void emailIsRedacted() {
        String result = SummarySanitizer.sanitize("123456789012345678@example.com 与 zhangsan@example.com");

        assertFalse(result.contains("zhangsan@example.com"), "邮箱不得出现: " + result);
        assertFalse(result.contains("@example.com"), "邮箱残形不得出现: " + result);
        assertTrue(result.contains("[REDACTED:email]"), "应留下邮箱占位: " + result);
    }

    @Test
    @DisplayName("无敏感内容时原文返回（不误伤）")
    void plainTextUnchanged() {
        String text = "{\"model\":\"gpt-4\",\"prompt\":\"介绍一下产品功能\"}";
        assertEquals(text, SummarySanitizer.sanitize(text));
    }

    @Test
    @DisplayName("null / 空串安全")
    void nullAndEmptySafe() {
        assertNull(SummarySanitizer.sanitize(null));
        assertEquals("", SummarySanitizer.sanitize(""));
    }
}
