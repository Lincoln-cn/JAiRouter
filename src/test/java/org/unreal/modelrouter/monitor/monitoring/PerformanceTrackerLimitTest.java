package org.unreal.modelrouter.monitor.monitoring;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.config.core.MonitoringProperties;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * issue #1926：负数 limit 不得让性能热点查询抛越界异常。
 */
class PerformanceTrackerLimitTest {

    private PerformanceTracker newTracker() {
        PerformanceTracker tracker = new PerformanceTracker(
                new SimpleMeterRegistry(), new MonitoringProperties(), mock(SlowQueryDetector.class));
        @SuppressWarnings("unchecked")
        Map<String, PerformanceTracker.OperationStats> stats =
                (Map<String, PerformanceTracker.OperationStats>)
                        ReflectionTestUtils.getField(tracker, "operationStats");
        for (String operation : List.of("a", "b", "c")) {
            PerformanceTracker.OperationStats operationStats = new PerformanceTracker.OperationStats();
            operationStats.update(10);
            stats.put(operation, operationStats);
        }
        return tracker;
    }

    @Test
    void negativeAndZeroLimitReturnEmpty() {
        PerformanceTracker tracker = newTracker();

        assertThat(tracker.getPerformanceHotspots(-1)).isEmpty();
        assertThat(tracker.getPerformanceHotspots(0)).isEmpty();
    }

    @Test
    void positiveLimitStillCapsResults() {
        PerformanceTracker tracker = newTracker();

        assertThat(tracker.getPerformanceHotspots(2)).hasSize(2);
        assertThat(tracker.getPerformanceHotspots(10)).hasSize(3);
    }
}
