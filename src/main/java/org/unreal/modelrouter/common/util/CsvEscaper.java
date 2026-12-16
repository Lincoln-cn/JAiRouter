package org.unreal.modelrouter.common.util;

/**
 * CSV 字段转义工具（RFC 4180 + 公式前缀防护）。
 *
 * <p>导出数据可能包含用户可控或配置来源的文本；按 RFC 4180 处理引号、逗号和换行，
 * 并把可能被表格软件解释为公式的前导字符前置单引号（CWE-1236）。</p>
 *
 * @since 3.10.1
 */
public final class CsvEscaper {

    private static final String FORMULA_PREFIXES = "=+-@";

    private CsvEscaper() {
    }

    /**
     * 转义单个 CSV 字段。
     *
     * @param value 原始字段值，null 视为空串
     * @return 可安全写入 CSV 单元格的字段
     */
    public static String escape(final String value) {
        if (value == null) {
            return "";
        }
        String safe = value;
        final String trimmed = safe.stripLeading();
        final char first = safe.isEmpty() ? '\0' : safe.charAt(0);
        final char firstNonWhitespace = trimmed.isEmpty() ? '\0' : trimmed.charAt(0);
        if (FORMULA_PREFIXES.indexOf(first) >= 0 || first == '\t' || first == '\r'
                || FORMULA_PREFIXES.indexOf(firstNonWhitespace) >= 0) {
            safe = "'" + value;
        }
        if (safe.indexOf(',') >= 0 || safe.indexOf('"') >= 0
                || safe.indexOf('\n') >= 0 || safe.indexOf('\r') >= 0) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }
}
