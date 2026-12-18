package org.unreal.modelrouter.common.util;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 管理面/配置面用户提供的正则安全编译器.
 *
 * <p>覆盖脱敏 piiPatterns 等场景：拒绝空串、超长、嵌套量词、被量词包裹的交替分支、
 * 同一原子被多个可变量词连续重复匹配、反向引用以及过大量词，合法模式经校验后缓存编译结果。
 * 运行时匹配也应走本类，避免对未校验的用户正则直接 {@link Pattern#compile}。</p>
 *
 * <p>风险扫描是单遍字符扫描的启发式规则（分组比较会复制不超过模式长度上限的子串），
 * 用于拦截已知的高风险回溯形态，不等于证明任意通过校验的正则都具备线性匹配时间。</p>
 *
 * <p>本类是用户自定义正则唯一的编译入口；针对它的 CodeQL {@code java/regex-injection}
 * 告警属于已知且已缓解项，已在该处标注抑制。</p>
 */
public final class SafeRegexValidator {

    public static final int MAX_PATTERN_LENGTH = 512;
    public static final int MAX_QUANTIFIER = 10_000;

    private static final String REPEATED_VARIABLE_QUANTIFIER =
            "同一原子被多个可变量词重复匹配，存在 ReDoS 风险";

    /**
     * 已编译正则缓存上限（#1970）：历史表达式不能再无限驻留。
     * 与 {@code RuleEngineService.MAX_CACHED_PATTERNS} 同量级；满后整体清空，
     * {@link Pattern} 不可变，并发中已取得的引用仍可安全使用。
     */
    private static final int MAX_CACHE_SIZE = 256;

    private static final ConcurrentMap<String, Pattern> CACHE = new ConcurrentHashMap<>();

    private SafeRegexValidator() {
    }

    /**
     * 校验用户正则是否可安全编译使用。
     *
     * @return {@code null} 表示通过；否则返回可展示给调用方的错误原因
     */
    public static String validateUserPattern(final String pattern) {
        if (pattern == null || pattern.isBlank()) {
            return "存在空模式";
        }
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            return "长度超过 " + MAX_PATTERN_LENGTH + " 个字符";
        }
        final String redos = detectRedosRisk(pattern);
        if (redos != null) {
            return redos;
        }
        try {
            doCompile(pattern);
            return null;
        } catch (PatternSyntaxException e) {
            final String detail = e.getDescription() != null ? e.getDescription() : "syntax error";
            return "非法正则: " + detail;
        }
    }

    public static boolean isSafeUserPattern(final String pattern) {
        return validateUserPattern(pattern) == null;
    }

    /**
     * 编译已通过安全校验的用户正则（结果缓存）。
     *
     * @throws IllegalArgumentException 校验未通过
     */
    public static Pattern compileUserPattern(final String pattern) {
        final String error = validateUserPattern(pattern);
        if (error != null) {
            throw new IllegalArgumentException(error);
        }
        return compileCached(pattern);
    }

    /**
     * 校验并编译；不安全或非法时返回 {@code null}（调用方跳过该规则）。
     */
    public static Pattern compileOrNull(final String pattern) {
        if (!isSafeUserPattern(pattern)) {
            return null;
        }
        return compileCached(pattern);
    }

    /**
     * 命中缓存直接返回；未命中且缓存已满时先整体清空再编译，避免不同表达式
     * 经管理面校验/规则匹配反复累积（#1970）。并发未命中时可能短暂超过上限，
     * 但历史条目不会再无界增长。
     */
    private static Pattern compileCached(final String pattern) {
        final Pattern cached = CACHE.get(pattern);
        if (cached != null) {
            return cached;
        }
        if (CACHE.size() >= MAX_CACHE_SIZE) {
            CACHE.clear();
        }
        return CACHE.computeIfAbsent(pattern, SafeRegexValidator::doCompile);
    }

    /**
     * 格式化原始模式用于日志：≤80 字符时原样附带，否则省略以防日志膨胀。
     */
    public static String formatPatternForLog(final String pattern) {
        if (pattern == null || pattern.isBlank()) {
            return "";
        }
        return pattern.length() <= 80 ? ", pattern=" + pattern : "";
    }

    /**
     * 编译用户正则。调用方必须确保该模式已先通过 {@link #validateUserPattern}。
     *
     * <p>此处刻意<b>不</b>使用 {@link Pattern#quote}：本类存在的意义就是保留用户正则的语义
     * （脱敏 piiPatterns 依赖其匹配能力），一旦转义为字面量，所有模式都会退化为纯文本匹配。</p>
     *
     * <p>注入/资源耗尽风险在编译前由 {@link #MAX_PATTERN_LENGTH} 长度上限与
     * {@link #detectRedosRisk}（单遍字符扫描，不编译任何正则，分组比较会复制不超过
     * 模式长度上限的子串）拦截已知高风险形态；该扫描是启发式规则，不保证覆盖全部
     * 回溯型正则。</p>
     *
     * <p><b>禁止</b>绕过 {@link #validateUserPattern} 直接调用本方法：缓存/编译入口
     * {@link #compileUserPattern} 与 {@link #compileOrNull} 均会先做校验，
     * 直接调用将使上述保护全部失效。</p>
     */
    private static Pattern doCompile(final String pattern) {
        // codeql[java/regex-injection] 已知且已缓解：入参必经 validateUserPattern 校验（长度上限 + ReDoS 扫描），此处不可改用 Pattern.quote 否则会丢失用户正则语义
        return Pattern.compile(pattern);
    }

    // -----------------------------------------------------------------------
    //  ReDoS scanner — single left-to-right pass, O(n), no regex compiled
    //  from or run against the user-supplied pattern string.
    // -----------------------------------------------------------------------

    /**
     * Detect ReDoS risk via a character scanner.
     *
     * <p>Rejection reasons, produced without compiling any regex against the
     * user pattern:
     * <ol>
     *   <li>Nested quantifier — a group that contains a quantifier, itself
     *       followed by a quantifier ({@code +}, {@code *}, or {@code {…}}).</li>
     *   <li>Quantified alternation — a group containing {@code |}, followed by
     *       a quantifier.</li>
     *   <li>Repeated variable quantifiers — the same atom is repeated with
     *       variable-length quantifiers back to back, e.g. {@code a+a+$},
     *       at any group depth.</li>
     *   <li>Backreference — {@code \1} … {@code \9} or {@code \k<name>}.</li>
     *   <li>Oversized bounded quantifier — {@code {n}} / {@code {n,}} /
     *       {@code {n,m}} with any bound &gt; {@link #MAX_QUANTIFIER}.</li>
     * </ol>
     *
     * @return rejection message, or {@code null} if safe
     */
    private static String detectRedosRisk(final String pattern) {
        final int len = pattern.length();
        final int arraySize = len + 2; // safe upper bound for nesting depth
        final boolean[] containsQuantifier = new boolean[arraySize];
        final boolean[] containsAlternation = new boolean[arraySize];
        final boolean[] containsVariableQuantifier = new boolean[arraySize];
        final int[] groupStart = new int[arraySize];
        final AtomTracker atoms = new AtomTracker(arraySize);
        final boolean[] commentsMode = new boolean[arraySize];
        int depth = 0;
        boolean afterQuantifier = false;

        for (int i = 0; i < len; i++) {
            final char c = pattern.charAt(i);
            if (commentsMode[depth]) {
                // Java COMMENTS (?x) ignores whitespace and # line comments
                // even inside character classes; ignored chars do not break
                // quantifier adjacency and do not clear afterQuantifier.
                if (c == '#') {
                    while (i < len && pattern.charAt(i) != '\n' && pattern.charAt(i) != '\r') {
                        i++;
                    }
                    continue;
                }
                if (isCommentsWhitespace(c)) {
                    continue;
                }
            }
            if (afterQuantifier && (c == '?' || c == '+')) {
                // lazy / possessive modifier belongs to the preceding quantifier, not a new atom
                afterQuantifier = false;
                continue;
            }
            afterQuantifier = false;

            switch (c) {

                /* --- backslash: backreference or escape --- */
                case '\\':
                    if (i + 1 < len) {
                        final char next = pattern.charAt(i + 1);
                        if (next == 'k' && i + 2 < len && pattern.charAt(i + 2) == '<') {
                            return "包含反向引用，已禁止";
                        }
                        if (next >= '1' && next <= '9') {
                            return "包含反向引用，已禁止";
                        }
                        i++; // consume the escaped character
                        if (isZeroWidthEscape(next)) {
                            atoms.reset(depth);
                        } else if (atoms.startAtom(depth, "escape:" + next, false)) {
                            return REPEATED_VARIABLE_QUANTIFIER;
                        }
                    }
                    break;

                /* --- character class: consume the entire [...] inline --- */
                case '[': {
                    final int classStart = i;
                    final String classKey;
                    if (commentsMode[depth]) {
                        // COMMENTS ignores whitespace and # comments inside [...];
                        // build a canonical key so [a-z ] and [a-z] compare equal.
                        final StringBuilder normalized = new StringBuilder();
                        normalized.append('[');
                        int ci = i + 1;
                        boolean atClassStart = true;
                        while (ci < len) {
                            final char cc = pattern.charAt(ci);
                            if (cc == '\\' && ci + 1 < len) {
                                normalized.append(cc).append(pattern.charAt(ci + 1));
                                ci += 2;
                                atClassStart = false;
                            } else if (cc == '#') {
                                while (ci < len && pattern.charAt(ci) != '\n' && pattern.charAt(ci) != '\r') {
                                    ci++;
                                }
                            } else if (isCommentsWhitespace(cc)) {
                                ci++;
                            } else if (atClassStart && cc == '^') {
                                normalized.append(cc);
                                ci++;
                            } else if (atClassStart && cc == ']') {
                                normalized.append(cc);
                                ci++;
                                atClassStart = false;
                            } else {
                                atClassStart = false;
                                normalized.append(cc);
                                ci++;
                                if (cc == ']') {
                                    break;
                                }
                            }
                        }
                        classKey = normalized.toString();
                        i = ci - 1; // ci points past ] (or at len); for-loop increments past it
                    } else {
                        int ci = i + 1;
                        // optional negation
                        if (ci < len && pattern.charAt(ci) == '^') {
                            ci++;
                        }
                        // leading ] is literal (e.g. []abc])
                        if (ci < len && pattern.charAt(ci) == ']') {
                            ci++;
                        }
                        // scan for the real closing ]
                        while (ci < len) {
                            if (pattern.charAt(ci) == '\\' && ci + 1 < len) {
                                ci += 2; // skip escaped char inside class
                            } else if (pattern.charAt(ci) == ']') {
                                break;
                            } else {
                                ci++;
                            }
                        }
                        // ci points to ] or past end; for-loop increments past it
                        final int classEnd = Math.min(ci + 1, len);
                        classKey = pattern.substring(classStart, classEnd);
                        i = ci;
                    }
                    if (atoms.startAtom(depth, "class:" + classKey, false)) {
                        return REPEATED_VARIABLE_QUANTIFIER;
                    }
                    break;
                }

                /* --- group open --- */
                case '(': {
                    if (depth < arraySize - 1) {
                        int headerEnd = i;
                        int scopedFlagsEnd = -1;
                        boolean scopedInlineFlags = false;
                        if (i + 1 < len && pattern.charAt(i + 1) == '?') {
                            final int p = i + 2;
                            if (p < len) {
                                final char first = pattern.charAt(p);
                                if (first == ':' || first == '=' || first == '!' || first == '>') {
                                    // (?: (?= (?! (?> prefixes are not quantifiers
                                    headerEnd = p;
                                } else if (first == '<' && p + 1 < len) {
                                    final char second = pattern.charAt(p + 1);
                                    if (second == '=' || second == '!') {
                                        headerEnd = p + 1; // lookbehind
                                    } else {
                                        final int nameEnd = pattern.indexOf('>', p + 1);
                                        if (nameEnd > 0) {
                                            headerEnd = nameEnd; // named capturing group
                                        }
                                    }
                                } else if (isInlineFlagChar(first)) {
                                    int k = p;
                                    while (k < len && isInlineFlagChar(pattern.charAt(k))) {
                                        k++;
                                    }
                                    if (k < len && pattern.charAt(k) == ')') {
                                        // (?flags): zero-width directive affecting the rest of this depth
                                        applyInlineFlags(pattern, p, k, commentsMode, depth);
                                        i = k;
                                        break;
                                    }
                                    if (k < len && pattern.charAt(k) == ':') {
                                        headerEnd = k;
                                        scopedFlagsEnd = k;
                                        scopedInlineFlags = true;
                                    }
                                }
                            }
                        }
                        final int parent = depth;
                        depth++;
                        containsQuantifier[depth] = false;
                        containsAlternation[depth] = false;
                        containsVariableQuantifier[depth] = false;
                        atoms.reset(depth);
                        commentsMode[depth] = commentsMode[parent];
                        if (scopedInlineFlags) {
                            applyInlineFlags(pattern, i + 2, scopedFlagsEnd, commentsMode, depth);
                        }
                        groupStart[depth] = headerEnd;
                        i = headerEnd;
                    }
                    break;
                }

                /* --- group close --- */
                case ')':
                    if (depth > 0) {
                        final int parent = depth - 1;
                        final boolean childQuantifier = containsQuantifier[depth];
                        final boolean childAlternation = containsAlternation[depth];
                        final boolean childVariable = containsVariableQuantifier[depth];
                        final boolean risky = childQuantifier || childAlternation;
                        if (risky && isFollowedByQuantifier(pattern, i + 1, commentsMode[parent])) {
                            return childAlternation
                                    ? "包含被量词包裹的交替分支，存在 ReDoS 风险"
                                    : "包含嵌套量词，存在 ReDoS 风险";
                        }
                        final String groupKey = "group:" + pattern.substring(groupStart[depth] + 1, i);
                        if (atoms.startAtom(parent, groupKey, childVariable)) {
                            return REPEATED_VARIABLE_QUANTIFIER;
                        }
                        // propagate both flags to the parent depth: an alternation nested in
                        // an inner group still makes the outer group ambiguous when quantified
                        if (childQuantifier) {
                            containsQuantifier[parent] = true;
                        }
                        if (childAlternation) {
                            containsAlternation[parent] = true;
                        }
                        if (childVariable) {
                            containsVariableQuantifier[parent] = true;
                        }
                        depth--;
                    }
                    break;

                /* --- alternation (only meaningful inside a group) --- */
                case '|':
                    if (depth > 0) {
                        containsAlternation[depth] = true;
                    }
                    atoms.reset(depth);
                    break;

                /* --- simple quantifiers --- */
                case '+': case '*': case '?':
                    if (depth > 0) {
                        containsQuantifier[depth] = true;
                    }
                    final boolean simpleApplied = atoms.hasCurrentAtom(depth);
                    if (atoms.applyQuantifier(depth, true)) {
                        return REPEATED_VARIABLE_QUANTIFIER;
                    }
                    if (simpleApplied) {
                        containsVariableQuantifier[depth] = true;
                    }
                    afterQuantifier = true;
                    break;

                /* --- bounded quantifier {n}, {n,}, {n,m} --- */
                case '{': {
                    final int[] endPos = new int[1];
                    final int bound = parseBoundedQuantifier(pattern, i, endPos);
                    if (bound >= 0) {
                        if (bound > MAX_QUANTIFIER) {
                            return "量词过大（>" + MAX_QUANTIFIER + "），存在资源耗尽风险";
                        }
                        final boolean variable = isVariableBoundedQuantifier(pattern, i, endPos[0]);
                        if (depth > 0) {
                            containsQuantifier[depth] = true;
                        }
                        final boolean boundedApplied = atoms.hasCurrentAtom(depth);
                        if (atoms.applyQuantifier(depth, variable)) {
                            return REPEATED_VARIABLE_QUANTIFIER;
                        }
                        if (boundedApplied && variable) {
                            containsVariableQuantifier[depth] = true;
                        }
                        i = endPos[0]; // advance to closing }
                        afterQuantifier = true;
                    } else if (atoms.startAtom(depth, "char:{", false)) {
                        return REPEATED_VARIABLE_QUANTIFIER;
                    }
                    // else: { is literal (valid in Java regex)
                    break;
                }

                /* --- zero-width anchors break adjacency --- */
                case '^': case '$':
                    atoms.reset(depth);
                    break;

                /* --- wildcard atom --- */
                case '.':
                    if (atoms.startAtom(depth, "any:.", false)) {
                        return REPEATED_VARIABLE_QUANTIFIER;
                    }
                    break;

                default:
                    if (atoms.startAtom(depth, "char:" + c, false)) {
                        return REPEATED_VARIABLE_QUANTIFIER;
                    }
                    break;
            }
        }

        return null;
    }

    /**
     * Per-depth tracking of the previous atom and whether it matches a variable
     * amount of input. Adjacent identical variable atoms with variable
     * quantifiers are the {@code a+a+} / {@code (ab)+(ab)+} backtracking shape.
     */
    private static final class AtomTracker {
        private final String[] previousAtom;
        private final boolean[] previousVariable;
        private final String[] currentAtom;
        private final boolean[] currentBaseVariable;
        private final boolean[] adjacentToPreviousVariable;

        private AtomTracker(final int size) {
            this.previousAtom = new String[size];
            this.previousVariable = new boolean[size];
            this.currentAtom = new String[size];
            this.currentBaseVariable = new boolean[size];
            this.adjacentToPreviousVariable = new boolean[size];
        }

        private boolean hasCurrentAtom(final int depth) {
            return currentAtom[depth] != null;
        }

        /**
         * @return true when this new atom by itself is variable-length and
         *         directly repeats the preceding variable atom
         */
        private boolean startAtom(final int depth, final String key, final boolean baseVariable) {
            if (currentAtom[depth] != null) {
                previousAtom[depth] = currentAtom[depth];
                previousVariable[depth] = currentBaseVariable[depth];
            }
            currentAtom[depth] = key;
            currentBaseVariable[depth] = baseVariable;
            adjacentToPreviousVariable[depth] =
                    key.equals(previousAtom[depth]) && previousVariable[depth];
            return baseVariable && adjacentToPreviousVariable[depth];
        }

        /**
         * Attach a quantifier to the current atom.
         *
         * @return true when the atom is variable-length and directly repeats the
         *         preceding variable atom
         */
        private boolean applyQuantifier(final int depth, final boolean quantifierVariable) {
            final String current = currentAtom[depth];
            if (current == null) {
                return false;
            }
            final boolean variableLength = quantifierVariable || currentBaseVariable[depth];
            final boolean risk = adjacentToPreviousVariable[depth] && variableLength;
            previousAtom[depth] = current;
            previousVariable[depth] = variableLength;
            currentAtom[depth] = null;
            currentBaseVariable[depth] = false;
            adjacentToPreviousVariable[depth] = false;
            return risk;
        }

        private void reset(final int depth) {
            previousAtom[depth] = null;
            previousVariable[depth] = false;
            currentAtom[depth] = null;
            currentBaseVariable[depth] = false;
            adjacentToPreviousVariable[depth] = false;
        }
    }

    /** JDK COMMENTS ignores only ASCII whitespace (space and \t..\r), not Unicode spaces. */
    private static boolean isCommentsWhitespace(final char c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    private static boolean isInlineFlagChar(final char c) {
        return c == '-' || c == 'i' || c == 'd' || c == 'm'
                || c == 's' || c == 'u' || c == 'x' || c == 'U';
    }

    private static void applyInlineFlags(final String pattern, final int from, final int to,
                                         final boolean[] commentsMode, final int depth) {
        boolean enable = true;
        for (int j = from; j < to; j++) {
            final char flag = pattern.charAt(j);
            if (flag == '-') {
                enable = false;
            } else if (flag == 'x') {
                commentsMode[depth] = enable;
            }
        }
    }

    private static boolean isZeroWidthEscape(final char escaped) {
        return escaped == 'b' || escaped == 'B' || escaped == 'A'
                || escaped == 'z' || escaped == 'Z' || escaped == 'G';
    }

    /**
     * Whether a bounded quantifier parsed at {@code pos}..{@code end} can match a
     * variable number of repetitions: {@code {n,}} and {@code {n,m}} with
     * {@code n != m}. Exact bounds like {@code {3}} or {@code {2,2}} are fixed.
     */
    private static boolean isVariableBoundedQuantifier(final String pattern,
                                                       final int pos, final int end) {
        boolean commaSeen = false;
        final StringBuilder beforeComma = new StringBuilder();
        final StringBuilder afterComma = new StringBuilder();
        for (int i = pos + 1; i < end; i++) {
            final char ch = pattern.charAt(i);
            if (Character.isWhitespace(ch)) {
                continue;
            }
            if (ch == ',') {
                commaSeen = true;
            } else if (commaSeen) {
                afterComma.append(ch);
            } else {
                beforeComma.append(ch);
            }
        }
        if (!commaSeen) {
            return false;
        }
        if (afterComma.length() == 0) {
            return true;
        }
        return Integer.parseInt(beforeComma.toString()) != Integer.parseInt(afterComma.toString());
    }

    /**
     * Check whether the substring starting at {@code start} (after optional
     * ignored text) begins with a quantifier that triggers the nested-quantifier
     * or quantified-alternation rejection: {@code +}, {@code *}, or a valid
     * {@code {…}} bound.  Note: {@code ?} alone is intentionally excluded
     * from the outer trigger to match the original heuristic semantics.
     *
     * <p>Inside a group the {@code x} flag can be scoped, so the caller must pass the
     * mode that applies <em>after</em> the closing parenthesis. In COMMENTS mode,
     * whitespace and {@code #} line comments are ignored between the group and its
     * quantifier (issue #1963).</p>
     */
    private static boolean isFollowedByQuantifier(final String pattern, final int start,
                                                  final boolean commentsMode) {
        int i = start;
        final int len = pattern.length();
        while (i < len) {
            final char c = pattern.charAt(i);
            if (commentsMode && c == '#') {
                while (i < len && pattern.charAt(i) != '\n' && pattern.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (commentsMode ? isCommentsWhitespace(c) : Character.isWhitespace(c)) {
                i++;
                continue;
            }
            break;
        }
        if (i >= len) {
            return false;
        }
        final char c = pattern.charAt(i);
        if (c == '+' || c == '*') {
            return true;
        }
        if (c == '{') {
            final int[] endPos = new int[1];
            return parseBoundedQuantifier(pattern, i, endPos) >= 0;
        }
        return false;
    }

    /**
     * Parse a bounded quantifier starting at {@code pos} (the {@code '{'}
     * character).  Only plain ASCII digits are accepted.
     *
     * @return the effective bound ({@code max(min, max)}), or -1 if the text
     *         at {@code pos} is not a valid bounded quantifier.
     */
    private static int parseBoundedQuantifier(final String pattern, final int pos,
                                              final int[] endPos) {
        final int len = pattern.length();
        int i = pos + 1;

        // skip whitespace
        while (i < len && Character.isWhitespace(pattern.charAt(i))) {
            i++;
        }

        // first number: mandatory ASCII digits
        final int numStart = i;
        while (i < len && pattern.charAt(i) >= '0' && pattern.charAt(i) <= '9') {
            i++;
        }
        if (i == numStart) {
            return -1; // no digits → not a quantifier
        }

        final int min;
        try {
            min = Integer.parseInt(pattern.substring(numStart, i));
        } catch (final NumberFormatException e) {
            return -1;
        }

        // skip whitespace
        while (i < len && Character.isWhitespace(pattern.charAt(i))) {
            i++;
        }
        if (i >= len) {
            return -1;
        }

        int max = min;
        if (pattern.charAt(i) == ',') {
            i++;
            // skip whitespace
            while (i < len && Character.isWhitespace(pattern.charAt(i))) {
                i++;
            }
            final int secondStart = i;
            while (i < len && pattern.charAt(i) >= '0' && pattern.charAt(i) <= '9') {
                i++;
            }
            if (i > secondStart) {
                try {
                    max = Integer.parseInt(pattern.substring(secondStart, i));
                } catch (final NumberFormatException e) {
                    return -1;
                }
            }
            // else: {n,} → max stays equal to min (preserves original semantics)
            // skip whitespace
            while (i < len && Character.isWhitespace(pattern.charAt(i))) {
                i++;
            }
        }

        if (i >= len || pattern.charAt(i) != '}') {
            return -1;
        }

        endPos[0] = i;
        return Math.max(min, max);
    }
}
