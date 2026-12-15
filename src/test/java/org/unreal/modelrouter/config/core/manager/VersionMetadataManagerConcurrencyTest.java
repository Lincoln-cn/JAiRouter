package org.unreal.modelrouter.config.core.manager;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.version.ConfigMetadata;
import org.unreal.modelrouter.config.version.VersionInfo;

/**
 * 配置版本元数据并发安全测试（#1918）。
 */
class VersionMetadataManagerConcurrencyTest {

    private static VersionInfo info(final int version) {
        VersionInfo v = new VersionInfo();
        v.setVersion(version);
        return v;
    }

    @Test
    void saveVersionHistoryStoresDefensiveCopy() {
        VersionMetadataManager manager = new VersionMetadataManager();
        List<VersionInfo> input = new ArrayList<>();
        input.add(info(1));
        manager.saveVersionHistory("k", input);

        input.add(info(2));
        assertThat(manager.getVersionHistory("k")).hasSize(1);

        manager.getVersionHistory("k").add(info(3));
        assertThat(manager.getVersionHistory("k")).hasSize(1);
    }

    @Test
    void concurrentHistoryAddsAndMetadataUpdatesKeepCounts() throws Exception {
        VersionMetadataManager manager = new VersionMetadataManager();
        manager.getOrCreateMetadata("k");
        int threads = 8;
        int perThread = 500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int base = t * perThread;
            final String user = "u" + t;
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    int version = base + i + 1;
                    manager.updateMetadataVersion("k", version, user);
                    manager.addVersionToHistory("k", info(version));
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        ConfigMetadata metadata = manager.getMetadata("k");
        assertThat(metadata.getTotalVersions()).isEqualTo(threads * perThread);
        assertThat(metadata.getExistingVersions()).hasSize(threads * perThread);
        assertThat(manager.getVersionHistory("k")).hasSize(threads * perThread);
    }

    @Test
    void concurrentHistoryReadsDoNotThrow() throws Exception {
        VersionMetadataManager manager = new VersionMetadataManager();
        int total = 4000;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Future<?> writer = pool.submit(() -> {
            try {
                start.await();
                for (int i = 1; i <= total; i++) {
                    manager.addVersionToHistory("k", info(i));
                }
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            }
            return null;
        });
        Future<?> reader = pool.submit(() -> {
            try {
                start.await();
                for (int i = 0; i < total; i++) {
                    manager.getVersionDetail("k", i + 1);
                    manager.getVersionHistory("k");
                }
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            }
            return null;
        });
        start.countDown();
        writer.get(30, TimeUnit.SECONDS);
        reader.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(error.get()).isNull();
    }
}
