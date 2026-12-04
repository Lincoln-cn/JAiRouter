package org.unreal.modelrouter.auth.security.quota;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #1434: {@link RedisCounterBackend#INCREMENT_WITH_LIMIT_SCRIPT} 的 Lua 正文
 * （含超限回滚与 {@code OVER} 返回标记）此前没有任何直接断言。
 *
 * <p>本契约测试把脚本文本视为与 Redis 侧行为合同的一部分直接断言
 * （超限标记字面量、回滚语句顺序、两路上限判定、未超限返回口径），
 * 不连接真实 Redis，保证 {@code mvn -o} 离线可跑（CI 有 Redis、本地没有）。
 */
class RedisCounterBackendScriptContractTest {

    @Test
    @DisplayName("#1434: 超限标记字面量与 OVER_MARKER 常量一致，且出现在脚本正文中")
    void overMarkerLiteralMatchesConstantInScript() {
        final String script = RedisCounterBackend.INCREMENT_WITH_LIMIT_SCRIPT;
        assertEquals("OVER", RedisCounterBackend.OVER_MARKER,
                "超限标记契约值：调用方以该串判定超限");
        assertTrue(script.contains("return '" + RedisCounterBackend.OVER_MARKER + "'"),
                "脚本必须以 return 'OVER' 返回超限标记，实际脚本：" + script);
    }

    @Test
    @DisplayName("#1434: 超限分支先回滚计数再返回标记（不留下已累加的计数）")
    void overLimitBranchRollsBackBeforeReturningMarker() {
        final String script = RedisCounterBackend.INCREMENT_WITH_LIMIT_SCRIPT;
        final int rollbackRequests = script.indexOf("-tonumber(ARGV[1])");
        final int rollbackTokens = script.indexOf("-tonumber(ARGV[2])");
        final int marker = script.indexOf("return 'OVER'");
        assertTrue(rollbackRequests > 0,
                "超限必须回滚请求计数（-tonumber(ARGV[1])），实际脚本：" + script);
        assertTrue(rollbackTokens > 0,
                "超限必须回滚 token 计数（-tonumber(ARGV[2])），实际脚本：" + script);
        assertTrue(marker > rollbackRequests && marker > rollbackTokens,
                "返回 'OVER' 必须在两处回滚之后，实际脚本：" + script);
    }

    @Test
    @DisplayName("#1434: 两路上限判定与未超限返回口径（req:tok）都在脚本内")
    void limitChecksAndWithinLimitReturnArePresent() {
        final String script = RedisCounterBackend.INCREMENT_WITH_LIMIT_SCRIPT;
        assertTrue(script.contains("requests > maxReq"),
                "请求上限判定必须保留，实际脚本：" + script);
        assertTrue(script.contains("tokens > maxTok"),
                "token 上限判定必须保留，实际脚本：" + script);
        assertTrue(script.contains("return requests .. ':' .. tokens"),
                "未超限返回须与 READ_SCRIPT 的 req:tok 口径一致，实际脚本：" + script);
    }
}
