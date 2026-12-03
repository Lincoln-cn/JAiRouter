package org.unreal.modelrouter.router.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SemanticCacheService} 的单元测试.
 *
 * <p>覆盖：关闭时的短路、归一化、近似命中、不相似不命中、长度差过滤、
 * 按模型分桶、TTL 过期、容量淘汰、以及指标计数。</p>
 */
class SemanticCacheServiceTest {

    private SemanticCacheProperties properties;
    private SimpleMeterRegistry registry;
    private SemanticCacheService service;

    @BeforeEach
    void setUp() {
        properties = new SemanticCacheProperties();
        properties.setEnabled(true);
        properties.setMinTextLength(4);
        registry = new SimpleMeterRegistry();
        service = new SemanticCacheService(properties, registry);
    }

    @Test
    void disabledServiceNeverHitsOrStores() {
        properties.setEnabled(false);

        service.put("qwen3", "请介绍一下这个产品的功能特性", "answer");
        final Optional<Object> found = service.find("qwen3", "请介绍一下这个产品的功能特性");

        assertThat(found).isEmpty();
        assertThat(service.size()).isZero();
    }

    @Test
    void identicalTextHitsAfterPut() {
        service.put("qwen3", "请介绍一下这个产品的功能特性", "answer");

        assertThat(service.find("qwen3", "请介绍一下这个产品的功能特性")).contains("answer");
    }

    @Test
    void punctuationAndCaseAreIgnored() {
        service.put("qwen3", "What is the deployment guide?", "answer");

        assertThat(service.find("qwen3", "what is   the deployment guide")).contains("answer");
    }

    @Test
    void veryDifferentTextDoesNotHit() {
        service.put("qwen3", "请介绍一下这个产品的功能特性", "answer");

        final Optional<Object> found = service.find("qwen3", "今天天气怎么样适合出门吗");

        assertThat(found).isEmpty();
    }

    @Test
    void shortTextIsNotCached() {
        properties.setMinTextLength(12);

        service.put("qwen3", "你好", "answer");

        assertThat(service.size()).isZero();
        assertThat(service.find("qwen3", "你好")).isEmpty();
    }

    @Test
    void bucketsAreIsolatedByModel() {
        service.put("qwen3", "请介绍一下这个产品的功能特性", "answer-a");

        assertThat(service.find("other-model", "请介绍一下这个产品的功能特性")).isEmpty();
        assertThat(service.find("qwen3", "请介绍一下这个产品的功能特性")).contains("answer-a");
    }

    @Test
    void expiredEntriesAreNotReturned() {
        properties.setTtl(Duration.ofMillis(1));
        service.put("qwen3", "请介绍一下这个产品的功能特性", "answer");
        sleep(20);

        assertThat(service.find("qwen3", "请介绍一下这个产品的功能特性")).isEmpty();
    }

    @Test
    void capacityLimitEvictsOldestEntries() {
        properties.setMaxEntriesPerModel(2);
        service.put("qwen3", "第一个完全不同的问题文本内容", "a1");
        service.put("qwen3", "第二个完全不同的话题描述文字", "a2");
        service.put("qwen3", "第三个完全不同的叙述语句段落", "a3");

        assertThat(service.size()).isEqualTo(2);
        assertThat(service.find("qwen3", "第一个完全不同的问题文本内容")).isEmpty();
    }

    @Test
    void metricsCountHitsAndMisses() {
        service.put("qwen3", "请介绍一下这个产品的功能特性", "answer");

        service.find("qwen3", "请介绍一下这个产品的功能特性");
        service.find("qwen3", "完全不相干的另一个长句子啊");

        assertThat(registry.get(SemanticCacheService.METRIC_HITS + "").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(SemanticCacheService.METRIC_MISSES + "").counter().count()).isEqualTo(1.0);
    }

    @Test
    void normalizeCollapsesWhitespaceAndPunctuation() {
        assertThat(SemanticCacheService.normalize("  Hello,  World!  ")).isEqualTo("hello world");
        assertThat(SemanticCacheService.normalize(null)).isEmpty();
    }

    @Test
    void identicalTextProducesIdenticalFingerprint() {
        final String a = SemanticCacheService.normalize("请介绍一下这个产品的功能特性");
        final String b = SemanticCacheService.normalize("请介绍一下这个产品的功能特性！");

        assertThat(SemanticCacheService.simHash(a)).isEqualTo(SemanticCacheService.simHash(b));
    }

