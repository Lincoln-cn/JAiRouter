package org.unreal.modelrouter.monitor.service;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.router.cost.ModelPricingService;
import org.unreal.modelrouter.monitor.dto.TokenUsageRecordDTO;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;

import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1386：估算的 token 用量必须带上 {@code estimated} 标记落库。
 *
 * <p>后端未提供 usage 时网关按文本估算 token 用量（中文 2 字/token、英文 4 字/token），
 * 修复前估算与实报在库里无法区分，对账 / 按用量计费类统计只能全信或全不信。</p>
 *
 * <p>三件事：① 上游实报 usage ⇒ {@code estimated=false}；② 按文本估算 ⇒ {@code estimated=true}
 * （含历史调用方不带标记的 {@code null} ⇒ {@code false}）；③ V24 迁移能跑，
 * {@code estimated} 列带 {@code DEFAULT FALSE}（存量行按实报处理）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("#1386 估算的 token 用量必须标记 estimated")
class TokenUsageEstimatedFlagTest {

    private static final String H2_URL =
            "jdbc:h2:mem:token_usage_estimated_flag;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE";
    private static final String H2_USER = "sa";
    private static final String H2_PASS = "";

    @Mock
    private TokenUsageRepository tokenUsageRepository;

    private static TokenUsageRecordDTO dto(final Boolean estimated) {
        return TokenUsageRecordDTO.builder()
                .serviceType("chat")
                .modelName("gpt-4")
                .promptTokens(11L)
                .completionTokens(7L)
                .totalTokens(18L)
                .isSuccess(true)
                .occurredAt(LocalDateTime.of(2026, 12, 4, 10, 0))
                .estimated(estimated)
                .build();
    }

    private TokenUsageService service() {
        return new TokenUsageService(tokenUsageRepository, mock(ModelPricingService.class));
    }

    private TokenUsageEntity persistedEntity() {
        final ArgumentCaptor<TokenUsageEntity> captor = ArgumentCaptor.forClass(TokenUsageEntity.class);
        verify(tokenUsageRepository).save(captor.capture());
        return captor.getValue();
    }

    @Nested
    @DisplayName("落库标记")
    class MappingTests {

        @Test
        @DisplayName("估算的用量落库 estimated=true")
        void estimatedUsageIsMarked() {
            when(tokenUsageRepository.save(any(TokenUsageEntity.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            service().recordTokenUsage(dto(true));

            assertTrue(persistedEntity().isEstimated(),
                    "按文本估算的用量必须标记 estimated=true");
        }

        @Test
        @DisplayName("上游实报 usage 落库 estimated=false")
        void upstreamUsageIsNotMarked() {
            when(tokenUsageRepository.save(any(TokenUsageEntity.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            service().recordTokenUsage(dto(false));

            assertFalse(persistedEntity().isEstimated(),
                    "上游实报的用量不得标记为估算");
        }

        @Test
        @DisplayName("历史调用方不带标记（null）落库 estimated=false")
        void nullFlagIsNotMarked() {
            when(tokenUsageRepository.save(any(TokenUsageEntity.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            service().recordTokenUsage(dto(null));

            assertFalse(persistedEntity().isEstimated(),
                    "null 按 false 处理（历史调用方没有该字段）");
        }
    }

    @Nested
    @DisplayName("V24 迁移")
    class MigrationTests {

        private static Flyway flyway() {
            return Flyway.configure()
                    .dataSource(H2_URL, H2_USER, H2_PASS)
                    .locations("classpath:db/migration/h2")
                    .cleanDisabled(false)
                    .load();
        }

        @BeforeEach
        void resetDatabase() {
            final Flyway flyway = flyway();
            flyway.clean();
            flyway.migrate();
        }

        /**
         * 非空列 = service_type / model_name / occurred_at / total_tokens（V1 baseline）
         * + created_at（V8 timestamps_not_null）。
         */
        private static void insertRow(final String modelName, final String estimatedColumn,
                                      final Boolean estimated) throws Exception {
            try (Connection conn = DriverManager.getConnection(H2_URL, H2_USER, H2_PASS);
                 PreparedStatement ps = conn.prepareStatement(
                         "insert into token_usage (service_type, model_name, prompt_tokens, completion_tokens, "
                                 + "total_tokens, occurred_at, created_at" + estimatedColumn + ") "
                                 + "values ('chat', ?, 1, 2, 3, current_timestamp, current_timestamp"
                                 + (estimated == null ? "" : ", ?") + ")")) {
                ps.setString(1, modelName);
                if (estimated != null) {
                    ps.setBoolean(2, estimated);
                }
                ps.executeUpdate();
            }
        }

        private static boolean estimatedOf(final String modelName) throws Exception {
            try (Connection conn = DriverManager.getConnection(H2_URL, H2_USER, H2_PASS);
                 PreparedStatement ps = conn.prepareStatement(
                         "select estimated from token_usage where model_name = ?")) {
                ps.setString(1, modelName);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "应能查到 " + modelName);
                    return rs.getBoolean(1);
                }
            }
        }

        @Test
        @DisplayName("迁移能跑，estimated 列默认 false（存量行/不显式写按实报处理）")
        void migrationRunsAndDefaultsToFalse() throws Exception {
            insertRow("m-default", "", null);

            assertFalse(estimatedOf("m-default"),
                    "不显式写 estimated 的行必须落成 false");
        }

        @Test
        @DisplayName("estimated 显式 true/false 都能写入并读回")
        void explicitFlagsRoundTrip() throws Exception {
            insertRow("m-estimated", ", estimated", true);
            insertRow("m-plain", ", estimated", false);

            assertTrue(estimatedOf("m-estimated"), "显式 true 必须能读回");
            assertFalse(estimatedOf("m-plain"), "显式 false 必须能读回");
        }

        @Test
        @DisplayName("estimated 列 NOT NULL：显式写 NULL 被数据库拒绝")
        void estimatedColumnIsNotNull() throws Exception {
            try (Connection conn = DriverManager.getConnection(H2_URL, H2_USER, H2_PASS);
                 Statement st = conn.createStatement()) {
                Exception rejected = null;
                try {
                    st.executeUpdate("insert into token_usage (service_type, model_name, total_tokens, "
                            + "occurred_at, created_at, estimated) "
                            + "values ('chat', 'm-null-flag', 3, current_timestamp, current_timestamp, null)");
                } catch (Exception ex) {
                    rejected = ex;
                }
                assertTrue(rejected != null,
                        "estimated NOT NULL：显式写 NULL 必须被数据库拒绝（与实体 @Column(nullable=false) 对齐）");
            }
        }
    }
}
