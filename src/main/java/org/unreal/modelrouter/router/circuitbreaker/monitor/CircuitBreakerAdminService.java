package org.unreal.modelrouter.router.circuitbreaker.monitor;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.common.dto.CircuitBreakerStateHistoryDTO;
import org.unreal.modelrouter.config.service.CircuitBreakerConfigService;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceConfigEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.persistence.store.persistence.adapter.CircuitBreakerStatePersistenceAdapter;
import org.unreal.modelrouter.router.circuitbreaker.AdaptiveThresholdManager;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreaker;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 熔断器运维服务：实例视图合并与手动重置编排。
 *
 * <p>手动重置与 {@code CircuitBreakerManager#resetCircuitBreaker(String, String)} 的区别：
 * 后者把实例从注册表移除（供配置变更后重建），本服务用就地重置，并且把重置做成一次完整体：
 * <ol>
 *   <li>内存状态机：{@code state → CLOSED}、失败/成功计数清零；</li>
 *   <li>持久化层：删除该实例的状态记录，避免重启后被 {@code StateRecoveryService} 恢复成 OPEN；</li>
 *   <li>历史记录：写一条 {@code MANUAL_RESET} 状态变更（可审计）；</li>
 *   <li>监控事件：写一条监控采样，运维在事件流里能看到这次操作；</li>
 *   <li>自适应阈值：清零该实例的采样计数，避免旧失败率继续影响阈值。</li>
 * </ol>
 *
 * <p>刻意<b>不</b>发布 {@code CircuitBreakerStateChangeEvent}：该事件的监听器会再次把状态写回持久化层，
 * 与第 2 步的删除相互抵消。
 *
 * @author JAiRouter Team
 * @since 3.3.6
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CircuitBreakerAdminService {

    /** 历史记录里 {@code triggerReason} 为枚举名，操作者备注只进日志。 */
    private static final String MANUAL_RESET = CircuitBreakerStateHistoryDTO.TriggerReason.MANUAL_RESET.name();

    private final CircuitBreakerManager circuitBreakerManager;
    private final AdaptiveThresholdManager adaptiveThresholdManager;
    private final CircuitBreakerConfigService circuitBreakerConfigService;
    private final CircuitBreakerMonitorService monitorService;
    private final CircuitBreakerStatePersistenceAdapter persistenceAdapter;
    private final ServiceInstanceRepository serviceInstanceRepository;
    private final ServiceConfigRepository serviceConfigRepository;

    /**
     * 列出当前内存中所有熔断器，并用实例表补齐实例名、服务类型与上游地址。
     *
     * @return 按服务类型、实例名排序的视图
     */
    public List<CircuitBreakerInstanceView> listInstances() {
        Map<Long, String> serviceTypeByConfigId = new HashMap<>();
        for (ServiceConfigEntity config : serviceConfigRepository.findAll()) {
            serviceTypeByConfigId.put(config.getId(), config.getServiceType());
        }
        Map<String, ServiceInstanceEntity> instanceByInstanceId = new HashMap<>();
        for (ServiceInstanceEntity entity : serviceInstanceRepository.findAll()) {
            if (entity.getInstanceId() != null && !entity.getInstanceId().isBlank()) {
                instanceByInstanceId.putIfAbsent(entity.getInstanceId(), entity);
            }
        }
        List<CircuitBreakerInstanceView> views = new ArrayList<>();
        circuitBreakerManager.getAllCircuitBreakerDetails().forEach((key, detail) -> {
            views.add(toView(key, detail, instanceByInstanceId.get(key), serviceTypeByConfigId));
        });
        views.sort(Comparator
                .comparing(CircuitBreakerInstanceView::serviceType, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CircuitBreakerInstanceView::instanceName, Comparator.nullsLast(Comparator.naturalOrder())));
        return views;
    }

    /**
     * 手动重置单个实例。
     *
     * @param instanceId 实例 UUID
     * @param reason 操作者备注（可为空），仅写入日志，不落库
     * @return 重置结果；该实例当前没有熔断器时返回空 Mono（控制器据此回 404）
     */
    public Mono<CircuitBreakerResetResult> reset(final String rawInstanceId, final String reason) {
        // #1912：查询/重置/写历史都是同步 JPA 与内存操作，不能在事件循环线程上直接执行。
        return Mono.fromCallable(() -> resetSync(rawInstanceId, reason))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(mono -> mono);
    }

    private Mono<CircuitBreakerResetResult> resetSync(final String rawInstanceId, final String reason) {
        // #1009：对外两套实例标识 —— 管理 API 的 instanceId 是数据库主键的字符串形式，
        // 而熔断器的键是 service_instance.instance_id 里的 UUID。这里先按 UUID 找，
        // 找不到再把它当主键反查一次，两种传参都能复位，避免调用方拿到「没有记录」。
        String candidateId = rawInstanceId;
        Optional<ServiceInstanceEntity> entity = serviceInstanceRepository.findByInstanceId(candidateId);
        if (entity.isEmpty()) {
            Optional<String> resolved = resolveInstanceIdFromPrimaryKey(candidateId);
            if (resolved.isPresent()) {
                candidateId = resolved.get();
                entity = serviceInstanceRepository.findByInstanceId(candidateId);
            }
        }
        // 下面要进 lambda，必须 final
        final String instanceId = candidateId;
        // issue #1010：复位前取最近一次真实失败原因（复位会清空失败详情，先读）
        final String lastFailureReason = currentLastFailureReason(instanceId);
        CircuitBreaker.State previousState = circuitBreakerManager.resetCircuitBreakerInPlace(instanceId);
        if (previousState == null) {
            return Mono.empty();
        }

        String instanceName = entity.map(ServiceInstanceEntity::getInstanceName).orElse(null);
        String serviceType = entity.map(this::resolveServiceType).orElse(null);
        String note = reason == null || reason.isBlank() ? "未填写" : reason.trim();

        recordHistory(instanceId, instanceName, serviceType, previousState, note);
        resetAdaptiveMetrics(instanceId);

        return persistenceAdapter.deleteCircuitBreakerState(instanceId)
                .map(deleted -> resultOf(instanceId, instanceName, serviceType, previousState, deleted, lastFailureReason))
                .defaultIfEmpty(resultOf(instanceId, instanceName, serviceType, previousState, false, lastFailureReason))
                .onErrorResume(error -> {
                    log.warn("手动重置后删除持久化状态失败: instanceId={}, error={}", instanceId, error.getMessage());
                    return Mono.just(resultOf(instanceId, instanceName, serviceType, previousState, false, lastFailureReason));
                });
    }

    /**
     * issue #1010：读取实例熔断器的最近一次失败原因标识（无失败详情时为 null）。
     */
    private String currentLastFailureReason(final String instanceId) {
        try {
            Map<String, Object> detail = circuitBreakerManager.getCircuitBreakerDetail(instanceId);
            if (detail == null) {
                return null;
            }
            Object reason = detail.get("lastFailureReason");
            return reason != null ? reason.toString() : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    /**
     * #1009：把数据库主键（纯数字）解析成 service_instance.instance_id 里的 UUID.
     *
     * @param maybePrimaryKey 可能是主键的字符串
     * @return 对应的实例 UUID；不是数字、或该主键不存在、或该行没有 instance_id 时为空
     */
    private Optional<String> resolveInstanceIdFromPrimaryKey(final String maybePrimaryKey) {
        String trimmed = maybePrimaryKey == null ? "" : maybePrimaryKey.trim();
        if (trimmed.isEmpty() || !trimmed.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        try {
            return serviceInstanceRepository.findById(Long.parseLong(trimmed))
                    .map(ServiceInstanceEntity::getInstanceId)
                    .filter(uuid -> uuid != null && !uuid.isBlank());
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    /**
     * 批量手动重置：显式给定的实例优先；未给实例时按服务类型与状态过滤当前内存中的熔断器。
     *
     * @param instanceIds 显式实例 UUID 列表（可为空）
     * @param serviceType 服务类型过滤（可为空）
     * @param states 状态过滤（可为空）
     * @param reason 操作者备注（可为空）
     * @return 命中数与逐个结果
     */
    public Mono<CircuitBreakerBatchResetResult> resetBatch(final List<String> instanceIds,
                                                           final String serviceType,
                                                           final List<String> states,
                                                           final String reason) {
        return Mono.fromCallable(() -> resolveTargets(instanceIds, serviceType, states))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(targets -> resetTargets(targets, reason));
    }

    /**
     * 重置全部实例：以当前内存注册表里的所有实例为目标。
     *
     * <p>与 {@link #resetBatch(List, String, List, String)} 的差别只在「目标如何确定」：本方法不接受作用域过滤，
     * 直接把 {@link #listInstances()} 里的全部 instanceId 作为目标；副作用完全复用
     * {@link #reset(String, String)}（内存就地置 CLOSED、删除持久化状态、写 MANUAL_RESET 历史、清自适应阈值），
     * 不另写一套。</p>
     *
     * @param reason 操作者备注（可为空），仅写入日志，不落库
     * @return 命中数与逐个结果；内存里没有任何熔断器时返回 0 与空列表
     */
    public Mono<CircuitBreakerBatchResetResult> resetAll(final String reason) {
        return Mono.fromCallable(() -> listInstances().stream()
                        .map(CircuitBreakerInstanceView::instanceId)
                        .filter(instanceId -> instanceId != null && !instanceId.isBlank())
                        .distinct()
                        .toList())
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(targets -> resetTargets(targets, reason));
    }

    private Mono<CircuitBreakerBatchResetResult> resetTargets(final List<String> targets, final String reason) {
        if (targets.isEmpty()) {
            return Mono.just(new CircuitBreakerBatchResetResult(0, List.of()));
        }
        return Flux.fromIterable(targets)
                .concatMap(instanceId -> reset(instanceId, reason))
                .collectList()
                .map(results -> new CircuitBreakerBatchResetResult(targets.size(), results));
    }

    private List<String> resolveTargets(final List<String> instanceIds, final String serviceType, final List<String> states) {
        if (instanceIds != null && !instanceIds.isEmpty()) {
            return instanceIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        }
        if ((serviceType == null || serviceType.isBlank()) && (states == null || states.isEmpty())) {
            return List.of();
        }
        List<String> targets = new ArrayList<>();
        for (CircuitBreakerInstanceView view : listInstances()) {
            if (serviceType != null && !serviceType.isBlank() && !serviceType.equals(view.serviceType())) {
                continue;
            }
            if (states != null && !states.isEmpty() && !states.contains(view.state())) {
                continue;
            }
            targets.add(view.instanceId());
        }
        return targets;
    }

    private void recordHistory(final String instanceId, final String instanceName, final String serviceType,
                               final CircuitBreaker.State previousState, final String note) {
        try {
            circuitBreakerConfigService.recordStateChange(instanceId, instanceName, serviceType,
                    previousState, CircuitBreaker.State.CLOSED, MANUAL_RESET, 0, 0);
        } catch (Exception error) {
            log.warn("手动重置写入历史记录失败: instanceId={}, error={}", instanceId, error.getMessage());
        }
        try {
            monitorService.recordStateChange(instanceId, instanceName, serviceType,
                    previousState.name(), CircuitBreaker.State.CLOSED.name(), 0, 0, MANUAL_RESET);
        } catch (Exception error) {
            log.warn("手动重置写入监控事件失败: instanceId={}, error={}", instanceId, error.getMessage());
        }
        log.info("手动重置熔断器: instanceId={}, {} -> CLOSED, operatorReason={}", instanceId, previousState, note);
    }

    private void resetAdaptiveMetrics(final String instanceId) {
        AdaptiveThresholdManager.InstanceMetrics metrics = adaptiveThresholdManager.getMetrics(instanceId);
        if (metrics != null) {
            metrics.reset();
        }
    }

    private String resolveServiceType(final ServiceInstanceEntity entity) {
        if (entity.getServiceConfigId() == null) {
            return null;
        }
        return serviceConfigRepository.findById(entity.getServiceConfigId())
                .map(ServiceConfigEntity::getServiceType)
                .orElse(null);
    }

    private CircuitBreakerInstanceView toView(final String key, final Map<String, Object> detail,
                                              final ServiceInstanceEntity entity,
                                              final Map<Long, String> serviceTypeByConfigId) {
        String instanceName = entity != null ? entity.getInstanceName() : null;
        String serviceType = entity != null && entity.getServiceConfigId() != null
                ? serviceTypeByConfigId.get(entity.getServiceConfigId()) : null;
        String baseUrl = entity != null ? joinUrl(entity.getBaseUrl(), entity.getPath()) : null;
        Long lastFailureTime = asLong(detail.get("lastFailureTime"));
        return new CircuitBreakerInstanceView(
                key,
                instanceName,
                serviceType,
                baseUrl,
                String.valueOf(detail.getOrDefault("state", CircuitBreaker.State.CLOSED.name())),
                asInt(detail.get("failureCount")),
                asInt(detail.get("successCount")),
                asInt(detail.get("failureThreshold")),
                asInt(detail.get("successThreshold")),
                asLongValue(detail.get("timeout")),
                lastFailureTime
        );
    }

    private CircuitBreakerResetResult resultOf(final String instanceId, final String instanceName,
                                               final String serviceType, final CircuitBreaker.State previousState,
                                               final boolean persistedStateDeleted,
                                               final String lastFailureReason) {
        return new CircuitBreakerResetResult(instanceId, instanceName, serviceType, previousState.name(),
                CircuitBreaker.State.CLOSED.name(), persistedStateDeleted, MANUAL_RESET, lastFailureReason);
    }

    private static String joinUrl(final String baseUrl, final String path) {
        if (baseUrl == null) {
            return null;
        }
        if (path == null || path.isBlank()) {
            return baseUrl;
        }
        return baseUrl.endsWith("/") || path.startsWith("/") ? baseUrl + path : baseUrl + "/" + path;
    }

    private static int asInt(final Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static long asLongValue(final Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static Long asLong(final Object value) {
        if (value instanceof Number number && number.longValue() > 0L) {
            return number.longValue();
        }
        return null;
    }
}
