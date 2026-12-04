package org.unreal.modelrouter.pii;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import org.unreal.modelrouter.persistence.jpa.repository.PiiTokenVaultRepository;
import reactor.test.StepVerifier;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1395：可逆脱敏的「脱敏失败 / 还原失败」必须留下审计记录，
 * 而不是只有一行 warn 日志（事后无法回答「有没有敏感内容以明文出去过」）。
 *
 * <p>A/B：把 {@code ReversiblePiiService} 里两处 {@code auditFailure(...)} 调用去掉，
 * 本类 AUD-001 / AUD-002 立刻变红。</p>
 */
@DisplayName("#1395 可逆脱敏失败审计")
class PiiAuditFailureTest {

    private PiiTokenVaultRepository repository;
    private PiiAuditService auditService;
    private ReversiblePiiService service;

    @BeforeEach
    void setUp() {
        repository = mock(PiiTokenVaultRepository.class);
        auditService = mock(PiiAuditService.class);
        final PiiProperties properties = new PiiProperties();
        properties.setEnabled(true);
        final PiiProperties.Rule rule = new PiiProperties.Rule();
        rule.setName("phone");
        rule.setPattern("\\b1[3-9]\\d{9}\\b");
        properties.setRules(List.of(rule));
        service = new ReversiblePiiService(repository, mock(RecordContentCipher.class), properties);
        service.setPiiAuditService(auditService);
    }

    @Test
    @DisplayName("AUD-001 脱敏失败（落库异常）→ 记一条 TOKENIZE 失败审计")
    void tokenizeFailureRecordsAudit() {
        when(repository.saveAll(any())).thenThrow(new IllegalStateException("vault db unavailable"));

        StepVerifier.create(service.tokenize("scope-1", "我的手机号是13800138000"))
                .expectError(IllegalStateException.class)
                .verify();

        verify(auditService).recordFailure(eq("scope-1"), eq("TOKENIZE"), eq("IllegalStateException"));
    }

    @Test
    @DisplayName("AUD-002 还原失败（查询异常）→ 记一条 DETOKENIZE 失败审计，响应仍按占位符原样返回")
    void detokenizeFailureRecordsAudit() {
        when(repository.findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class)))
                .thenThrow(new IllegalStateException("vault db unavailable"));

        StepVerifier.create(service.detokenize("scope-2", "我的手机号是[PII_1]"))
                .expectNext("我的手机号是[PII_1]")
                .verifyComplete();

        verify(auditService).recordFailure(eq("scope-2"), eq("DETOKENIZE"), eq("IllegalStateException"));
    }

    @Test
    @DisplayName("AUD-003 正常路径不产生失败审计（防止把成功也记成失败）")
    void successPathDoesNotRecordFailure() {
        when(repository.findByScopeIdAndExpiresAtAfter(anyString(), any(LocalDateTime.class)))
                .thenReturn(List.of());

        StepVerifier.create(service.detokenize("scope-3", "没有占位符"))
                .expectNext("没有占位符")
                .verifyComplete();

        verify(auditService, never()).recordFailure(any(), any(), any());
    }
}
