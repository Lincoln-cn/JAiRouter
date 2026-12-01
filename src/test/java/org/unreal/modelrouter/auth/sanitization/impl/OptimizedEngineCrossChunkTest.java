package org.unreal.modelrouter.auth.sanitization.impl;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.model.RuleType;
import org.unreal.modelrouter.auth.security.model.SanitizationRule;
import org.unreal.modelrouter.auth.security.model.SanitizationStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 大内容跨块边界脱敏（issue #1291(a)）.
 *
 * <p>缺陷：超过 1 MiB 的内容走 8KB 分块逐块匹配，跨块边界的匹配（敏感词被切在
 * 两块之间）会漏掉 —— 敏感词静默漏网。修复：超阈值内容改走单遍全文链式匹配，
 * 与小内容路径零行为差异；并以 {@code largeContentCount} 计数让超阈值不静默。</p>
 *
 * <p>A/B 反证：还原「8KB 分块逐块匹配」旧行为后，OBC-001 与 OBC-002 必须变红
 * （跨块词漏掉 / 计数不再产生）。</p>
 */
@DisplayName("大内容跨块边界脱敏（#1291(a)）")
class OptimizedEngineCrossChunkTest {

    /** 旧行为的分块宽度（8KB）：跨块词按此对齐构造。 */
    private static final int CHUNK = 8192;

    private static final String SECRET = "SECRETWORD";

    private static SanitizationRule secretRule() {
        return SanitizationRule.builder()
                .ruleId("obc-secret")
                .type(RuleType.SENSITIVE_WORD)
                .pattern(SECRET)
                .strategy(SanitizationStrategy.REPLACE)
                .enabled(true)
                .priority(1)
                .build();
    }

    /**
     * 构造「正好跨 8KB 分块边界」的敏感词 + 超过 1 MiB 的总长：
     * 块 1（[0, 8192)）结尾是 SECRE，块 2 开头是 TWORD。
     */
    private static String contentWithBoundarySecret() {
        // 词两侧各放一个空格：SENSITIVE_WORD 的 pattern 带 \b 词边界，两侧紧贴字母不会命中
        final StringBuilder sb = new StringBuilder();
        sb.append("a".repeat(CHUNK - 6));
        sb.append(' ');
        sb.append(SECRET);
        sb.append(' ');
        sb.append("b".repeat(1024 * 1024));
        return sb.toString();
    }

    @Test
    @DisplayName("OBC-001 正好跨 8KB 块边界的敏感词仍被替换（旧行为漏掉）")
    void replacesSecretSplitAcrossChunkBoundary() {
        final OptimizedSanitizationRuleEngine engine = new OptimizedSanitizationRuleEngine();

        final String result = engine
                .applySanitizationRules(contentWithBoundarySecret(), List.of(secretRule()), "text/plain")
                .block();

        assertThat(result).isNotNull();
        assertThat(result).doesNotContain(SECRET);
        assertThat(result).contains("[REDACTED]");
    }

    @Test
    @DisplayName("OBC-002 超阈值不静默：单遍全文脱敏触发计数")
    void countsLargeContentPasses() {
        final OptimizedSanitizationRuleEngine engine = new OptimizedSanitizationRuleEngine();
        assertThat(engine.getLargeContentCount()).isZero();

        engine.applySanitizationRules(contentWithBoundarySecret(), List.of(secretRule()), "text/plain")
                .block();

        assertThat(engine.getLargeContentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("OBC-003 未超阈值内容仍走内存路径：多规则链式替换语义不变（回归）")
    void smallContentChainSemanticsUnchanged() {
        final OptimizedSanitizationRuleEngine engine = new OptimizedSanitizationRuleEngine();
        final SanitizationRule replaceRule = SanitizationRule.builder()
                .ruleId("obc-r1")
                .type(RuleType.CUSTOM_REGEX)
                .pattern("foo")
                .strategy(SanitizationStrategy.REPLACE)
                .replacementText("BAR")
                .enabled(true)
                .priority(1)
                .build();
        final SanitizationRule maskRule = SanitizationRule.builder()
                .ruleId("obc-r2")
                .type(RuleType.CUSTOM_REGEX)
                .pattern("BAR")
                .strategy(SanitizationStrategy.MASK)
                .enabled(true)
                .priority(2)
                .build();

        final String result = engine
                .applySanitizationRules("say foo now", List.of(replaceRule, maskRule), "text/plain")
                .block();

        // 链式语义：第一条把 foo 换成 BAR，第二条再把 BAR 打码（不是各改各的原文）；MASK 按匹配长度逐字符打码
        assertThat(result).isEqualTo("say *** now");
        assertThat(engine.getLargeContentCount()).isZero();
    }
}
