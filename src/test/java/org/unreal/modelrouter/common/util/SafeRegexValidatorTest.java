package org.unreal.modelrouter.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("SafeRegexValidator 测试")
class SafeRegexValidatorTest {

    @Test
    void defaultPiiPatterns_shouldPassValidation() {
        assertNull(SafeRegexValidator.validateUserPattern("\\d{11}"));
        assertNull(SafeRegexValidator.validateUserPattern(
                "[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}"));
        assertNull(SafeRegexValidator.validateUserPattern(
                "\\b\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}\\b"));
        assertTrue(SafeRegexValidator.isSafeUserPattern("\\d{11}"));
    }

    @Test
    void invalidOrEmptyPattern_shouldBeRejected() {
        assertNotNull(SafeRegexValidator.validateUserPattern(null));
        assertNotNull(SafeRegexValidator.validateUserPattern("   "));
        assertNotNull(SafeRegexValidator.validateUserPattern("([unclosed"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("([unclosed"));
        assertNull(SafeRegexValidator.compileOrNull("([unclosed"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeRegexValidator.compileUserPattern("([unclosed"));
    }

    @Test
    void nestedQuantifier_shouldBeRejectedAsRedos() {
        assertFalse(SafeRegexValidator.isSafeUserPattern("(a+)+"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("(a*)*"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("([a-zA-Z]+)+"));
        assertNull(SafeRegexValidator.compileOrNull("(\\d+)+"));
    }

    @Test
    @DisplayName("#1946 同一原子被多个可变量词重复匹配应被拒绝")
    void repeatedVariableQuantifiers_shouldBeRejectedAsRedos() {
        for (final String pattern : new String[] {
                "a+a+$",
                "a+a+",
                "a*a+$",
                "a{1,5}a+$",
                "\\d+\\d+$",
                "[a-z]+[a-z]+$",
                ".*.*$",
                "a+?a+$"
        }) {
            final String reason = SafeRegexValidator.validateUserPattern(pattern);
            assertNotNull(reason, pattern + " 应被拒绝");
            assertTrue(reason.contains("ReDoS"), pattern + " 拒绝原因应说明 ReDoS 风险，实际: " + reason);
        }
        assertNull(SafeRegexValidator.compileOrNull("a+a+$"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeRegexValidator.compileUserPattern("a+a+$"));
    }

    @Test
    @DisplayName("#1946 组内交替标记传播到父组，嵌套交替量词被拒绝")
    void nestedAlternation_shouldPropagateToParentGroup() {
        assertFalse(SafeRegexValidator.isSafeUserPattern("((a|aa))+$"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("((ab|cd))+$"));
        assertNull(SafeRegexValidator.compileOrNull("((a|aa))+$"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("(a+)(a+)"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("(ab)+(ab)+"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("(?:ab)+(?:ab)+"));
    }

    @Test
    @DisplayName("#1946 相邻但原子不同或定长重复不应被误判")
    void adjacentQuantifiersOnDifferentOrFixedAtoms_shouldStillPass() {
        assertNull(SafeRegexValidator.validateUserPattern("^Bearer\\s+[A-Za-z0-9._-]+$"));
        assertNull(SafeRegexValidator.validateUserPattern("^tenant-[0-9]+$"));
        assertNull(SafeRegexValidator.validateUserPattern("a+b+a+"));
        assertNull(SafeRegexValidator.validateUserPattern("a{2}a{3}"));
        assertNull(SafeRegexValidator.validateUserPattern("a{2,}a{3}"));
        assertNull(SafeRegexValidator.validateUserPattern("[a-z]+[0-9]+"));
        assertNull(SafeRegexValidator.validateUserPattern("a+|a+"));
    }

    @Test
    void quantifiedAlternation_andBackreference_shouldBeRejected() {
        assertFalse(SafeRegexValidator.isSafeUserPattern("(a|a)*"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("(a|ab)+"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("(\\w+)\\1"));
    }

    @Test
    void oversizedQuantifier_andOverlongPattern_shouldBeRejected() {
        assertFalse(SafeRegexValidator.isSafeUserPattern("a{20000}"));
        final String overlong = "a".repeat(SafeRegexValidator.MAX_PATTERN_LENGTH + 1);
        assertFalse(SafeRegexValidator.isSafeUserPattern(overlong));
    }

    @Test
    void compileUserPattern_shouldReturnCachedPattern() {
        final Pattern first = SafeRegexValidator.compileUserPattern("\\d{3}-\\d{4}");
        final Pattern second = SafeRegexValidator.compileUserPattern("\\d{3}-\\d{4}");
        assertSame(first, second);
        assertTrue(first.matcher("010-1234").find());
    }

    @Test
    void commonLookupPatterns_shouldStillCompile() {
        final Pattern email = SafeRegexValidator.compileOrNull(
                "[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");
        assertNotNull(email);
        assertTrue(email.matcher("user@example.com").find());

        final Pattern phone = SafeRegexValidator.compileOrNull("\\d{11}");
        assertNotNull(phone);
        assertTrue(phone.matcher("13800138000").find());
    }

    @Test
    @DisplayName("对抗性输入：扫描器不得退化或越界")
    void adversarialInputs_shouldBeHandledWithoutBlowup() {
        assertNotNull(SafeRegexValidator.validateUserPattern("(".repeat(200)));
        assertNotNull(SafeRegexValidator.validateUserPattern("[" + "a".repeat(200)));
        assertNotNull(SafeRegexValidator.validateUserPattern("\\" + "(".repeat(100)));
        assertNotNull(SafeRegexValidator.validateUserPattern("((".repeat(100) + "*".repeat(60)));
        assertFalse(SafeRegexValidator.isSafeUserPattern("a{99999999999999999999}"));
    }

    @Test
    @DisplayName("字符类与转义：不得误判为 ReDoS")
    void characterClassAndEscapes_shouldNotBeMisclassified() {
        assertTrue(SafeRegexValidator.isSafeUserPattern("[|+*()]+"));
        assertTrue(SafeRegexValidator.isSafeUserPattern("\\(a+\\)+"));
        assertNull(SafeRegexValidator.validateUserPattern("\\d{2,3}"));
        assertFalse(SafeRegexValidator.isSafeUserPattern("\\d{10001}"));
    }

    @Test
    @DisplayName("#1960 COMMENTS 内联 flag 不得把相邻可变量词藏进注释或空白")
    void commentsModeShouldNotHideAdjacentVariableQuantifiers() {
        for (final String pattern : new String[] {
                "(?x)a+ # comment\n a+$",
                "(?ix)a+ # comment\r\n a+$",
                "(?x:a+ # comment\n a+)$",
                "(?x)[# comment\n a-z]+ # comment\n [a-z]+$"
        }) {
            final String reason = SafeRegexValidator.validateUserPattern(pattern);
            assertNotNull(reason, pattern + " 应被拒绝");
            assertTrue(reason.contains("ReDoS"), pattern + " 拒绝原因应说明 ReDoS 风险，实际: " + reason);
            assertNull(SafeRegexValidator.compileOrNull(pattern), pattern + " 不得被编译");
        }
    }

    @Test
    @DisplayName("#1960 命名反向引用应与数字反向引用一样被拒绝")
    void namedBackreferenceShouldBeRejected() {
        final String pattern = "(?<x>a+)\\k<x>$";
        final String reason = SafeRegexValidator.validateUserPattern(pattern);
        assertNotNull(reason);
        assertTrue(reason.contains("反向引用"), reason);
        assertNull(SafeRegexValidator.compileOrNull(pattern));
    }

    @Test
    @DisplayName("#1960 合法组前缀开头的模式不应被当作嵌套量词误拒")
    void legalGroupPrefixesShouldStillCompile() {
        for (final String pattern : new String[] {
                "(?:abc)+$",
                "foo(?:bar)+$",
                "(?>abc)+$",
                "(?i:abc)+$",
                "(?=abc)+d",
                "(?<=a+)b",
                "(?<!a+)b"
        }) {
            assertNull(SafeRegexValidator.validateUserPattern(pattern), pattern + " 不应被误拒");
            assertNotNull(SafeRegexValidator.compileOrNull(pattern), pattern + " 应可编译");
        }
    }

    @Test
    @DisplayName("#1960 COMMENTS 模式仍尊重转义、字符类与作用域关闭")
    void commentsModeRespectsEscapesCharacterClassesAndScopedDisable() {
        assertNull(SafeRegexValidator.validateUserPattern("(?x)a+\\ a+$"));
        assertNull(SafeRegexValidator.validateUserPattern("(?x)[\\# a-z]+$"));
        assertNull(SafeRegexValidator.validateUserPattern("(?x)[a\\ b]+$"));
        assertNull(SafeRegexValidator.validateUserPattern("(?x)(?-x: a+ a+)$"));
        assertNull(SafeRegexValidator.validateUserPattern("(?x: a ) a+$"));
        assertNotNull(SafeRegexValidator.validateUserPattern("(?<name>[a-z]+)+$"));
        // JDK COMMENTS 只忽略 ASCII 空白；U+3000 是真实原子分隔，不得误判为相邻量词
        final String ideographicSpace = String.valueOf((char) 0x3000);
        assertNull(SafeRegexValidator.validateUserPattern("(?x)a+" + ideographicSpace + "a+$"));
        assertNotNull(SafeRegexValidator.compileOrNull("(?x)a+" + ideographicSpace + "a+$"));
    }

    @Test
    @DisplayName("#1963 COMMENTS 模式下组后的行注释不能隐藏后续量词")
    void commentsAfterGroupShouldNotHideFollowingQuantifier() {
        for (final String pattern : new String[] {
                "(?x)(a+)# comment\n+",
                "(?x)(a+)# comment\n*",
                "(?x)(a+)# comment\n{1,100}",
                "(?x)(a|b)# comment\r\n{1,50}",
                "((?x)(a+)# comment\n+)",
                "(?x)(a+)# comment1\n # comment2\n{2,20}"
        }) {
            final String reason = SafeRegexValidator.validateUserPattern(pattern);
            assertNotNull(reason, pattern + " 应被拒绝");
            assertTrue(reason.contains("ReDoS"), pattern + " 拒绝原因应说明 ReDoS 风险，实际: " + reason);
            assertNull(SafeRegexValidator.compileOrNull(pattern), pattern + " 不得被编译");
        }
    }

    @Test
    @DisplayName("#1963 COMMENTS 组后注释只在父层处于 COMMENTS 模式时才生效")
    void commentsAfterGroupShouldRespectParentMode() {
        assertNull(SafeRegexValidator.validateUserPattern("(?x)(a+)# comment\n"));
        assertNull(SafeRegexValidator.validateUserPattern("(?x)(a+)# comment\n b+"));
        // (?x:...) 的 COMMENTS 模式在组闭合后结束，父层的 # 是字面量而非注释
        assertNull(SafeRegexValidator.validateUserPattern("(?x:(a+))#c\n+"));
        assertNull(SafeRegexValidator.validateUserPattern("(?x:(a+))#c\n*"));
        assertNull(SafeRegexValidator.validateUserPattern("(?x:(a+))#c\n{1,100}"));
    }
}
