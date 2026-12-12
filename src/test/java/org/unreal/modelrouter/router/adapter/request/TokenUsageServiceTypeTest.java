package org.unreal.modelrouter.router.adapter.request;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.router.cost.ModelPricingService;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.monitor.service.TokenUsageRecorder;
import org.unreal.modelrouter.monitor.service.TokenUsageService;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #1369：{@code token_usage.serviceType} 不得固定为 {@code "CHAT"}。
 *
 * <p>修复点：{@code TokenUsageExtractor.recordUsage} 与流式
 * {@code StreamingRequestProcessor.recordTokenUsage} 原本硬编码 {@code "CHAT"}，
 * 导致 embedding / rerank 等用量全部混入 CHAT 分组。修复后按调用方的
 * {@code ServiceType.name()} 落库，与 {@code call_history.serviceType} 同口径；
 * 查询侧 {@code findByServiceType} 用 {@code UPPER()} 统一比较，兼容存量大写行。</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@DisplayName("token_usage.serviceType 口径与大小写查询（#1369）")
class TokenUsageServiceTypeTest {

    private static final String EMBEDDING_BODY =
            "{\"model\":\"text-embedding-3-small\",\"usage\":{\"prompt_tokens\":8,"
                    + "\"completion_tokens\":0,\"total_tokens\":8}}";
    private static final String EMBEDDING_REQUEST =
            "{\"model\":\"text-embedding-3-small\",\"input\":[\"你好\"]}";

    @Autowired
    private TokenUsageRepository tokenUsageRepository;

    private TokenUsageExtractor extractor;

    @BeforeEach
    void setUp() {
        final TokenUsageService service = new TokenUsageService(tokenUsageRepository, mock(ModelPricingService.class));
        final TokenUsageRecorder recorder = new TokenUsageRecorder(service);
        extractor = new TokenUsageExtractor(new ObjectMapper(), recorder, null, null, null);
    }

    @Test
    @DisplayName("embedding 请求落库后 serviceType 是 embedding，且小写/大写查询都能查到")
    void embeddingRequestRecordsEmbeddingServiceType() {
        // 与 call_history 同口径：serviceType.name()（ModelServiceRegistry.ServiceType 是小写常量）
        extractor.extractAndRecordTokenUsage(EMBEDDING_BODY, EMBEDDING_REQUEST,
                ModelServiceRegistry.ServiceType.embedding.name(), "openai", "inst-1", null, null);

        final List<TokenUsageEntity> rows = tokenUsageRepository.findAll();
        assertEquals(1, rows.size(), "embedding 请求必须落库 1 行");
        final String recorded = rows.get(0).getServiceType();
        assertEquals(ModelServiceRegistry.ServiceType.embedding.name(), recorded,
                "落库值必须等于 ServiceType.name()（与 call_history 同口径）");
        assertEquals("embedding", recorded);
        assertNotEquals("CHAT", recorded, "#1369：serviceType 不得再固定为 CHAT");

        // 任务验证要求：小写查询能查到；UPPER() 让大写查询同样命中
        assertEquals(1, tokenUsageRepository.findByServiceType("embedding").size(),
                "findByServiceType(\"embedding\")（小写）必须能查到该行");
        assertEquals(1, tokenUsageRepository.findByServiceType("EMBEDDING").size(),
                "findByServiceType(\"EMBEDDING\")（大写）也必须命中（UPPER 兼容）");
        assertTrue(tokenUsageRepository.findByServiceType("CHAT").isEmpty(),
                "embedding 用量不得混入 CHAT 分组");
    }

    @Test
    @DisplayName("findByServiceType 大小写不敏感：新口径与存量 CHAT 行都能按任意大小写查到")
    void findByServiceTypeIsCaseInsensitiveForNewAndLegacyRows() {
        saveRow(ModelServiceRegistry.ServiceType.embedding.name(), "text-embedding-3-small");
        saveRow("CHAT", "gpt-4o"); // 存量口径：#1369 修复前硬编码写入值

        assertEquals(1, tokenUsageRepository.findByServiceType("embedding").size());
        assertEquals(1, tokenUsageRepository.findByServiceType("EMBEDDING").size(),
                "大写查询也必须命中新口径行");
        assertEquals(1, tokenUsageRepository.findByServiceType("CHAT").size(),
                "存量 CHAT 行仍可按大写查到");
        assertEquals(1, tokenUsageRepository.findByServiceType("chat").size(),
                "存量 CHAT 行也要能按小写查到");

        final List<TokenUsageEntity> embeddingRows = tokenUsageRepository.findByServiceType("embedding");
        assertEquals("text-embedding-3-small", embeddingRows.get(0).getModelName(),
                "按服务类型查询不得混入 CHAT 行（#1369 症状）");
    }

    private void saveRow(final String serviceType, final String modelName) {
        tokenUsageRepository.save(TokenUsageEntity.builder()
                .traceId("t-" + modelName)
                .serviceType(serviceType)
                .modelName(modelName)
                .provider("openai")
                .instanceName("inst-1")
                .promptTokens(5L)
                .completionTokens(3L)
                .totalTokens(8L)
                .isSuccess(true)
                .occurredAt(LocalDateTime.of(2026, 12, 3, 10, 0))
                .build());
    }
}
