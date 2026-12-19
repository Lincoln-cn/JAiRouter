package org.unreal.modelrouter.router.loadbalancer.monitor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

/**
 * issue #1995：路由监控采样率的两个配置入口必须拒绝 NaN/Infinity 等非有限值，配置与采样器也要做防御。
 */
@DisplayName("#1995 路由监控采样率输入校验")
class RoutingMonitorSampleRateValidationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private RoutingMonitorConfig config;
    private RoutingEventRecorder recorder;
    private RoutingMonitorService monitorService;
    private RoutingMonitorController controller;

    @BeforeEach
    void setUp() {
        config = new RoutingMonitorConfig();
        recorder = new RoutingEventRecorder(config);
        monitorService = new RoutingMonitorService(recorder, new RoutingStatsAggregator(), config);
        controller = new RoutingMonitorController(monitorService, recorder, new RoutingStatsAggregator());
    }

    @ParameterizedTest(name = "单字段接口拒绝 sampleRate={0}")
    @ValueSource(strings = {"\"NaN\"", "\"Infinity\"", "\"-Infinity\"", "1e999", "-1e999", "1.5", "-0.1"})
    @DisplayName("1995-101 单字段接口对非有限值与越界值返回 400，配置保留旧值")
    void singleEndpointRejectsInvalidSampleRate(final String rawRate) {
        final RoutingMonitorController.SampleRateRequest request =
                objectMapper.readValue("{\"sampleRate\":" + rawRate + "}", RoutingMonitorController.SampleRateRequest.class);

        final ResponseEntity<RoutingMonitorController.ConfigUpdateResponse> response = controller.updateSampleRate(request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().success()).isFalse();
        assertThat(config.getSampleRate()).isEqualTo(0.1);
        assertThat(monitorService.getStatusSummary().sampleRate()).isEqualTo(0.1);
    }

    @Test
    @DisplayName("1995-102 单字段接口接受 [0,1] 内的合法值，边界 0.0 与 1.0 可用")
    void singleEndpointAcceptsValidSampleRate() {
        final ResponseEntity<RoutingMonitorController.ConfigUpdateResponse> ok =
                controller.updateSampleRate(new RoutingMonitorController.SampleRateRequest(0.5));
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody().success()).isTrue();
        assertThat(config.getSampleRate()).isEqualTo(0.5);

        controller.updateSampleRate(new RoutingMonitorController.SampleRateRequest(0.0));
        assertThat(config.getSampleRate()).isZero();
        controller.updateSampleRate(new RoutingMonitorController.SampleRateRequest(1.0));
        assertThat(config.getSampleRate()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("1995-103 被拒绝的 NaN 请求之后仍按旧采样率 0.1 接受事件，而不是全量记录")
    void rejectedNanDoesNotPoisonSampling() {
        final RoutingMonitorController.SampleRateRequest nanRequest =
                objectMapper.readValue("{\"sampleRate\":\"NaN\"}", RoutingMonitorController.SampleRateRequest.class);
        assertThat(controller.updateSampleRate(nanRequest).getStatusCode().value()).isEqualTo(400);

        for (int i = 0; i < 10; i++) {
            recordChatEvent(i);
        }

        assertThat(Double.isFinite(config.getSampleRate())).isTrue();
        assertThat(config.getSampleRate()).isEqualTo(0.1);
        assertThat(recorder.getSampledCount("chat")).isEqualTo(1);
    }

    @ParameterizedTest(name = "批量接口拒绝 sampleRate={0}")
    @ValueSource(strings = {"\"NaN\"", "\"Infinity\"", "\"-Infinity\"", "1.5", "-0.1"})
    @DisplayName("1995-104 批量接口对非法采样率返回 400 且不写入任何配置（与单字段接口一致）")
    void batchEndpointRejectsInvalidSampleRateWithoutPartialWrite(final String rawRate) {
        final RoutingMonitorController.MonitorConfigRequest request = objectMapper.readValue(
                "{\"sampleRate\":" + rawRate + ",\"historySize\":500}", RoutingMonitorController.MonitorConfigRequest.class);

        final ResponseEntity<RoutingMonitorController.ConfigUpdateResponse> response = controller.updateConfig(request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().success()).isFalse();
        assertThat(config.getSampleRate()).isEqualTo(0.1);
        assertThat(config.getHistorySize()).isEqualTo(1000);
    }

    @Test
    @DisplayName("1995-105 批量接口的合法值仍然生效")
    void batchEndpointAcceptsValidValues() {
        final RoutingMonitorController.MonitorConfigRequest request =
                new RoutingMonitorController.MonitorConfigRequest(0.5, 500);

        final ResponseEntity<RoutingMonitorController.ConfigUpdateResponse> response = controller.updateConfig(request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().success()).isTrue();
        assertThat(config.getSampleRate()).isEqualTo(0.5);
        assertThat(config.getHistorySize()).isEqualTo(500);
    }

    @Test
    @DisplayName("1995-106 配置 setter 忽略 NaN/Infinity 并保留当前采样率，越界值仍按原夹取逻辑处理")
    void configSetterIgnoresNonFiniteValues() {
        config.setSampleRate(0.25);

        config.setSampleRate(Double.NaN);
        assertThat(config.getSampleRate()).isEqualTo(0.25);
        config.setSampleRate(Double.POSITIVE_INFINITY);
        assertThat(config.getSampleRate()).isEqualTo(0.25);
        config.setSampleRate(Double.NEGATIVE_INFINITY);
        assertThat(config.getSampleRate()).isEqualTo(0.25);

        config.setSampleRate(-1.0);
        assertThat(config.getSampleRate()).isZero();
        config.setSampleRate(2.0);
        assertThat(config.getSampleRate()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("1995-107 即使采样率字段被绕过 setter 写成 NaN，记录器也不会落入全量记录分支")
    void recorderDoesNotSampleAllWhenSampleRateFieldIsNan() throws Exception {
        final Field field = RoutingMonitorConfig.class.getDeclaredField("sampleRate");
        field.setAccessible(true);
        field.setDouble(config, Double.NaN);

        for (int i = 0; i < 50; i++) {
            recordChatEvent(i);
        }

        assertThat(recorder.getSampledCount("chat")).isZero();
        assertThat(recorder.record(RoutingEvent.of(
                "chat", "round-robin", "instance-x", "http://instance", "client-x", 1, 1L))).isFalse();
    }

    private void recordChatEvent(final int index) {
        recorder.record(RoutingEvent.of(
                "chat", "round-robin", "instance-" + index, "http://instance", "client-" + index, 1, 1L));
    }
}
