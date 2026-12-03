package org.unreal.modelrouter.persistence.jpa.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1388：按 API Key 统计 token 用量必须排除 {@code api_key_id} 为空的行。
 *
 * <p>JWT 身份调用不带 API Key（{@code apiKeyId = null}）；若分组查询不排 {@code null}，
 * 这些行会聚成一个 {@code null} 分组混进「按 Key 统计」的榜单。</p>
 *
 * <p>现状核对（2026-12-04）：{@link TokenUsageRepository#countTokensByApiKey} 自 1bdd51fb
 * （2025-05-08）起已含 {@code AND t.apiKeyId IS NOT NULL}，与同族 {@code countTokensByProvider}
 * 对齐 —— issue 描述的缺口不存在。本测试为**回归钉**：锁定「只统计有值的、无 null 分组」
 * 这一口径，防止将来改查询时退化。</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@DisplayName("按 API Key 统计 token 排除空值分组（#1388）")
class TokenUsageRepositoryApiKeyGroupingTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 4, 0, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 4, 23, 59);

    @Autowired
    private TokenUsageRepository repository;

    private static TokenUsageEntity row(final String apiKeyId, final long tokens) {
        return TokenUsageEntity.builder()
                .serviceType("chat")
                .modelName("gpt-4")
                .promptTokens(tokens / 2)
                .completionTokens(tokens - tokens / 2)
                .totalTokens(tokens)
                .apiKeyId(apiKeyId)
                .isSuccess(true)
                .occurredAt(LocalDateTime.of(2026, 12, 4, 10, 0))
                .build();
    }

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        repository.saveAll(List.of(
                row(null, 100L),       // JWT 身份调用：无 API Key
                row(null, 50L),        // JWT 身份调用：无 API Key
                row("key-a", 30L),
                row("key-b", 40L)));
    }

    @Test
    @DisplayName("api_key_id 为空的行不得形成 null 分组")
    void nullApiKeyIdIsExcluded() {
        final List<Object[]> rows = repository.countTokensByApiKey(START, END);

        assertTrue(rows.stream().noneMatch(r -> r[0] == null),
                "JWT 身份调用（apiKeyId=null）不得进按 Key 分组，实际: " + rows.size() + " 行");
        assertEquals(2, rows.size(), "只应有 key-a / key-b 两组");
    }

    @Test
    @DisplayName("有值的行按 Key 聚合统计")
    void valuedRowsAreAggregated() {
        final List<Object[]> rows = repository.countTokensByApiKey(START, END);

        assertEquals(2, rows.size());
        for (Object[] row : rows) {
            final String apiKeyId = (String) row[0];
            final Long total = (Long) row[1];
            if ("key-a".equals(apiKeyId)) {
                assertEquals(30L, total, "key-a 的 token 用量");
            } else if ("key-b".equals(apiKeyId)) {
                assertEquals(40L, total, "key-b 的 token 用量");
            } else {
                throw new AssertionError("意外的分组: " + apiKeyId);
            }
        }
    }
}
