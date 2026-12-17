package org.unreal.modelrouter.router.loadbalancer.monitor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.unreal.modelrouter.common.cluster.ClusterEventBus;
import tools.jackson.databind.ObjectMapper;

/**
 * issue #1954：路由监控 WebSocket 的 {@code updateConfig.historySize} 必须与配置使用同一份夹取后的值。
 */
class RoutingMonitorWebSocketHandlerHistorySizeTest {

    private RoutingMonitorConfig config;
    private RoutingEventRecorder recorder;
    private RoutingMonitorWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        config = new RoutingMonitorConfig();
        config.setSampleRate(1.0);
        recorder = new RoutingEventRecorder(config);
        final RoutingMonitorService monitorService = new RoutingMonitorService(
                recorder, mock(RoutingStatsAggregator.class), config);
        handler = new RoutingMonitorWebSocketHandler(
                monitorService, new ObjectMapper(), mock(ClusterEventBus.class));
    }

    @Test
    @DisplayName("1954-101 管理员经 WebSocket 设置低于下限的 historySize 时配置与记录器均使用夹取后的下限")
    void historySizeBelowMinimumUsesClampedValueForRecorder() {
        recordChatEvent(0);
        handler.handleClientMessage(mock(WebSocketSession.class), true,
                "{\"type\":\"updateConfig\",\"historySize\":5}");

        assertThat(config.getHistorySize()).isEqualTo(100);
        for (int i = 0; i < 120; i++) {
            recordChatEvent(i);
        }
        assertThat(recorder.getSampledCount("chat"))
                .as("记录器容量应与配置一致为 100，而不是原始入参 5")
                .isEqualTo(100);
    }

    @Test
    @DisplayName("1954-102 清空历史后经 WebSocket 设置非正 historySize 不会让后续记录抛异常")
    void nonPositiveHistorySizeAfterClearDoesNotPoisonRecorder() {
        recordChatEvent(0);
        recorder.clearHistory("chat");
        assertThat(recorder.getSampledCount("chat")).isZero();

        assertThatCode(() -> handler.handleClientMessage(mock(WebSocketSession.class), true,
                "{\"type\":\"updateConfig\",\"historySize\":0}"))
                .doesNotThrowAnyException();
        assertThat(config.getHistorySize()).isEqualTo(100);
        assertThatCode(() -> recordChatEvent(1)).doesNotThrowAnyException();
        assertThat(recorder.getSampledCount("chat")).isEqualTo(1);
    }

    @Test
    @DisplayName("1954-103 historySize 高于上限时记录器同样收到夹取后的上限")
    void historySizeAboveMaximumUsesClampedValueForRecorder() {
        final RoutingEventRecorder recorderSpy = spy(recorder);
        final RoutingMonitorService monitorService = new RoutingMonitorService(
                recorderSpy, mock(RoutingStatsAggregator.class), config);

        monitorService.updateHistorySize(50_000);

        assertThat(config.getHistorySize()).isEqualTo(10_000);
        verify(recorderSpy).updateHistorySize(10_000);
    }

    private void recordChatEvent(final int index) {
        recorder.record(RoutingEvent.of(
                "chat", "round-robin", "instance-" + index, "http://instance", "client-" + index, 1, 1L));
    }
}
