package org.unreal.modelrouter.auth.sanitization.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.unreal.modelrouter.auth.sanitization.SanitizationRuleEngine;
import org.unreal.modelrouter.auth.sanitization.SensitiveWordPatterns;
import org.unreal.modelrouter.auth.security.model.RuleType;
import org.unreal.modelrouter.auth.security.model.SanitizationRule;
import org.unreal.modelrouter.auth.security.model.SanitizationStrategy;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #1290：敏感词规则的词边界策略。
 *
 * <p>修复前两个引擎都用 {@code \b} 包裹模式，中文属于非词字符 ⇒ 纯中文敏感词永不命中。
 * 这里对两个引擎跑同一组用例，防止它们再次分叉。</p>
 */
class SensitiveWordCjkTest {

    private static final String CONTENT_TYPE = "text/plain";

    static Stream<SanitizationRuleEngine> engines() {
        return Stream.of(new DefaultSanitizationRuleEngine(), new OptimizedSanitizationRuleEngine());
    }

    private static SanitizationRule wordRule(final String word) {
        return SanitizationRule.builder()
                .ruleId("rule-" + word)
                .name("敏感词-" + word)
                .type(RuleType.SENSITIVE_WORD)
                .pattern(word)
                .strategy(SanitizationStrategy.REPLACE)
                .replacementText("***")
                .replacementChar("*")
                .enabled(true)
                .priority(1)
                .build();
    }

    private static String apply(final SanitizationRuleEngine engine, final String content,
                                final String word) {
        final String out = engine.applySanitizationRules(content, List.of(wordRule(word)), CONTENT_TYPE)
                .block();
        assertNotNull(out, "脱敏结果不应为 null");
        return out;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    @DisplayName("中文敏感词在纯中文文本中命中")
    void chineseWord_matchesInsideChineseText(final SanitizationRuleEngine engine) {
        final String out = apply(engine, "请提供身份证号码", "身份证");
        assertFalse(out.contains("身份证"), "中文敏感词必须被替换，实际输出：" + out);
        assertTrue(out.contains("***"), "应写入替换文本，实际输出：" + out);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    @DisplayName("中文敏感词在中文词中间命中（不依赖任何边界）")
    void chineseWord_matchesMidSentence(final SanitizationRuleEngine engine) {
        final String out = apply(engine, "我的身份证号是123", "身份证");
        assertFalse(out.contains("身份证"), "词中位置也必须命中，实际输出：" + out);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    @DisplayName("ASCII 词的词边界仍然生效：concatenate 不含 cat 边界")
    void asciiWord_doesNotMatchInsideAnotherWord(final SanitizationRuleEngine engine) {
        final String out = apply(engine, "concatenate", "cat");
        assertEquals("concatenate", out, "ASCII 词不得匹配进另一个单词内部");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    @DisplayName("ASCII 词在独立出现时命中")
    void asciiWord_matchesStandalone(final SanitizationRuleEngine engine) {
        final String out = apply(engine, "a cat here", "cat");
        assertFalse(out.contains("cat"), "独立出现的 ASCII 敏感词必须命中，实际输出：" + out);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    @DisplayName("回归：PII_PATTERN 规则的编译结果不受影响")
    void piiPattern_unaffected(final SanitizationRuleEngine engine) {
        final SanitizationRule rule = SanitizationRule.builder()
                .ruleId("rule-phone")
                .name("手机号")
                .type(RuleType.PII_PATTERN)
                .pattern("\\d{11}")
                .strategy(SanitizationStrategy.REPLACE)
                .replacementText("***")
                .replacementChar("*")
                .enabled(true)
                .priority(1)
                .build();
        final String out = engine.applySanitizationRules("手机13800138000", List.of(rule), CONTENT_TYPE)
                .block();
        assertNotNull(out);
        assertFalse(out.contains("13800138000"), "PII 正则必须照常命中，实际输出：" + out);
    }

    @Test
    @DisplayName("工具类：CJK 判定与模式编译")
    void patternsHelper() {
        assertTrue(SensitiveWordPatterns.containsCjk("身份证"));
        assertTrue(SensitiveWordPatterns.containsCjk("カタカナ"));
        assertTrue(SensitiveWordPatterns.containsCjk("한글"));
        assertFalse(SensitiveWordPatterns.containsCjk("idcard"));
        assertFalse(SensitiveWordPatterns.containsCjk(null));

        assertEquals("\\Q身份证\\E", SensitiveWordPatterns.compile("身份证"),
                "含 CJK 的词不加任何边界");
        assertEquals("\\b\\Qidcard\\E\\b", SensitiveWordPatterns.compile("idcard"),
                "纯 ASCII 的词保留词边界");
    }
}
