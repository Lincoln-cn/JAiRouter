/**
 * issue #1343 配套测试：配置变更审计的敏感值脱敏。
 */
package org.unreal.modelrouter.auth.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConfigChangeAuditMasker} 的脱敏契约（issue #1343）。
 *
 * <p>审计表不保存凭证原文：密码、密钥、token、连接串口令落库前必须打码，
 * 业务配置值（adapter、实例名等）则必须<b>保留原文</b> —— 审计的价值就在「改了什么」。</p>
 */
class ConfigChangeAuditMaskerTest {

    // ==================== 键名命中：打码且保留可辨识形态 ====================

    @Test
    @DisplayName("#1343: password 值打码，业务键保留原文")
    void masksSensitiveValueAndKeepsBusinessValue() {
        final Map<String, Object> config = new LinkedHashMap<>();
        config.put("adapter", "openai");
        config.put("password", "SuperSecret123");

        final Map<String, Object> masked = ConfigChangeAuditMasker.mask(config);

        assertEquals("openai", masked.get("adapter"), "业务配置值必须保留原文，否则审计无意义");
        // 长度 14 ≥ 门槛 12 ⇒ 前 2 后 2，中间打码
        assertEquals("Su***23", masked.get("password"));
    }

    @Test
    @DisplayName("#1343: 短敏感值整值打码（保留首尾几近泄漏全长）")
    void masksShortSensitiveValueCompletely() {
        final Map<String, Object> masked = ConfigChangeAuditMasker.mask(Map.of("apiKey", "abc"));

        assertEquals("***", masked.get("apiKey"));
    }

    @Test
    @DisplayName("#1343: 敏感键命中后结构保留、叶子全部打码")
    void keepsStructureButMasksEveryLeafUnderSensitiveKey() {
        final Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("read", "abcd1234efgh");
        tokens.put("write", "wxyz9876abcd");
        final Map<String, Object> masked = ConfigChangeAuditMasker.mask(Map.of("tokens", tokens));

        @SuppressWarnings("unchecked")
        final Map<String, Object> maskedTokens = (Map<String, Object>) masked.get("tokens");
        assertEquals("ab***gh", maskedTokens.get("read"), "敏感节点下的叶子按长度打码");
        assertEquals("wx***cd", maskedTokens.get("write"));
    }

    // ==================== 连接串 / 查询参数口令 ====================

    @Test
    @DisplayName("#1343: 连接串里的口令打码，即便键名是 url")
    void masksConnectionStringPassword() {
        final Map<String, Object> masked = ConfigChangeAuditMasker.mask(
                Map.of("url", "postgres://admin:S3cr3tPass@db.internal:5432/router"));

        assertEquals("postgres://admin:***@db.internal:5432/router", masked.get("url"));
    }

    @Test
    @DisplayName("#1343: 查询参数里的 token 打码")
    void masksQueryParamSecret() {
        final Map<String, Object> masked = ConfigChangeAuditMasker.mask(
                Map.of("url", "https://api.example.com/v1?token=abcd1234efgh&region=cn"));

        assertEquals("https://api.example.com/v1?token=***&region=cn", masked.get("url"));
    }

    // ==================== 拆词判定：不过度误伤 ====================

    @Test
    @DisplayName("#1343: 拆词命中 api_key / X-Api-Key，但 monkey / keyboard 不算 key")
    void tokenizesKeyNamesInsteadOfSubstringMatching() {
        assertTrue(ConfigChangeAuditMasker.isSensitiveKey("api_key"));
        assertTrue(ConfigChangeAuditMasker.isSensitiveKey("X-Api-Key"));
        assertTrue(ConfigChangeAuditMasker.isSensitiveKey("dbPassword"));
        assertTrue(ConfigChangeAuditMasker.isSensitiveKey("tokens"), "复数同样命中，否则 tokens: {read:...} 明文落库");
        assertTrue(ConfigChangeAuditMasker.isSensitiveKey("keys"));
        assertFalse(ConfigChangeAuditMasker.isSensitiveKey("monkey"), "monkey 不该被当成 key");
        assertFalse(ConfigChangeAuditMasker.isSensitiveKey("keyboardLayout"), "keyboard 不是 key");
        assertFalse(ConfigChangeAuditMasker.isSensitiveKey("status"), "status 去尾 s 不是敏感词");
    }

    // ==================== 递归覆盖配置树 ====================

    @Test
    @DisplayName("#1343: instances 列表里的凭证递归打码")
    void recursesIntoListsOfInstances() {
        final Map<String, Object> instance = new LinkedHashMap<>();
        instance.put("name", "gpt-4");
        instance.put("apiKey", "abcd1234efgh");
        final Map<String, Object> masked = ConfigChangeAuditMasker.mask(Map.of("instances", List.of(instance)));

        @SuppressWarnings("unchecked")
        final List<Object> instances = (List<Object>) masked.get("instances");
        @SuppressWarnings("unchecked")
        final Map<String, Object> maskedInstance = (Map<String, Object>) instances.get(0);
        assertEquals("gpt-4", maskedInstance.get("name"));
        assertEquals("ab***gh", maskedInstance.get("apiKey"));
    }

    @Test
    @DisplayName("#1343: 脱敏只产出副本，入参不被修改（业务写入仍存原文）")
    void doesNotMutateInput() {
        final Map<String, Object> config = new LinkedHashMap<>();
        config.put("password", "SuperSecret123");
        config.put("adapter", "openai");
        final Map<String, Object> original = new LinkedHashMap<>(config);
        final List<Object> untouchedList = new ArrayList<>(List.of("a"));
        config.put("items", untouchedList);

        ConfigChangeAuditMasker.mask(config);

        assertEquals(original.get("password"), config.get("password"), "入参被就地修改会污染业务写入");
        assertEquals(original.get("adapter"), config.get("adapter"));
    }

    @Test
    @DisplayName("#1343: null 入参返回 null，不抛异常")
    void nullInputStaysNull() {
        assertNull(ConfigChangeAuditMasker.mask(null));
    }

    // ==================== 列宽截断（varchar(255)，不改表结构） ====================

    @Test
    @DisplayName("#1343: 超长值截断到列宽并带截断标记")
    void fitsLongValueIntoVarcharColumn() {
        final String fitted = ConfigChangeAuditMasker.fitToColumn("x".repeat(400));

        assertTrue(fitted.length() <= 255, "old_value/new_value 是 varchar(255)，超长必须截断");
        assertTrue(fitted.endsWith("...[TRUNCATED]"), "截断要留痕，否则审计员以为配置就长这样");
    }

    @Test
    @DisplayName("#1343: 未超长的值原样返回")
    void keepsShortValueAsIs() {
        assertEquals("{\"a\":1}", ConfigChangeAuditMasker.fitToColumn("{\"a\":1}"));
    }
}
