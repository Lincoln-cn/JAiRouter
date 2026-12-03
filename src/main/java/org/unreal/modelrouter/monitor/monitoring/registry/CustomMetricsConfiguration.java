package org.unreal.modelrouter.monitor.monitoring.registry;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.unreal.modelrouter.monitor.monitoring.config.MonitoringEnabledCondition;

/**
 * 自定义指标注册配置类
 * 配置自定义指标注册相关的Bean和功能
 *
 * <p>门控键（#1378 统一加 {@code jairouter.} 前缀）：</p>
 * <ul>
 *   <li>{@code jairouter.monitoring.metrics.custom-registry.enabled}（默认 true）——
 *       {@link CustomMeterRegistry} 与 {@link MetricRegistrationService}；</li>
 *   <li>{@code jairouter.monitoring.metrics.lifecycle-management.enabled}（默认 true）——
 *       {@link MetricLifecycleManager}。</li>
 * </ul>
 */
@Configuration
@EnableScheduling
@Conditional(MonitoringEnabledCondition.class)
public class CustomMetricsConfiguration {
    
    private static final Logger logger = LoggerFactory.getLogger(CustomMetricsConfiguration.class);
    
    @Bean
    @ConditionalOnProperty(
            name = "jairouter.monitoring.metrics.custom-registry.enabled",
            havingValue = "true", matchIfMissing = true)
    public CustomMeterRegistry customMeterRegistry(final MeterRegistry meterRegistry) {
        logger.info("Creating CustomMeterRegistry bean");
        return new DefaultCustomMeterRegistry(meterRegistry);
    }
    
    @Bean
    @ConditionalOnProperty(
            name = "jairouter.monitoring.metrics.custom-registry.enabled",
            havingValue = "true", matchIfMissing = true)
    public MetricRegistrationService metricRegistrationService(final CustomMeterRegistry customMeterRegistry) {
        logger.info("Creating MetricRegistrationService bean");
        return new DefaultMetricRegistrationService(customMeterRegistry);
    }
    
    @Bean
    @ConditionalOnProperty(
            name = "jairouter.monitoring.metrics.lifecycle-management.enabled",
            havingValue = "true", matchIfMissing = true)
    public MetricLifecycleManager metricLifecycleManager(final MetricRegistrationService metricRegistrationService,
                                                        final CustomMeterRegistry customMeterRegistry) {
        logger.info("Creating MetricLifecycleManager bean");
        return new MetricLifecycleManager(metricRegistrationService, customMeterRegistry);
    }
}