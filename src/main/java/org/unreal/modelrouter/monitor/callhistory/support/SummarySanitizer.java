package org.unreal.modelrouter.monitor.callhistory.support;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 调用历史摘要列的同步正则遮蔽（issue #1414）。
 *
 * <p>SUMMARY 模式的摘要列写的是正文预览（截断后明文），但入列前从未对<b>请求体</b>脱敏：
 * {@code AdapterMetricsRecorder} 链路只对响应体做了 {@code SanitizationService} 脱敏，
 * {@code StreamingRequestProcessor} 自建 DTO 的请求体（含中断/异常路径的两体）原样进摘要列，
 * 外部摄取面 {@code POST /record} 投喂的正文也不经任何脱敏 —— 手机号、身份证、邮箱、
 * API Key 会以明文落库。</p>
 *
 * <p>此处做<b>兜底遮蔽</b>：覆盖上述全部写入路径的汇聚点（{@code ApiCallHistoryService}
 * 的 SUMMARY 分支），只在摘要文本上做纯同步正则替换，无 IO、无响应式，可在事务内安全调用。
 * 已由 {@code SanitizationService} 脱敏过的内容再次遮蔽是幂等的（被遮文本不含这些形态）。
 * 与 {@code RegexRedactGuard}（流式护栏）同一「替换为安全字面量占位」风格。</p>
 *
 * <p>遮蔽顺序（长形态先于短形态）：Token/邮箱先于身份证与手机号 ——
 * 否则 18 位号码里的数字串会被按 11 位截段遮蔽，或邮箱本地部分的长数字被拆成身份证占位，
 * 留下 {@code [REDACTED:idcard]@example.com} 这类仍带邮箱残形的文本。</p>
 *
 * @since v3.8.0
 */
public final class SummarySanitizer {

    /** sk- 开头的密钥/Token（如 OpenAI 风格 API Key） */
    private static final Pattern SK_TOKEN = Pattern.compile("sk-[A-Za-z0-9_\\-]{8,}");

    /** Bearer Token（大小写不敏感；字符集含 @ 以免把 {@code Bearer user@host} 拆残） */
    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._@\\-]+");

    /** 邮箱 local-part 允许的字符（不含 @）。 */
    private static final String EMAIL_LOCAL_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._%+-";

    /** 身份证号（18 位，末位可为 X/x） */
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?![\\dXx])");

    /** 中国大陆手机号（11 位，1[3-9] 开头；两侧非数字边界避免截断长数字串） */
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");

    private SummarySanitizer() {
    }

    /**
     * 对摘要文本做常见 PII / 密钥形态的遮蔽。
     *
     * @param text 原始摘要文本（可为 null）
     * @return 遮蔽后的文本；null / 空串原样返回
     */
    public static String sanitize(final String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String current = text;
        current = replace(current, SK_TOKEN, "[REDACTED:token]");
        current = replace(current, BEARER_TOKEN, "[REDACTED:token]");
        current = redactEmails(current);
        current = replace(current, ID_CARD, "[REDACTED:idcard]");
        current = replace(current, PHONE, "[REDACTED:phone]");
        return current;
    }

    /**
     * 遮蔽邮箱。
     *
     * <p>刻意不用正则：邮箱形态的正则（local-part 与域名段都含点）在长串无匹配时会产生
     * 多项式回溯，CodeQL {@code java/polynomial-redos} 会报 high。这里用 {@code indexOf('@')}
     * + 字符类手写扫描，扫描过程只前进、不回退，复杂度严格 O(n)。</p>
     *
     * <p>判定口径：{@code @} 左侧至少一个 local 字符、右侧至少一个字母数字且整段域名里含至少一个点。</p>
     */
    private static String redactEmails(final String text) {
        final int n = text.length();
        final StringBuilder out = new StringBuilder(n);
        int i = 0;
        while (i < n) {
            final int at = text.indexOf('@', i);
            if (at < 0) {
                out.append(text, i, n);
                break;
            }
            int start = at;
            while (start > i && EMAIL_LOCAL_CHARS.indexOf(text.charAt(start - 1)) >= 0) {
                start--;
            }
            int end = at + 1;
            while (end < n && isEmailDomainChar(text.charAt(end))) {
                end++;
            }
            // 域名段至少含一个点（TLD 分隔），否则不当作邮箱，保持原文
            if (start < at && end > at + 1 && text.substring(at + 1, end).indexOf('.') > 0) {
                out.append(text, i, start).append("[REDACTED:email]");
                i = end;
            } else {
                out.append(text, i, at + 1);
                i = at + 1;
            }
        }
        return out.toString();
    }

    private static boolean isEmailDomainChar(final char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                || (ch >= '0' && ch <= '9') || ch == '.' || ch == '-';
    }

    private static String replace(final String text, final Pattern pattern, final String placeholder) {
        return pattern.matcher(text).replaceAll(Matcher.quoteReplacement(placeholder));
    }
}
