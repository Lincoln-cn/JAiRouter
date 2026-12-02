/**
 * 配置变更审计服务实现类（JPA 版本）
 * v1.5.1: 从 R2DBC 迁移到 JPA
 */
package org.unreal.modelrouter.auth.audit;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.common.filter.RequestIdWebFilter;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 配置变更审计写入（issue #1343 接线后启用）。
 *
 * <p><b>失败语义 = 降级不阻断</b>：审计是旁路记录，写不进去只丢一条审计，
 * 不能让「记录改动」这件事把配置写操作搞失败。因此：</p>
 * <ul>
 *   <li>方法上是 {@link Propagation#NOT_SUPPORTED} —— 调用方（{@code ServiceConfigManager}
 *       的 {@code @Transactional} 写方法）的事务被挂起，审计落在自己的短事务里
 *       （{@code SimpleJpaRepository#save} 自带 {@code @Transactional}）。这样审计失败
 *       不会把主事务标记成 rollback-only，业务写入照常提交。</li>
 *   <li>{@link #recordChange} 兜住<b>所有</b> {@link Exception}（序列化失败、库不可用、
 *       列超长、提交失败），一律 {@code log.warn} 后返回。此前只 catch
 *       {@link JacksonException}，其余异常会顺着调用栈抛给业务写入方。</li>
 * </ul>
 *
 * <p><b>值先脱敏再落库</b>（issue #1343）：配置树里带上游凭证（实例 {@code headers}），
 * 审计表不保存原文，脱敏见 {@link ConfigChangeAuditMasker}。</p>
 *
 * <p><b>值先截断再落库</b>：{@code config_change_audit_log} 的 {@code old_value} /
 * {@code new_value} 是 varchar(255)（{@code db/migration/postgres/V1__baseline.sql}），
 * 按 issue 约束不改表结构，超长截断并带标记。</p>
 */
@Service
@Slf4j
public class ConfigChangeAuditServiceImpl implements ConfigChangeAuditService {

    private final ConfigChangeAuditRepository auditRepository;
    private final ObjectMapper objectMapper;

    @Autowired
    public ConfigChangeAuditServiceImpl(
            final ConfigChangeAuditRepository auditRepository,
            final ObjectMapper objectMapper) {
        this.auditRepository = auditRepository;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void recordConfigCreation(
        final String configKey,
        final String configType,
        final Map<String, Object> configValue,
        final String operator,
        final String operatorIp,
        final String reason
    ) {
        recordChange("CREATE", configKey, configType, null, configValue, operator, operatorIp, reason);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void recordConfigUpdate(
        final String configKey,
        final String configType,
        final Map<String, Object> oldValue,
        final Map<String, Object> newValue,
        final String operator,
        final String operatorIp,
        final String reason
    ) {
        recordChange("UPDATE", configKey, configType, oldValue, newValue, operator, operatorIp, reason);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void recordConfigDeletion(
        final String configKey,
        final String configType,
        final Map<String, Object> oldValue,
        final String operator,
        final String operatorIp,
        final String reason
    ) {
        recordChange("DELETE", configKey, configType, oldValue, null, operator, operatorIp, reason);
    }

    /**
     * 落一条变更审计。
     *
     * <p>三道防线，全部在序列化与写库之前完成：</p>
     * <ol>
     *   <li>脱敏：{@link ConfigChangeAuditMasker#mask(Map)} 递归打码敏感键与连接串口令；</li>
     *   <li>截断：{@link ConfigChangeAuditMasker#fitToColumn(String)} 压进 varchar(255) 列；</li>
     *   <li>兜底：任何异常只记 warn，绝不抛给调用方（审计写入失败不影响业务写操作）。</li>
     * </ol>
     */
    private void recordChange(
        final String operation,
        final String configKey,
        final String configType,
        final Map<String, Object> oldValue,
        final Map<String, Object> newValue,
        final String operator,
        final String operatorIp,
        final String reason
    ) {
        try {
            ConfigChangeAuditEntity audit = ConfigChangeAuditEntity.builder()
                    .eventId(UUID.randomUUID().toString())
                    .configKey(configKey)
                    .configType(configType)
                    .operation(operation)
                    .operator(operator)
                    .operatorIp(operatorIp)
                    .oldValueJson(serialize(ConfigChangeAuditMasker.mask(oldValue)))
                    .newValueJson(serialize(ConfigChangeAuditMasker.mask(newValue)))
                    .changeSummary(generateChangeSummary(oldValue, newValue))
                    .reason(reason)
                    .traceId(currentTraceId())
                    .timestamp(LocalDateTime.now())
                    .build();

            auditRepository.save(audit);
            log.debug("Recorded config change audit: {} - {}", operation, configKey);
        } catch (JacksonException e) {
            log.warn("配置变更审计未记录（值序列化失败），不影响本次配置写入：{} {}", operation, configKey, e);
        } catch (RuntimeException e) {
            // 审计是旁路记录：库不可用、列超长、提交失败都不允许反过来打断业务写操作
            log.warn("配置变更审计未记录（写入失败），不影响本次配置写入：{} {}", operation, configKey, e);
        }
    }

    /** 序列化并压进列宽；null 值保持 null（区分「没改」与「改成了空」）。 */
    private String serialize(final Map<String, Object> value) {
        return value != null ? ConfigChangeAuditMasker.fitToColumn(objectMapper.writeValueAsString(value)) : null;
    }

    /**
     * 取当前请求的追踪 ID，写入审计记录（#1154）。
     *
     * <p>优先读 MDC：{@code RequestIdWebFilter} 会在请求入口把 traceId 放进去，
     * 且用 {@code contextCapture()} 保证跨线程可见。若在非 Web 线程上写审计
     * （例如启动期迁移），MDC 为空，再回落 {@link TracingContextHolder}。</p>
     *
     * <p>取不到就返回 null：该列允许为空，「审计与链路对不上」比「审计写不进去」危害小。</p>
     *
     * @return 追踪 ID，或 null
     */
    private static String currentTraceId() {
        final String fromMdc = MDC.get(RequestIdWebFilter.MDC_TRACE_ID_KEY);
        if (fromMdc != null && !fromMdc.isEmpty()) {
            return fromMdc;
        }
        final TracingContext context = TracingContextHolder.getCurrentContext();
        if (context != null && context.isActive()) {
            return context.getTraceId();
        }
        return null;
    }

    private String generateChangeSummary(final Map<String, Object> oldValue, final Map<String, Object> newValue) {
        if (oldValue == null && newValue != null) {
            return "Created new configuration";
        } else if (oldValue != null && newValue == null) {
            return "Deleted configuration";
        } else if (oldValue != null && newValue != null) {
            return "Updated configuration";
        }
        return "Unknown change";
    }
}
