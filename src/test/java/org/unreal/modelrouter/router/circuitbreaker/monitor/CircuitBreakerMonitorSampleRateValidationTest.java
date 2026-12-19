package org.unreal.modelrouter.router.circuitbreaker.monitor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

/**
 * issue #1995 同类缺陷：熔断器监控采样率入口同样未拦截 NaN，配置与采样器一并加固。
 */
@DisplayName("#1995 熔断器监控采样率输入校验（同类缺陷）")
class CircuitBreakerMonitorSampleRateValidationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private CircuitBreakerMonitorConfig config;
    private CircuitBreakerEventRecorder recorder;
    private CircuitBreakerMonitorService monitorService;
    private CircuitBreakerMonitorController controller;

    @BeforeEach
    void setUp() {
        config = new CircuitBreakerMonitorConfig();
        recorder = new CircuitBreakerEventRecorder(config);
        monitorService = new CircuitBreakerMonitorService(recorder, config);
        controller = new CircuitBreakerMonitorController(monitorService, recorder, mock(CircuitBreakerAdminService.class));
    }

    @Test
    @DisplayName("1995-201 熔断监控单字段接口拒绝 NaN/Infinity 并保留旧采样率与采样行为")
    void circuitBreakerEndpointRejectsNonFiniteSampleRate() {
        for (String rawRate : new String[] {"\"NaN\"", "\"Infinity\"", "\"-Infinity\""}) {
            final CircuitBreakerMonitorController.SampleRateRequest request = objectMapper.readValue(
                    "{\"sampleRate\":" + rawRate + "}", CircuitBreakerMonitorController.SampleRateRequest.class);

            final ResponseEntity<CircuitBreakerMonitorController.ConfigUpdateResponse> response =
                    controller.updateSampleRate(request);

            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(response.getBody().success()).isFalse();
            assertThat(config.getSampleRate()).isEqualTo(0.1);
        }

        for (int i = 0; i < 10; i++) {
            recorder.record(CircuitBreakerEvent.success("inst-1", "instance-1", "chat", 0, i));
        }
        assertThat(recorder.getTotalSampledCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("1995-202 熔断监控合法采样率生效，越界仍返回 400")
    void circuitBreakerEndpointAcceptsValidAndRejectsOutOfRange() {
        assertThat(controller.updateSampleRate(new CircuitBreakerMonitorController.SampleRateRequest(0.5))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(config.getSampleRate()).isEqualTo(0.5);

        assertThat(controller.updateSampleRate(new CircuitBreakerMonitorController.SampleRateRequest(1.5))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(config.getSampleRate()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("1995-203 熔断监控配置 setter 忽略非有限值，记录器对字段级 NaN 不再全量记录")
    void circuitBreakerConfigAndRecorderDefendNonFiniteValues() throws Exception {
        config.setSampleRate(Double.NaN);
        config.setSampleRate(Double.POSITIVE_INFINITY);
        assertThat(config.getSampleRate()).isEqualTo(0.1);

        final Field field = CircuitBreakerMonitorConfig.class.getDeclaredField("sampleRate");
        field.setAccessible(true);
        field.setDouble(config, Double.NaN);
        for (int i = 0; i < 20; i++) {
            assertThat(recorder.record(CircuitBreakerEvent.failure("inst-1", "instance-1", "chat", i, 0))).isFalse();
        }
        assertThat(recorder.getTotalSampledCount()).isZero();
    }
}
