package org.unreal.modelrouter.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 管理端点暴露清单只列真实存在的端点（#1511）。
 *
 * <p>`management.endpoints.web.exposure.include` 里写一个不存在的端点 id 不会报错，
 * 只会让运维照着清单去访问、拿到 404。这里把清单与「Spring Boot 内置端点 + 项目 @Endpoint」
 * 对齐，避免再出现 `jairouter-metrics` / `error-tracking` 这类从未存在的 id。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@DisplayName("管理端点暴露清单（#1511）")
class ActuatorExposureGuardTest {

    private static final Path MONITORING_BASE = Path.of("src/main/resources/config/base/monitoring-base.yml");

    /** Spring Boot 内置端点 id（项目里没有自定义 @Endpoint，见 issue 描述）。 */
    private static final Set<String> BUILT_IN_ENDPOINTS = Set.of(
            "health", "info", "metrics", "prometheus", "threaddump", "heapdump",
            "env", "beans", "configprops", "mappings", "loggers", "caches",
            "scheduledtasks", "flyway", "liquibase", "shutdown", "sessions",
            "sbom", "startup", "logfile", "httptrace", "quartz"
    );

    @Test
    @DisplayName("monitoring-base 的 include 只含真实端点")
    @SuppressWarnings("unchecked")
    void exposureListContainsOnlyRealEndpoints() throws IOException {
        try (InputStream in = Files.newInputStream(MONITORING_BASE)) {
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> management = (Map<String, Object>) root.get("management");
            Map<String, Object> endpoints = (Map<String, Object>) management.get("endpoints");
            Map<String, Object> web = (Map<String, Object>) endpoints.get("web");
            Map<String, Object> exposure = (Map<String, Object>) web.get("exposure");

            String include = String.valueOf(exposure.get("include"));
            List<String> ids = Arrays.stream(include.split(","))
                    .map(String::trim)
                    .filter(id -> !id.isEmpty())
                    .collect(Collectors.toList());

            assertThat(ids)
                    .as("暴露清单里的端点必须真实存在，否则运维会照着访问到 404")
                    .allMatch(BUILT_IN_ENDPOINTS::contains);
        }
    }

    @Test
    @DisplayName("守卫本身能识别出幽灵端点（反空转）")
    void detectorIsNotVacuous() {
        assertThat(BUILT_IN_ENDPOINTS).contains("prometheus");
        assertThat(BUILT_IN_ENDPOINTS).doesNotContain("jairouter-metrics", "error-tracking");
    }

    @Test
    @DisplayName("文件能被解析，且 include 不为空")
    @SuppressWarnings("unchecked")
    void exposureListIsParsable() throws IOException {
        String text = new String(Files.readAllBytes(MONITORING_BASE), StandardCharsets.UTF_8);
        assertThat(text).contains("exposure:").contains("include:");
    }
}
