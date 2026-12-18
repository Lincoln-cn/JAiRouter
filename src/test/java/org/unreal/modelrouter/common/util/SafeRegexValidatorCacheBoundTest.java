package org.unreal.modelrouter.common.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1970：{@link SafeRegexValidator} 的静态编译缓存必须有固定上限。
 *
 * <p>规则引擎自己的局部缓存已经限制为 256 条（#1267），但其下游仍把每个
 * 合法表达式写入静态 {@code CACHE}；这里直接观察该缓存，防止再次退化为只增不减。</p>
 */
@DisplayName("#1970 SafeRegexValidator 全局编译缓存上限")
class SafeRegexValidatorCacheBoundTest {

    private static final int EXPECTED_MAX_CACHE_SIZE = 256;

    @BeforeEach
    @AfterEach
    void clearStaticCache() {
        cache().clear();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Pattern> cache() {
        try {
            final Field field = SafeRegexValidator.class.getDeclaredField("CACHE");
            field.setAccessible(true);
            return (Map<String, Pattern>) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("SafeRegexValidator.CACHE 应存在可观测的静态缓存", e);
        }
    }

    @Test
    @DisplayName("CACHE-1970-001 两个编译入口写入大量不同表达式后缓存仍有界")
    void distinctPatternsDoNotGrowCacheWithoutBound() {
        for (int i = 0; i < 300; i++) {
            final String pattern = "^audit-1970-or-" + i + "$";
            final Pattern compiled = SafeRegexValidator.compileOrNull(pattern);
            assertNotNull(compiled, pattern + " 应为合法表达式");
            assertTrue(compiled.matcher("audit-1970-or-" + i).matches());
        }
        for (int i = 0; i < 300; i++) {
            final String pattern = "^audit-1970-user-" + i + "$";
            final Pattern compiled = SafeRegexValidator.compileUserPattern(pattern);
            assertTrue(compiled.matcher("audit-1970-user-" + i).matches());
        }

        assertTrue(cache().size() <= EXPECTED_MAX_CACHE_SIZE,
                "不同表达式的历史条目不应无限驻留，实际缓存条目数=" + cache().size());
    }

    @Test
    @DisplayName("CACHE-1970-002 相同表达式的两个编译入口仍复用同一个 Pattern")
    void samePatternStillReusesCompiledInstance() {
        final Pattern userCompiled = SafeRegexValidator.compileUserPattern("^audit-1970-same$");
        final Pattern nullSafeCompiled = SafeRegexValidator.compileOrNull("^audit-1970-same$");

        assertSame(userCompiled, nullSafeCompiled);
        assertEquals(1, cache().size());
        assertTrue(nullSafeCompiled.matcher("audit-1970-same").matches());
    }
}
