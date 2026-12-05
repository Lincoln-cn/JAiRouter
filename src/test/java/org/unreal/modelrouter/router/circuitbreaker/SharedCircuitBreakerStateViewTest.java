package org.unreal.modelrouter.router.circuitbreaker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨副本熔断打开视图的纯逻辑（#1462）.
 *
 * @since 3.9.4
 */
@DisplayName("跨副本熔断打开视图（#1462）")
class SharedCircuitBreakerStateViewTest {

    @Test
    @DisplayName("本副本打开的实例在解除时刻之前一直视为打开")
    void localOpenIsVisibleUntilExpiry() {
        final SharedCircuitBreakerStateView view = new SharedCircuitBreakerStateView();
        final long now = System.currentTimeMillis();

        view.markLocalOpen("inst-1", now + 60_000);

        assertTrue(view.isOpen("inst-1", now));
        assertTrue(view.isOpen("inst-1", now + 59_999));
        assertFalse(view.isOpen("inst-1", now + 60_000), "到期时刻即视为解除");
    }

    @Test
    @DisplayName("远端快照只保留未过期条目，替换而非累加")
    void remoteSnapshotReplacesAndFiltersExpired() {
        final SharedCircuitBreakerStateView view = new SharedCircuitBreakerStateView();
        final long now = System.currentTimeMillis();

        view.updateRemote(Map.of("a", now + 30_000, "b", now - 1), now);
        assertTrue(view.isOpen("a", now));
        assertFalse(view.isOpen("b", now), "已过期条目不得生效");

        view.updateRemote(Map.of("c", now + 30_000), now);
        assertFalse(view.isOpen("a", now), "新快照应替换旧视图，而不是累加");
        assertTrue(view.isOpen("c", now));
    }

    @Test
    @DisplayName("发布集只含未过期条目，并清理本地过期项")
    void collectPublishableDropsExpired() {
        final SharedCircuitBreakerStateView view = new SharedCircuitBreakerStateView();
        final long now = System.currentTimeMillis();

        view.markLocalOpen("alive", now + 5_000);
        view.markLocalOpen("dead", now - 1);

        final Map<String, Long> publishable = view.collectPublishable(now);
        assertEquals(Map.of("alive", now + 5_000), publishable);
        assertFalse(view.isOpen("dead", now));
    }

    @Test
    @DisplayName("空键与非法时刻不进入视图")
    void invalidInputsAreIgnored() {
        final SharedCircuitBreakerStateView view = new SharedCircuitBreakerStateView();
        final long now = System.currentTimeMillis();

        view.markLocalOpen(null, now + 1_000);
        view.markLocalOpen("", now + 1_000);
        view.markLocalOpen("inst", 0L);

        assertFalse(view.isOpen(null, now));
        assertFalse(view.isOpen("", now));
        assertFalse(view.isOpen("inst", now));
    }

    @Test
    @DisplayName("清空后不再有任何打开信号")
    void clearAllRemovesSignals() {
        final SharedCircuitBreakerStateView view = new SharedCircuitBreakerStateView();
        final long now = System.currentTimeMillis();
        view.markLocalOpen("inst", now + 60_000);
        view.updateRemote(Map.of("other", now + 60_000), now);

        view.clearAll();

        assertFalse(view.isOpen("inst", now));
        assertFalse(view.isOpen("other", now));
    }
}
