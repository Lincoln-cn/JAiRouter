package org.unreal.modelrouter.auth.sanitization;

import java.util.regex.Pattern;

/**
 * 敏感词（{@link org.unreal.modelrouter.auth.security.model.RuleType#SENSITIVE_WORD}）到正则模式的编译。
 *
 * <p>原先两个规则引擎各自硬编码 {@code "\\b" + Pattern.quote(word) + "\\b"}。但 Java 正则的
 * word boundary 只认 {@code [A-Za-z0-9_]}，中文字符属于非词字符，因此纯中文敏感词在中文文本里
 * 两侧都不存在边界 ⇒ 规则「配置成功、编译成功、但一条都替换不了」。这不是死代码，是脱敏能力
 * 在中文场景下整体失效。</p>
 *
 * <p>按模式是否含中日韩字符分流：</p>
 * <ul>
 *   <li>纯 ASCII 词保留 {@code \b}，避免 {@code cat} 命中 {@code concatenate} 这类词内子串；</li>
 *   <li>含 CJK 的词不施加边界——中文文本没有显式词分隔符，边界只能靠子串匹配表达；
 *       也不施加 lookaround，避免「中文短语紧邻英文单词或数字」时被误判为不匹配。</li>
 * </ul>
 *
 * <p>两个引擎必须共用这里，否则同一份规则在「默认实现」与「优化实现」两条路径上会产出不同结果。</p>
 */
public final class SensitiveWordPatterns {

    /** 汉字、平假名、片假名、谚文。 */
    private static final Pattern CJK =
            Pattern.compile("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]");

    private SensitiveWordPatterns() {
    }

    /**
     * 模式中是否含中日韩字符。
     */
    public static boolean containsCjk(final String word) {
        return word != null && !word.isEmpty() && CJK.matcher(word).find();
    }

    /**
     * 把敏感词编译成可直接交给 {@link Pattern#compile(String)} 的模式串。
     *
     * @param word 敏感词（非正则，按字面量处理）
     * @return 正则模式串
     */
    public static String compile(final String word) {
        final String quoted = Pattern.quote(word == null ? "" : word);
        if (containsCjk(word)) {
            return quoted;
        }
        return "\\b" + quoted + "\\b";
    }
}
