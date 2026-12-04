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

    /** 邮箱 */
    // 域名段不含点、点由 (\.[...]+)* 显式吃掉：避免 [A-Za-z0-9.-]+ 与后续 \. 之间的
    // 歧义回溯（CodeQL java/polynomial-redos，high）。
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}");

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
        current = replace(current, EMAIL, "[REDACTED:email]");
        current = replace(current, ID_CARD, "[REDACTED:idcard]");
        current = replace(current, PHONE, "[REDACTED:phone]");
        return current;
    }

    private static String replace(final String text, final Pattern pattern, final String placeholder) {
        return pattern.matcher(text).replaceAll(Matcher.quoteReplacement(placeholder));
    }
}