    // ---- issue #1350：采样参数不参与 SimHash，必须由单独的参数签名把关 ----

    private static final String JSON_BASE = "{\"model\":\"qwen3\",\"max_tokens\":100,"
            + "\"messages\":[{\"role\":\"user\",\"content\":\"请介绍一下这个产品的功能特性，包括部署方式和主要配置项\"}]}";

    @Test
    void differentSamplingParamsDoNotHitEvenWhenTextIsNearlyIdentical() {
        final String changed = JSON_BASE.replace("\"max_tokens\":100", "\"max_tokens\":4000");
        final InMemorySemanticCacheStore store = new InMemorySemanticCacheStore(properties);
        final SemanticCacheService upgradeService = new SemanticCacheService(properties, registry, store);

        // 直接写入条目：指纹取「changed」的指纹，保证指纹门与 token 门必然通过，
        // 于是本次判定唯一可能被拦下的原因就是参数签名（issue #1350 的检测点）
        final String normalizedChanged = SemanticCacheService.normalize(changed);
        store.put("qwen3", new SemanticCacheEntry(
                SemanticCacheService.simHash(normalizedChanged),
                SemanticCacheService.tokenCount(normalizedChanged),
                "answer-100",
                System.currentTimeMillis() + Duration.ofMinutes(5).toMillis(),
                service.paramsSignature(JSON_BASE)));

        assertThat(upgradeService.find("qwen3", changed)).isEmpty();
    }

    @Test
    void sameSamplingParamsStillHitWhenMessagesAreRePhrased() {
        final String rephrased = JSON_BASE.replace("请介绍一下这个产品的功能特性", "请介绍一下这个产品的功能特性吧");
        final InMemorySemanticCacheStore store = new InMemorySemanticCacheStore(properties);
        final SemanticCacheService upgradeService = new SemanticCacheService(properties, registry, store);
        final String normalizedRephrased = SemanticCacheService.normalize(rephrased);

        store.put("qwen3", new SemanticCacheEntry(
                SemanticCacheService.simHash(normalizedRephrased),
                SemanticCacheService.tokenCount(normalizedRephrased),
                "answer",
                System.currentTimeMillis() + Duration.ofMinutes(5).toMillis(),
                service.paramsSignature(JSON_BASE)));

        assertThat(upgradeService.find("qwen3", rephrased)).contains("answer");
    }

    @Test
    void entriesWrittenBeforeUpgradeAreNotReused() {
        final InMemorySemanticCacheStore store = new InMemorySemanticCacheStore(properties);
        final SemanticCacheService upgradeService = new SemanticCacheService(properties, registry, store);
        final String normalized = SemanticCacheService.normalize(JSON_BASE);
        // paramsSignature = 0：模拟 issue #1350 之前写入的老条目（响应形态未记录）
        store.put("legacy-scope", new SemanticCacheEntry(SemanticCacheService.simHash(normalized),
                SemanticCacheService.tokenCount(normalized), "legacy-answer",
                System.currentTimeMillis() + Duration.ofMinutes(5).toMillis()));
        // 同指纹、同 token 数、带签名的正常条目：唯一差别就是签名门
        store.put("fresh-scope", new SemanticCacheEntry(SemanticCacheService.simHash(normalized),
                SemanticCacheService.tokenCount(normalized), "fresh-answer",
                System.currentTimeMillis() + Duration.ofMinutes(5).toMillis(),
                service.paramsSignature(JSON_BASE)));

        // issue #1372: 旧条目缺签名，无法判定流式/非流式响应形态 —— 不返回，等 TTL 自然淘汰
        assertThat(upgradeService.find("legacy-scope", JSON_BASE)).isEmpty();
        // 正常条目（签名相等）仍按相似度命中
        assertThat(upgradeService.find("fresh-scope", JSON_BASE)).contains("fresh-answer");
    }

    @Test
    void plainTextRequestsAreUnaffectedByParamSignature() {
        // 非 JSON 请求体：签名恒为 0，双方都无签名时仍由 SimHash 判定（#1350 语义不回归）
        assertThat(service.paramsSignature("请介绍一下这个产品的功能特性")).isZero();
        service.put("qwen3", "What is the deployment guide?", "answer");

        assertThat(service.find("qwen3", "what is   the deployment guide")).contains("answer");
    }

    private void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
