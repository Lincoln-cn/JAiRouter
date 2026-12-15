package org.unreal.modelrouter.config.core;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Component
@ConfigurationProperties(prefix = "monitoring")
public final class MonitoringProperties {

    private volatile boolean enabled = true;
    private volatile String prefix = "jairouter";
    private volatile Duration collectionInterval = Duration.ofSeconds(10);
    private volatile Set<String> enabledCategories = new HashSet<String>() {{
        add("system");
        add("business");
        add("infrastructure");
    }};
    private Map<String, String> customTags;

    private Sampling sampling = new Sampling();
    private Performance performance = new Performance();
    private Thresholds thresholds = new Thresholds();

    public static final class Sampling {
        private volatile double requestMetrics = 1.0;
        private volatile double backendMetrics = 1.0;
        private volatile double infrastructureMetrics = 0.1;
        private volatile double traceMetrics = 1.0;
        private volatile double traceProcessingMetrics = 1.0;
        private volatile double traceAnalysisMetrics = 1.0;

        // Getters and setters
        public double getRequestMetrics() {
            return requestMetrics;
        }

        public void setRequestMetrics(final double requestMetrics) {
            this.requestMetrics = requestMetrics;
        }

        public double getBackendMetrics() {
            return backendMetrics;
        }

        public void setBackendMetrics(final double backendMetrics) {
            this.backendMetrics = backendMetrics;
        }

        public double getInfrastructureMetrics() {
            return infrastructureMetrics;
        }

        public void setInfrastructureMetrics(final double infrastructureMetrics) {
            this.infrastructureMetrics = infrastructureMetrics;
        }

        public double getTraceMetrics() {
            return traceMetrics;
        }

        public void setTraceMetrics(final double traceMetrics) {
            this.traceMetrics = traceMetrics;
        }
        
        public double getTraceProcessingMetrics() {
            return traceProcessingMetrics;
        }

        public void setTraceProcessingMetrics(final double traceProcessingMetrics) {
            this.traceProcessingMetrics = traceProcessingMetrics;
        }

        public double getTraceAnalysisMetrics() {
            return traceAnalysisMetrics;
        }

        public void setTraceAnalysisMetrics(final double traceAnalysisMetrics) {
            this.traceAnalysisMetrics = traceAnalysisMetrics;
        }
    }

    public static final class Performance {
        private volatile boolean asyncProcessing = true;
        private volatile int batchSize = 100;
        private volatile int bufferSize = 1000;

        // Getters and setters
        public boolean isAsyncProcessing() {
            return asyncProcessing;
        }

        public void setAsyncProcessing(final boolean asyncProcessing) {
            this.asyncProcessing = asyncProcessing;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(final int batchSize) {
            this.batchSize = batchSize;
        }

        public int getBufferSize() {
            return bufferSize;
        }

        public void setBufferSize(final int bufferSize) {
            this.bufferSize = bufferSize;
        }
    }

    public static final class Thresholds {
        private long defaultThreshold = 1000L;
        private long slowQueryThreshold = 5000L;
        private Map<String, Long> operationThresholds;
        private Map<String, Long> slowQueryThresholds;

        // Getters and setters
        public long getDefaultThreshold() {
            return defaultThreshold;
        }

        public void setDefaultThreshold(final long defaultThreshold) {
            this.defaultThreshold = defaultThreshold;
        }

        public long getSlowQueryThreshold() {
            return slowQueryThreshold;
        }

        public void setSlowQueryThreshold(final long slowQueryThreshold) {
            this.slowQueryThreshold = slowQueryThreshold;
        }

        public Map<String, Long> getOperationThresholds() {
            return operationThresholds;
        }

        public void setOperationThresholds(final Map<String, Long> operationThresholds) {
            this.operationThresholds = operationThresholds;
        }

        public Map<String, Long> getSlowQueryThresholds() {
            return slowQueryThresholds;
        }

        public void setSlowQueryThresholds(final Map<String, Long> slowQueryThresholds) {
            this.slowQueryThresholds = slowQueryThresholds;
        }
    }

    // Getters and setters for main properties
    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
    }

    public String getPrefix() {
        return prefix;
    }

    public void setPrefix(final String prefix) {
        this.prefix = prefix;
    }

    public Duration getCollectionInterval() {
        return collectionInterval;
    }

    public void setCollectionInterval(final Duration collectionInterval) {
        this.collectionInterval = collectionInterval;
    }

    public Set<String> getEnabledCategories() {
        return enabledCategories;
    }

    public void setEnabledCategories(final Set<String> enabledCategories) {
        this.enabledCategories = enabledCategories;
    }

    public Map<String, String> getCustomTags() {
        return customTags;
    }

    public void setCustomTags(final Map<String, String> customTags) {
        this.customTags = customTags;
    }

    public Sampling getSampling() {
        return sampling;
    }

    public void setSampling(final Sampling sampling) {
        this.sampling = sampling;
    }

    public Performance getPerformance() {
        return performance;
    }

    public void setPerformance(final Performance performance) {
        this.performance = performance;
    }

    public Thresholds getThresholds() {
        return thresholds;
    }

    public void setThresholds(final Thresholds thresholds) {
        this.thresholds = thresholds;
    }
}
