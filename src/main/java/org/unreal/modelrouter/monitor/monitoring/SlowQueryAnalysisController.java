package org.unreal.modelrouter.monitor.monitoring;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.monitor.monitoring.SlowQueryDetector.SlowQueryStats;
import org.unreal.modelrouter.monitor.monitoring.alert.SlowQueryAlertService;
import org.unreal.modelrouter.monitor.monitoring.alert.SlowQueryAlertStats;

import java.util.Map;

/**
 * 慢查询统计和趋势分析控制器
 * 提供慢查询统计信息的查询接口
 */
@RestController
@RequestMapping("/api/monitoring/slow-queries")
public class SlowQueryAnalysisController {
    
    private final SlowQueryDetector slowQueryDetector;
    
    // 慢查询告警服务（可选）
    @Autowired(required = false)
    private SlowQueryAlertService slowQueryAlertService;
    
    public SlowQueryAnalysisController(final SlowQueryDetector slowQueryDetector) {
        this.slowQueryDetector = slowQueryDetector;
    }
    
    /**
     * 获取慢查询统计信息
     * @return 慢查询统计信息
     */
    @GetMapping("/stats")
    public Map<String, SlowQueryStats> getSlowQueryStats() {
        return slowQueryDetector.getAllSlowQueryStats();
    }
    
    /**
     * 获取特定操作的慢查询统计信息
     * @param operationName 操作名称
     * @return 慢查询统计信息
     */
    @GetMapping("/stats/{operationName}")
    public SlowQueryStats getSlowQueryStatsByOperation(
            @PathVariable("operationName") final String operationName) {
        return slowQueryDetector.getSlowQueryStats(operationName);
    }
    
    /**
     * 获取慢查询总数
     * @return 慢查询总数
     */
    @GetMapping("/count")
    public long getTotalSlowQueryCount() {
        return slowQueryDetector.getTotalSlowQueryCount();
    }
    
    /**
     * 重置统计信息
     */
    @DeleteMapping("/stats")
    public void resetStats() {
        slowQueryDetector.resetStats();
    }
    
    /**
     * 获取慢查询趋势数据
     * @return 慢查询趋势数据
     */
    @GetMapping("/trends")
    public Map<String, Object> getSlowQueryTrends() {
        Map<String, Object> trends = new java.util.HashMap<>();
        
        trends.put("totalSlowQueries", slowQueryDetector.getTotalSlowQueryCount());
        
        return trends;
    }
    
    // ===========================================
    // 慢查询告警管理接口
    // ===========================================
    
    /**
     * 获取慢查询告警统计信息
     * @return 告警统计信息
     */
    @GetMapping("/alerts/stats")
    public SlowQueryAlertStats getAlertStats() {
        if (slowQueryAlertService == null) {
            return SlowQueryAlertStats.builder()
                    .totalAlertsTriggered(0L)
                    .totalAlertsSuppressed(0L)
                    .activeAlertKeys(0)
                    .activeOperations(java.util.Set.of())
                    .build();
        }
        return slowQueryAlertService.getAlertStats();
    }
    
    /**
     * 重置慢查询告警统计
     */
    @DeleteMapping("/alerts/stats")
    public void resetAlertStats() {
        if (slowQueryAlertService != null) {
            slowQueryAlertService.resetAlertStats();
        }
    }
    
    /**
     * 获取告警系统状态
     * @return 告警系统状态
     */
    @GetMapping("/alerts/status")
    public Map<String, Object> getAlertSystemStatus() {
        Map<String, Object> status = new java.util.HashMap<>();
        status.put("alertServiceEnabled", slowQueryAlertService != null);
        
        if (slowQueryAlertService != null) {
            SlowQueryAlertStats stats = slowQueryAlertService.getAlertStats();
            status.put("alertStats", stats);
            status.put("alertTriggerRate", stats.getAlertTriggerRate());
            status.put("alertSuppressionRate", stats.getAlertSuppressionRate());
            status.put("averageAlertsPerOperation", stats.getAverageAlertsPerOperation());
        } else {
            status.put("message", "慢查询告警服务未启用");
        }
        
        return status;
    }
}
