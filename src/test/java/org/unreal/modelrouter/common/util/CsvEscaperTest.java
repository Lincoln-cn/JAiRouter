package org.unreal.modelrouter.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("CsvEscaper 单元测试")
class CsvEscaperTest {

    @Test
    @DisplayName("null 输出空串，普通文本原样输出")
    void testPlain() {
        assertEquals("", CsvEscaper.escape(null));
        assertEquals("chat/completions", CsvEscaper.escape("chat/completions"));
    }

    @Test
    @DisplayName("逗号、引号、换行、回车按 RFC 4180 加引号并翻倍引号")
    void testRfc4180() {
        assertEquals("\"a,b\"", CsvEscaper.escape("a,b"));
        assertEquals("\"a\"\"b\"", CsvEscaper.escape("a\"b"));
        assertEquals("\"a\nb\"", CsvEscaper.escape("a\nb"));
        assertEquals("\"a\rb\"", CsvEscaper.escape("a\rb"));
    }

    @Test
    @DisplayName("公式前缀（含前导空白后的前缀）前置单引号")
    void testFormulaPrefix() {
        assertEquals("'=1+1", CsvEscaper.escape("=1+1"));
        assertEquals("'+SUM(A1)", CsvEscaper.escape("+SUM(A1)"));
        assertEquals("'-2+3", CsvEscaper.escape("-2+3"));
        assertEquals("'@cmd", CsvEscaper.escape("@cmd"));
        assertEquals("' =1+1", CsvEscaper.escape(" =1+1"));
        assertEquals("'\t=1+1", CsvEscaper.escape("\t=1+1"));
    }
}
