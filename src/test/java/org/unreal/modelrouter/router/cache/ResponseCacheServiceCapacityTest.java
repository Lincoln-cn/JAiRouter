package org.unreal.modelrouter.router.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.ResponseCacheProperties;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #1434: ResponseCacheService 的容量淘汰此前没有任何测试守着。
 *
 * <p>核实结论：容量上限由底层 {@link CacheStore} 决定，{@link ResponseCacheService} 本身
 * 不做淘汰；当前唯一生产实现 {@link CaffeineCacheStore} 以
 * {@link ResponseCacheProperties#getMaxSize()}（默认 10000）作为 Caffeine maximumSize 上限。
 * {@link CaffeineCacheStore#size()} 先 {@code cache.cleanUp()} 同步淘汰再计数，
 * 故「写入超过上限后 size 不超上限」的断言确定性成立、不会 flaky。
 */
class ResponseCacheServiceCapacityTest {

    private static final int MAX_SIZE = 10;

    @Test
    @DisplayName("#1434: 写入超过上限后缓存条目数被压回 maxSize（容量上限由 CacheStore 承载）")
    void sizeNeverExceedsConfiguredMaxSize() {
        final ResponseCacheProperties properties = new ResponseCacheProperties();
        properties.setEnabled(true);
        properties.setMaxSize(MAX_SIZE);
        final ResponseCacheService service =
                new ResponseCacheService(new CaffeineCacheStore(properties), properties, null);

        final int written = MAX_SIZE * 10;
        for (int i = 0; i < written; i++) {
            service.store("rc:chat:model-" + i + ":hash", "payload-" + i);
        }

        assertTrue(service.size() <= MAX_SIZE,
                "写入 " + written + " 条（maxSize=" + MAX_SIZE + "）后条目数必须被压回上限，实际 " + service.size());
        assertTrue(service.size() < written,
                "上限淘汰必须真实发生（反空转），实际 " + service.size());
    }
}
