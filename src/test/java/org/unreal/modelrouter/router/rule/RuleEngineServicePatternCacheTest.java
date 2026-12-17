package org.unreal.modelrouter.router.rule;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 规则正则编译缓存的守卫（#1267）。
 *
 * <p>规则引擎会对同一个请求求值两次，原先每次条件匹配都重新 {@code Pattern.compile}。
 * 这里守的是「同一个表达式只编译一次」，以及「非法表达式也不会被反复编译」。</p>
 *
 * @since 3.9.3
 */
@DisplayName("#1267 规则正则编译缓存")
class RuleEngineServicePatternCacheTest {

    private static Method matchesRegex() throws NoSuchMethodException {
        final Method method = RuleEngineService.class
                .getDeclaredMethod("matchesRegex", String.class, String.class);
        method.setAccessible(true);
        return method;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Optional<Pattern>> cacheOf(final RuleEngineService service) {
        return (Map<String, Optional<Pattern>>) ReflectionTestUtils.getField(service, "patternCache");
    }

    @Test
    @DisplayName("PAT-1267-001 同一正则多次匹配只占一个缓存条目")
    void samePatternIsCompiledOnce() throws Exception {
        final RuleEngineService service = new RuleEngineService();
        final Method matches = matchesRegex();

        for (int i = 0; i < 3; i++) {
            assertThat((Boolean) matches.invoke(service, "gpt-4o-mini", "^gpt-.*")).isTrue();
        }

        final Map<String, Optional<Pattern>> cache = cacheOf(service);
        assertThat(cache).as("同一正则必须复用编译结果").hasSize(1);
        assertThat(cache.get("^gpt-.*")).isPresent();

        // 第二次之后仍是同一个 Pattern 实例（不是重新编译出的等价实例）
        final Pattern first = cache.get("^gpt-.*").orElseThrow();
        assertThat((Boolean) matches.invoke(service, "gpt-4o", "^gpt-.*")).isTrue();
        assertThat(cache.get("^gpt-.*").orElseThrow()).isSameAs(first);
    }

    @Test
    @DisplayName("PAT-1267-002 不同正则各自缓存")
    void differentPatternsAreCachedSeparately() throws Exception {
        final RuleEngineService service = new RuleEngineService();
        final Method matches = matchesRegex();

        assertThat((Boolean) matches.invoke(service, "gpt-4o", "^gpt-")).isTrue();
        assertThat((Boolean) matches.invoke(service, "claude-3", "^claude-")).isTrue();

        assertThat(cacheOf(service)).hasSize(2);
    }

    @Test
    @DisplayName("PAT-1267-003 非法正则返回 false，且不会每次重新编译")
    void invalidPatternIsCachedAsEmpty() throws Exception {
        final RuleEngineService service = new RuleEngineService();
        final Method matches = matchesRegex();

        assertThat((Boolean) matches.invoke(service, "anything", "[")).isFalse();
        assertThat((Boolean) matches.invoke(service, "anything", "[")).isFalse();

        final Map<String, Optional<Pattern>> cache = cacheOf(service);
        assertThat(cache).as("非法正则也要缓存，否则每次匹配都重新编译并重复告警").hasSize(1);
        assertThat(cache.get("[")).isEmpty();
    }

    @Test
    @DisplayName("PAT-1267-004 缓存有上限：超过上限后清空重建而不是无限增长")
    void cacheIsBounded() throws Exception {
        final RuleEngineService service = new RuleEngineService();
        final Method matches = matchesRegex();
        final int limit = (Integer) ReflectionTestUtils.getField(
                RuleEngineService.class, "MAX_CACHED_PATTERNS");

        for (int i = 0; i < limit + 5; i++) {
            matches.invoke(service, "value-" + i, "^value-" + i + "$");
        }

        assertThat(cacheOf(service).size())
                .as("缓存不得超过 MAX_CACHED_PATTERNS，否则配置反复改写会让它无界增长")
                .isLessThanOrEqualTo(limit)
                .isPositive();
    }

    @Test
    @DisplayName("PAT-1267-005 不安全正则（嵌套量词）不匹配且缓存为空")
    void unsafePatternIsRejectedAndCachedAsEmpty() throws Exception {
        final RuleEngineService service = new RuleEngineService();
        final Method matches = matchesRegex();
        final String redos = "(a+)+$";

        assertThat((Boolean) matches.invoke(service, "a".repeat(50) + "!", redos)).isFalse();
        assertThat((Boolean) matches.invoke(service, "a".repeat(50) + "!", redos)).isFalse();

        final Map<String, Optional<Pattern>> cache = cacheOf(service);
        assertThat(cache).hasSize(1);
        assertThat(cache.get(redos)).isEmpty();
    }

    @Test
    @DisplayName("PAT-1267-007 顶层连续可变量词不匹配且缓存为空（#1946）")
    void topLevelRepeatedQuantifierIsRejectedAndCachedAsEmpty() throws Exception {
        final RuleEngineService service = new RuleEngineService();
        final Method matches = matchesRegex();
        final String redos = "a+a+$";

        assertThat((Boolean) matches.invoke(service, "a".repeat(50) + "!", redos)).isFalse();
        assertThat((Boolean) matches.invoke(service, "a".repeat(50) + "!", redos)).isFalse();

        final Map<String, Optional<Pattern>> cache = cacheOf(service);
        assertThat(cache).hasSize(1);
        assertThat(cache.get(redos)).isEmpty();
    }

    @Test
    @DisplayName("PAT-1267-006 合法正则仍按原语义匹配")
    void safePatternStillMatches() throws Exception {
        final RuleEngineService service = new RuleEngineService();
        final Method matches = matchesRegex();

        assertThat((Boolean) matches.invoke(service, "tenant-42", "^tenant-[0-9]+$")).isTrue();
        assertThat((Boolean) matches.invoke(service, "tenant-x", "^tenant-[0-9]+$")).isFalse();
    }
}
