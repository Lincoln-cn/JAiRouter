package org.unreal.modelrouter.monitor.dto;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TokenUsageRecordDTO} 的字段约束（#1263 第 14 条）。
 *
 * <p>该 DTO 是 {@code POST /api/token-usage/record} 与 {@code /record/batch} 的请求体，
 * 此前没有任何约束注解：token 数可以传负数、{@code occurredAt} 可以传到未来，
 * 而服务层原样落库。这里直接校验 DTO 上的注解，不经过 Web 层。</p>
 *
 * @author JAiRouter Team
 */
@DisplayName("Token 用量 DTO 字段约束（#1263）")
class TokenUsageRecordDtoValidationTest {

    private static final Validator VALIDATOR =
            Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    @DisplayName("VLD-1263-001 负的 promptTokens 被拒绝")
    void negativePromptTokensIsRejected() {
        final Set<ConstraintViolation<TokenUsageRecordDTO>> violations =
                VALIDATOR.validate(TokenUsageRecordDTO.builder().promptTokens(-1L).build());
        assertFalse(violations.isEmpty(), "负的输入 token 数必须被拒绝");
        assertTrue(violations.stream().anyMatch(v -> v.getPropertyPath().toString().equals("promptTokens")),
                "违规项应指向 promptTokens");
    }

    @Test
    @DisplayName("VLD-1263-002 负的 totalTokens 被拒绝")
    void negativeTotalTokensIsRejected() {
        final Set<ConstraintViolation<TokenUsageRecordDTO>> violations =
                VALIDATOR.validate(TokenUsageRecordDTO.builder().totalTokens(-42L).build());
        assertFalse(violations.isEmpty(), "负的总 token 数必须被拒绝");
    }

    @Test
    @DisplayName("VLD-1263-003 负的 responseTimeMs 被拒绝")
    void negativeResponseTimeIsRejected() {
        final Set<ConstraintViolation<TokenUsageRecordDTO>> violations =
                VALIDATOR.validate(TokenUsageRecordDTO.builder().responseTimeMs(-5L).build());
        assertFalse(violations.isEmpty(), "负的响应时间必须被拒绝");
    }

    @Test
    @DisplayName("VLD-1263-004 未来的 occurredAt 被拒绝")
    void futureOccurredAtIsRejected() {
        final Set<ConstraintViolation<TokenUsageRecordDTO>> violations =
                VALIDATOR.validate(TokenUsageRecordDTO.builder()
                        .occurredAt(LocalDateTime.now().plusDays(1))
                        .build());
        assertFalse(violations.isEmpty(), "未来的请求时间必须被拒绝");
    }

    @Test
    @DisplayName("VLD-1263-005 合法值与不传字段都能通过（保持兼容）")
    void validAndAbsentFieldsPass() {
        assertTrue(VALIDATOR.validate(TokenUsageRecordDTO.builder().build()).isEmpty(),
                "不传这些字段时应通过，否则会破坏既有调用方");
        assertTrue(VALIDATOR.validate(TokenUsageRecordDTO.builder()
                .promptTokens(10L).completionTokens(20L).totalTokens(30L)
                .responseTimeMs(120L).occurredAt(LocalDateTime.now().minusSeconds(1))
                .build()).isEmpty(), "合法值应通过");
    }
}
