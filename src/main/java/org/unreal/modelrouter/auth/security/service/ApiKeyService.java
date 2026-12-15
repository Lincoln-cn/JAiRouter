package org.unreal.modelrouter.auth.security.service;

import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.unreal.modelrouter.config.core.AuditAsyncConfig;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.dto.ApiKeyBatchExportVO;
import org.unreal.modelrouter.auth.security.dto.ApiKeyBatchImportRequest;
import org.unreal.modelrouter.auth.security.dto.ApiKeyBatchImportResult;
import org.unreal.modelrouter.auth.security.dto.ApiKeyCreateRequest;
import org.unreal.modelrouter.auth.security.dto.ApiKeyCreationVO;
import org.unreal.modelrouter.auth.security.dto.ApiKeyListVO;
import org.unreal.modelrouter.auth.security.dto.ApiKeyUpdateRequest;
import org.unreal.modelrouter.auth.security.dto.ApiKeyVO;
import org.unreal.modelrouter.auth.security.event.ApiKeyAuditEvent;
import org.unreal.modelrouter.auth.security.model.UsageStatistics;
import org.unreal.modelrouter.auth.security.quota.QuotaLimits;
import org.unreal.modelrouter.auth.security.util.ApiKeyFormat;
import org.unreal.modelrouter.auth.security.util.ApiKeyHashUtil;
import org.unreal.modelrouter.auth.security.util.ApiKeyPermissionRules;
import org.unreal.modelrouter.common.constants.ServiceTypeConstants;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.persistence.store.StoreManager;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Slf4j
@Primary
@Service
public class ApiKeyService {

    private final Map<String, ApiKey> apiKeyCache = new ConcurrentHashMap<>();
    private final Map<String, String> keyIdIndex = new ConcurrentHashMap<>();
    // #1653 第 12 条：对外只给只读视图，避免调用方绕过缓存维护逻辑直接改动内部 Map
    private final Map<String, ApiKey> apiKeyCacheView = java.util.Collections.unmodifiableMap(apiKeyCache);
    private final Map<String, String> keyIdIndexView = java.util.Collections.unmodifiableMap(keyIdIndex);
    private final SecurityProperties securityProperties;

    /** 是否定期从共享存储刷新本副本 API Key 缓存（#162） */
    @Value("${jairouter.security.api-key.cache-refresh-enabled:true}")
    private boolean cacheRefreshEnabled;

    @Autowired private ApiKeyValidator apiKeyValidator;
    @Autowired private ApiKeyBatchService apiKeyBatchService;
    @Autowired private ApiKeyPersistenceService apiKeyPersistenceService;
    @Autowired private ApplicationEventPublisher eventPublisher;

    /**
     * issue #1404：把「当前有效的 API Key 数量」注册成 gauge。
     *
     * <p>仪表盘概览的 {@code security.activeApiKeys} 原读点
     * {@code jairouter.security.apikeys.active} 此前**没有任何注册点**。埋点按内存缓存
     * 条目数计（见 {@link #registerActiveApiKeysMetric}），与「本副本当前能校验通过的
     * Key 数」同义。</p>
     *
     * <p>未装配 {@code MeterRegistry}（如纯单测）时不注册任何 meter，与
     * {@code CaffeineCacheStore} 同型。</p>
     */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /**
     * 注册名与历史读点 {@code jairouter.security.apikeys.active} 逐字一致。
     *
     * <p>⚠️ 该读点本身已在 #1371 从 {@code DashboardMetricsController} 的返回结构移除
     * （前端零消费），所以本 gauge 当前的服务对象是 {@code /actuator/prometheus} 抓取面；
     * 若将来要把面板数据接回来，读点名应直接取此值。</p>
     */
    static final String METRIC_ACTIVE_API_KEYS = "jairouter.security.apikeys.active";

    /**
     * 注册「当前有效 API Key 数量」gauge（issue #1404）。
     *
     * <p>被观察对象是 {@link #apiKeyCache} 本身（{@code Gauge.builder} 对对象参数是弱引用，
     * 不会阻止 GC；本服务是单例，缓存随它长期存活）。取值函数 {@code Map::size} 是 O(1)。</p>
     *
     * <p>由 Spring 在依赖注入完成后调用。</p>
     */
    @jakarta.annotation.PostConstruct
    void registerActiveApiKeysMetric() {
        if (meterRegistry == null) {
            return;
        }
        Gauge.builder(METRIC_ACTIVE_API_KEYS, apiKeyCache, Map::size)
                .description("当前有效的 API Key 数量（内存缓存中的条目数）")
                .register(meterRegistry);
    }

    @Autowired
    public ApiKeyService(@Qualifier("jpaStoreManager") StoreManager sm,
                         ObjectMapper om, SecurityProperties sp) {
        this.securityProperties = sp;
    }

    /**
     * 发布审计事件（#1651）：专用执行器队列已满时 {@code publishEvent} 会抛
     * {@code TaskRejectedException}。审计是旁路记录，不能反过来让认证/管理请求失败，
     * 但丢弃必须留痕 —— 计入 {@code jairouter.audit.dropped} 并打 ERROR。
     */
    private void publishAudit(final ApiKeyAuditEvent event) {
        try {
            eventPublisher.publishEvent(event);
        } catch (RuntimeException e) {
            if (meterRegistry != null) {
                meterRegistry.counter(AuditAsyncConfig.METRIC_DROPPED).increment();
            }
            log.error("API Key 审计事件发布失败，本条记录被丢弃: type={}, keyId={}",
                    event.eventType(), event.keyId(), e);
        }
    }

    public Mono<ApiKey> validateApiKey(String kv) { return validateApiKey(kv, null, null); }

    public Mono<ApiKey> validateApiKey(String kv, String ep, String ip) {
        return Mono.defer(() -> {
            var r = apiKeyValidator.validateFully(kv, apiKeyCache, keyIdIndex, ip);
            if (r.isSuccess()) {
                updateUsageStatistics(r.getApiKey().getKeyId(), true);
                publishAudit(ApiKeyAuditEvent.used(r.getApiKey().getKeyId(), ep, ip, true));
                return Mono.just(r.getApiKey());
            }
            if (r.getKeyId() != null) {
                updateUsageStatistics(r.getKeyId(), false);
                publishAudit(ApiKeyAuditEvent.used(r.getKeyId(), ep, ip, false));
            }
            String et = r.getFailureType() == ApiKeyValidator.ValidationFailureType.FORMAT_ERROR
                    ? AuditEventType.API_KEY_MISSING.name()
                    : r.getFailureType() == ApiKeyValidator.ValidationFailureType.NOT_FOUND
                    ? AuditEventType.API_KEY_INVALID.name() : AuditEventType.API_KEY_VALIDATION_FAILED.name();
            publishAudit(ApiKeyAuditEvent.securityEvent(et, r.getErrorMessage(), r.getKeyId(), ip));
            return Mono.error(r.toException());
        });
    }

    public Mono<ApiKeyCreationVO> createApiKey(ApiKeyCreateRequest req) { return createApiKey(req, "system", null); }

    public Mono<ApiKeyCreationVO> createApiKey(ApiKeyCreateRequest req, String by, String ip) {
        return Mono.fromCallable(() -> {
            // issue #96：创建路径此前对 quotaAlertThreshold 完全没有校验，现与更新路径统一区间
            QuotaLimits.validateAlertThreshold(req.getQuotaAlertThreshold());
            String kid = req.getKeyId() != null && !req.getKeyId().isEmpty()
                    ? req.getKeyId()
                    : "key-" + UUID.randomUUID().toString().substring(0, 8);
            if (keyIdIndex.containsKey(kid)) throw new IllegalArgumentException("API Key ID已存在: " + kid);
            // #826：新格式把 keyId 编进密钥文本，校验时可按索引直接定位；
            // 自定义 keyId 若含分隔符等无法编码的字符，退回旧格式（仍可用，只是校验需要遍历）
            String kv = ApiKeyFormat.canEmbed(kid)
                    ? ApiKeyFormat.compose(kid, 32)
                    : ApiKey.generateApiKey("sk-", 32);
            String kh = ApiKeyHashUtil.hashApiKey(kv);
            List<String> validatedPermissions = validatePermissions(req.getPermissions());
            // #1456：调用方明确传了权限、但一个都没被识别时，不能退回「未指定」分支去放大成全部服务类型。
            // 此前 ["ADMIN"] 这类输入会被当成「没传 permissions」，静默授予全部服务。
            final boolean requestedPermissionsNonEmpty = req.getPermissions() != null && !req.getPermissions().isEmpty();
            if (requestedPermissionsNonEmpty && (validatedPermissions == null || validatedPermissions.isEmpty())) {
                throw new IllegalArgumentException("permissions 中没有可识别的服务类型：" + req.getPermissions()
                    + "；可选值：chat, embedding, rerank, tts, stt, imgGen, imgEdit");
            }
            // 空权限的 Key 建得出来却调不通任何服务：ServiceRequestHandler#hasServicePermission
            // 只认 ROLE_<SERVICE>，而 authorities 由这里的 permissions 展开（实测
            // /v1/chat/completions 返回 403 Caller does not have permission for service: chat）。
            // 调用方不传 permissions 时视为「不限服务」；创建接口本身受 config:api-key:write 保护，
            // 默认全服务类型不额外放大攻击面。YAML 内置 Key 仍走 #813 的旧权限归一化，不在此默认放行。
            final boolean defaultedPermissions = validatedPermissions == null || validatedPermissions.isEmpty();
            if (defaultedPermissions) {
                validatedPermissions = new ArrayList<>(ServiceTypeConstants.getServiceTypeList());
            }
            ApiKey ak = ApiKey.builder().keyId(kid).keyHash(kh).keyPrefix("sk-").description(req.getDescription())
                .permissions(validatedPermissions).enabled(req.getEnabled() != null ? req.getEnabled() : true)
                .expiresAt(req.getExpiresAt()).createdAt(LocalDateTime.now()).createdBy(by).creatorIpAddress(ip)
                .rotationPeriodDays(req.getRotationPeriodDays() != null ? req.getRotationPeriodDays() : 0)
                .allowedIpAddresses(req.getAllowedIpAddresses())
                .hourlyRequestLimit(req.getHourlyRequestLimit() != null ? req.getHourlyRequestLimit() : 0L)
                .hourlyTokenLimit(req.getHourlyTokenLimit() != null ? req.getHourlyTokenLimit() : 0L)
                .dailyRequestLimit(req.getDailyRequestLimit() != null ? req.getDailyRequestLimit() : 0L)
                .dailyTokenLimit(req.getDailyTokenLimit() != null ? req.getDailyTokenLimit() : 0L)
                .monthlyRequestLimit(req.getMonthlyRequestLimit() != null ? req.getMonthlyRequestLimit() : 0L)
                .monthlyTokenLimit(req.getMonthlyTokenLimit() != null ? req.getMonthlyTokenLimit() : 0L)
                .rateLimitPerMinute(req.getRateLimitPerMinute() != null ? req.getRateLimitPerMinute() : 0)
                .quotaAlertThreshold(req.getQuotaAlertThreshold() != null ? req.getQuotaAlertThreshold() : 0.8)
                .usage(UsageStatistics.builder().totalRequests(0L).successfulRequests(0L).failedRequests(0L)
                    .dailyUsage(new HashMap<>()).dailyTokenUsage(new HashMap<>()).build()).build();
            apiKeyCache.put(kh, ak); keyIdIndex.put(kid, kh);
            try {
                apiKeyPersistenceService.upsertSingleApiKey(apiKeyCache, kh);
            } catch (IllegalStateException e) {
                // #1245：持久化失败要回滚内存，否则本副本能用一个「重启就消失」的 Key
                apiKeyCache.remove(kh); keyIdIndex.remove(kid);
                throw e;
            }
            publishAudit(ApiKeyAuditEvent.created(kid, by, ip));
            log.info("创建API Key成功: {}", kid);
            return ApiKeyCreationVO.builder().keyId(kid).keyValue(kv).description(ak.getDescription())
                .createdBy(by)
                .permissions(ak.getPermissions()).enabled(ak.isEnabled()).createdAt(ak.getCreatedAt())
                .expiresAt(ak.getExpiresAt())
                .hourlyRequestLimit(ak.getHourlyRequestLimit())
                .hourlyTokenLimit(ak.getHourlyTokenLimit())
                .dailyRequestLimit(ak.getDailyRequestLimit())
                .dailyTokenLimit(ak.getDailyTokenLimit())
                .monthlyRequestLimit(ak.getMonthlyRequestLimit())
                .monthlyTokenLimit(ak.getMonthlyTokenLimit())
                .rateLimitPerMinute(ak.getRateLimitPerMinute())
                .quotaAlertThreshold(ak.getQuotaAlertThreshold())
                .warning(defaultedPermissions
                    ? "未指定 permissions，已默认授予全部服务类型；密钥值只会显示一次，请妥善保存！"
                    : "密钥值只会显示一次，请妥善保存！").build();
        });
    }

    public Mono<ApiKeyVO> updateApiKey(String kid, ApiKeyUpdateRequest req) {
        return Mono.fromCallable(() -> {
            String kh = keyIdIndex.get(kid);
            if (kh == null) throw new IllegalArgumentException("API Key不存在: " + kid);
            ApiKey ak = apiKeyCache.get(kh);
            if (ak == null) throw new IllegalArgumentException("API Key缓存不一致: " + kid);
            // #1861：先快照，校验或落库抛错时整体恢复，避免本副本缓存带着错误更新生效
            final String prevDescription = ak.getDescription();
            final boolean prevEnabled = ak.isEnabled();
            final LocalDateTime prevExpiresAt = ak.getExpiresAt();
            final List<String> prevPermissions = ak.getPermissions();
            final List<String> prevAllowedIpAddresses = ak.getAllowedIpAddresses();
            final long prevHourlyRequestLimit = ak.getHourlyRequestLimit();
            final long prevHourlyTokenLimit = ak.getHourlyTokenLimit();
            final long prevDailyRequestLimit = ak.getDailyRequestLimit();
            final long prevDailyTokenLimit = ak.getDailyTokenLimit();
            final long prevMonthlyRequestLimit = ak.getMonthlyRequestLimit();
            final long prevMonthlyTokenLimit = ak.getMonthlyTokenLimit();
            final int prevRateLimitPerMinute = ak.getRateLimitPerMinute();
            final int prevRotationPeriodDays = ak.getRotationPeriodDays();
            final double prevQuotaAlertThreshold = ak.getQuotaAlertThreshold();
            try {
                if (req.getDescription() != null) ak.setDescription(req.getDescription());
                if (req.getEnabled() != null) ak.setEnabled(req.getEnabled());
                if (req.getExpiresAt() != null) ak.setExpiresAt(req.getExpiresAt());
                if (req.getPermissions() != null) {
                    List<String> updatedPermissions = validatePermissions(req.getPermissions());
                    if (!req.getPermissions().isEmpty()
                            && (updatedPermissions == null || updatedPermissions.isEmpty())) {
                        throw new IllegalArgumentException("permissions 中没有可识别的服务类型：" + req.getPermissions()
                            + "；可选值：chat, embedding, rerank, tts, stt, imgGen, imgEdit");
                    }
                    ak.setPermissions(updatedPermissions);
                }
                if (req.getAllowedIpAddresses() != null) ak.setAllowedIpAddresses(req.getAllowedIpAddresses());
                if (req.getHourlyRequestLimit() != null) ak.setHourlyRequestLimit(req.getHourlyRequestLimit());
                if (req.getHourlyTokenLimit() != null) ak.setHourlyTokenLimit(req.getHourlyTokenLimit());
                if (req.getDailyRequestLimit() != null) ak.setDailyRequestLimit(req.getDailyRequestLimit());
                if (req.getRotationPeriodDays() != null) ak.setRotationPeriodDays(req.getRotationPeriodDays());
                if (req.getDailyTokenLimit() != null) ak.setDailyTokenLimit(req.getDailyTokenLimit());
                if (req.getMonthlyRequestLimit() != null) ak.setMonthlyRequestLimit(req.getMonthlyRequestLimit());
                if (req.getMonthlyTokenLimit() != null) ak.setMonthlyTokenLimit(req.getMonthlyTokenLimit());
                if (req.getRateLimitPerMinute() != null) ak.setRateLimitPerMinute(req.getRateLimitPerMinute());
                if (req.getQuotaAlertThreshold() != null) {
                    // issue #96：更新路径与创建路径统一区间
                    QuotaLimits.validateAlertThreshold(req.getQuotaAlertThreshold());
                    ak.setQuotaAlertThreshold(req.getQuotaAlertThreshold());
                }
                // #1245：失败要冒出去（接口返回错误），不能改了内存就报成功
                apiKeyPersistenceService.upsertSingleApiKey(apiKeyCache, kh);
            } catch (RuntimeException e) {
                ak.setDescription(prevDescription);
                ak.setEnabled(prevEnabled);
                ak.setExpiresAt(prevExpiresAt);
                ak.setPermissions(prevPermissions);
                ak.setAllowedIpAddresses(prevAllowedIpAddresses);
                ak.setHourlyRequestLimit(prevHourlyRequestLimit);
                ak.setHourlyTokenLimit(prevHourlyTokenLimit);
                ak.setDailyRequestLimit(prevDailyRequestLimit);
                ak.setDailyTokenLimit(prevDailyTokenLimit);
                ak.setMonthlyRequestLimit(prevMonthlyRequestLimit);
                ak.setMonthlyTokenLimit(prevMonthlyTokenLimit);
                ak.setRateLimitPerMinute(prevRateLimitPerMinute);
                ak.setRotationPeriodDays(prevRotationPeriodDays);
                ak.setQuotaAlertThreshold(prevQuotaAlertThreshold);
                throw e;
            }
            log.info("更新API Key成功: {}", kid);
            return convertToVO(ak);
        });
    }

    public Mono<Void> deleteApiKey(String kid) { return deleteApiKey(kid, "system"); }

    public Mono<Void> deleteApiKey(String kid, String by) {
        return Mono.fromRunnable(() -> {
            String kh = keyIdIndex.get(kid);
            if (kh == null) throw new IllegalArgumentException("API Key不存在: " + kid);
            final ApiKey removed = apiKeyCache.remove(kh); keyIdIndex.remove(kid);
            try {
                // P0：带上 keyId 写墓碑，重启时 YAML 合并不会把这条 Key 加回来
                apiKeyPersistenceService.removeSingleApiKey(kh, kid);
            } catch (IllegalStateException e) {
                // #1245：删不掉存储就把缓存恢复回去，避免「本副本已删、其它副本仍在用」
                if (removed != null) { apiKeyCache.put(kh, removed); keyIdIndex.put(kid, kh); }
                throw e;
            }
            publishAudit(ApiKeyAuditEvent.revoked(kid, "手动删除", by));
            log.info("删除API Key成功: {}", kid);
        });
    }

    public Mono<ApiKeyListVO> getAllApiKeysVO() {
        return Mono.fromCallable(() -> {
            List<ApiKeyVO> items = apiKeyCache.values().stream().map(this::convertToVO)
                .sorted(Comparator.comparing(ApiKeyVO::getCreatedAt).reversed()).toList();
            int en = 0, dis = 0, exp = 0; long ttr = 0, tsr = 0, tfr = 0;
            String td = LocalDateTime.now().toLocalDate().toString();
            for (ApiKey ak : apiKeyCache.values()) {
                if (ak.isEnabled()) en++; else dis++;
                if (ak.isExpired()) exp++;
                UsageStatistics us = ak.getUsage();
                if (us != null) {
                    Map<String, Long> du = us.getDailyUsage();
                    if (du != null && du.get(td) != null) ttr += du.get(td);
                    tsr += us.getSuccessfulRequests(); tfr += us.getFailedRequests();
                }
            }
            return ApiKeyListVO.builder().items(items).total(items.size())
                .enabledCount(en).disabledCount(dis).expiredCount(exp)
                .summary(ApiKeyListVO.Summary.builder().todayTotalRequests(ttr)
                    .todaySuccessfulRequests(tsr).todayFailedRequests(tfr).build()).build();
        });
    }

    public Mono<ApiKeyVO> getApiKeyByIdVO(String kid) {
        return Mono.fromCallable(() -> {
            String kh = keyIdIndex.get(kid);
            if (kh == null) throw new IllegalArgumentException("API Key不存在: " + kid);
            ApiKey ak = apiKeyCache.get(kh);
            if (ak == null) throw new IllegalArgumentException("API Key缓存不一致: " + kid);
            return convertToVO(ak);
        });
    }

    public Mono<ApiKeyVO> enableApiKey(String kid) {
        return Mono.fromCallable(() -> {
            String kh = keyIdIndex.get(kid);
            if (kh == null) throw new IllegalArgumentException("API Key不存在: " + kid);
            ApiKey ak = apiKeyCache.get(kh);
            if (ak == null) throw new IllegalArgumentException("API Key缓存不一致: " + kid);
            final boolean previous = ak.isEnabled();
            ak.setEnabled(true);
            try {
                apiKeyPersistenceService.upsertSingleApiKey(apiKeyCache, kh);
            } catch (IllegalStateException e) {
                ak.setEnabled(previous);   // #1245：没落库就退回原状态
                throw e;
            }
            log.info("启用API Key成功: {}", kid);
            return convertToVO(ak);
        });
    }

    public Mono<ApiKeyVO> disableApiKey(String kid) {
        return Mono.fromCallable(() -> {
            String kh = keyIdIndex.get(kid);
            if (kh == null) throw new IllegalArgumentException("API Key不存在: " + kid);
            ApiKey ak = apiKeyCache.get(kh);
            if (ak == null) throw new IllegalArgumentException("API Key缓存不一致: " + kid);
            final boolean previous = ak.isEnabled();
            ak.setEnabled(false);
            try {
                apiKeyPersistenceService.upsertSingleApiKey(apiKeyCache, kh);
            } catch (IllegalStateException e) {
                ak.setEnabled(previous);   // #1245：没落库就退回原状态，别让「禁用」只停在本副本内存里
                throw e;
            }
            log.info("禁用API Key成功: {}", kid);
            return convertToVO(ak);
        });
    }

    public Mono<ApiKeyBatchExportVO> exportApiKeys() { return apiKeyBatchService.exportApiKeys(apiKeyCache); }

    public Mono<ApiKeyBatchImportResult> importApiKeys(ApiKeyBatchImportRequest req, String by, String ip) {
        return apiKeyBatchService.importApiKeys(req, apiKeyCache, keyIdIndex, by, ip);
    }

    public Mono<Integer> rotateExpiredKeys() { return apiKeyBatchService.rotateExpiredKeys(apiKeyCache, keyIdIndex); }

    public Mono<ApiKeyCreationVO> forceRotateKey(String kid, String by) {
        return apiKeyBatchService.forceRotateKey(kid, apiKeyCache, keyIdIndex, by);
    }

    public Mono<Integer> cleanupExpiredKeys() { return apiKeyBatchService.cleanupExpiredKeys(apiKeyCache); }

    public Mono<ApiKeyRotationStats> getRotationStats() {
        return apiKeyBatchService.getRotationStats(apiKeyCache);
    }

    public Mono<ApiKeyExpirationStats> getExpirationStats() {
        return apiKeyBatchService.getExpirationStats(apiKeyCache);
    }

    public boolean hasPersistedAccountConfig() { return apiKeyPersistenceService.hasPersistedAccountConfig(); }

    public void initializeApiKeyFromYaml() {
        apiKeyPersistenceService.initializeApiKeyFromYaml(apiKeyCache, keyIdIndex, loadApiKeysFromConfig());
    }

    public void loadLatestApiKeyConfig() {
        apiKeyPersistenceService.loadLatestApiKeyConfig(apiKeyCache, keyIdIndex, loadApiKeysFromConfig());
    }
    
    /**
     * 加载持久化配置并与 YAML 配置合并（YAML 优先）
     * v2.x 修复：解决 YAML 中定义的 API Key 无法生效的问题
     */
    public void loadAndMergeWithYaml() {
        apiKeyPersistenceService.loadAndMergeWithYaml(apiKeyCache, keyIdIndex, loadApiKeysFromConfig());
    }

    /**
     * 定期从共享存储刷新本副本的 API Key 缓存（跨副本最终一致，#162）。
     *
     * <p>缓存是本副本的内存镜像，只在本进程内更新：多副本下在副本 A 吊销或新建的 Key，
     * 副本 B 原先要等到重启才能感知——其间已吊销的 Key 会继续被放行。本方法让各副本在
     * {@code jairouter.security.api-key.cache-refresh-interval-seconds} 内收敛到共享存储的
     * 最新内容（含移除已删除项）。</p>
     *
     * <p><b>每个副本都必须执行</b>，因此刻意不加跨副本排他锁：加锁会让只有一个副本刷新
     * 自己的缓存，其余副本依旧停留在过期视图。</p>
     */
    @Scheduled(fixedDelayString = "${jairouter.security.api-key.cache-refresh-interval-seconds:60}",
            timeUnit = TimeUnit.SECONDS, scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void refreshCacheFromSharedStore() {
        if (!cacheRefreshEnabled) {
            return;
        }
        int refreshed = apiKeyPersistenceService.refreshApiKeyCache(apiKeyCache, keyIdIndex);
        if (refreshed >= 0) {
            log.debug("本副本 API Key 缓存已刷新，当前 {} 个密钥", refreshed);
        }
    }

    /**
     * 更新 API Key 请求使用统计
     *
     * <p><b>线程语义（issue #262）</b>：{@code saveApiKeysToStore} 是整仓序列化 + 存储写入的
     * 阻塞调用，而本方法经 {@link #validateApiKey(String, String, String)} 由 WebFilter 认证链
     * 调用、运行在 Reactor 非阻塞线程（Netty 事件循环）上时，把工作整体交给
     * {@link reactor.core.scheduler.Schedulers#boundedElastic()} 执行后立即返回；
     * 非 Reactor 线程仍内联执行，保持“方法返回即已写入”的既有语义。</p>
     *
     * @param kid  API Key ID
     * @param succ 本次请求是否成功
     */
    public void updateUsageStatistics(String kid, boolean succ) {
        // 阻塞存储写入不得阻塞 EventLoop（issue #262）
        if (reactor.core.scheduler.Schedulers.isInNonBlockingThread()) {
            reactor.core.scheduler.Schedulers.boundedElastic().schedule(() -> doUpdateUsageStatistics(kid, succ));
            return;
        }
        doUpdateUsageStatistics(kid, succ);
    }

    /**
     * 更新 API Key 请求使用统计的实际实现（阻塞：全量写存储）.
     *
     * <p>必须运行在可阻塞线程上；由 {@link #updateUsageStatistics(String, boolean)} 负责选择执行线程。</p>
     */
    private void doUpdateUsageStatistics(String kid, boolean succ) {
        String kh = keyIdIndex.get(kid);
        if (kh == null) { log.warn("API Key不存在: {}", kid); return; }
        ApiKey ak = apiKeyCache.get(kh);
        if (ak == null) { log.warn("API Key不存在: {}", kid); return; }
        if (ak.getUsage() == null) {
            ak.setUsage(UsageStatistics.builder()
                    .dailyUsage(new HashMap<>())
                    .dailyTokenUsage(new HashMap<>())
                    .totalRequests(0L).successfulRequests(0L).failedRequests(0L)
                    .build());
        }
        // #711：incrementRequest 内部已把当天的 dailyUsage 加 1（UsageStatistics:74-87），
        // 这里再 put 一次会让同一请求被计两次，日配额提前用光、概览页今日请求数翻倍。
        UsageStatistics st = ak.getUsage();
        st.incrementRequest(succ);
        // #811：这里原来是 saveApiKeysToStore(整表序列化 + 整份覆盖)。每个请求都会走到本方法，
        // 多副本/多 Key 时有两个后果：① 每次请求把全部 Key 序列化一遍（写放大，Key 越多越慢）；
        // ② 覆盖写会把存储里「别的副本刚创建/更新的 Key」按本副本的内存快照回滚掉。
        // 用量统计只改自己这一条，因此改成「读回最新文档 + 只替换自己这条」。
        apiKeyPersistenceService.saveSingleApiKey(apiKeyCache, kh);
        log.debug("更新API Key使用统计: {} (成功: {})", kid, succ);
    }

    /**
     * 更新 API Key Token 使用量
     *
     * <p><b>线程语义（issue #115）</b>：{@code saveApiKeysToStore} 是整仓序列化 + 文件/Redis 写入的
     * 阻塞调用，而调用方位于流式 {@code doOnComplete} 等 Reactor 非阻塞线程（Netty 事件循环）上时，
     * 把工作整体交给 {@link reactor.core.scheduler.Schedulers#boundedElastic()} 执行后立即返回；
     * 非 Reactor 线程仍内联执行，保持“方法返回即已写入”的既有语义。</p>
     *
     * @param kid   API Key ID
     * @param tokens 消耗的 Token 数
     */
    public void updateTokenUsage(String kid, long tokens) {
        if (tokens <= 0) {
            return;
        }
        // 阻塞存储写入不得阻塞 EventLoop（issue #115）
        if (reactor.core.scheduler.Schedulers.isInNonBlockingThread()) {
            reactor.core.scheduler.Schedulers.boundedElastic().schedule(() -> doUpdateTokenUsage(kid, tokens));
            return;
        }
        doUpdateTokenUsage(kid, tokens);
    }

    /**
     * 更新 API Key Token 使用量的实际实现（阻塞：全量写存储）.
     *
     * <p>必须运行在可阻塞线程上；由 {@link #updateTokenUsage(String, long)} 负责选择执行线程。</p>
     */
    private void doUpdateTokenUsage(String kid, long tokens) {
        String kh = keyIdIndex.get(kid);
        if (kh == null) {
            log.warn("API Key不存在: {}", kid);
            return;
        }
        ApiKey ak = apiKeyCache.get(kh);
        if (ak == null || ak.getUsage() == null) {
            log.warn("API Key或usage不存在: {}", kid);
            return;
        }
        ak.getUsage().incrementTokens(tokens);
        // #715：只落盘这一个 Key，避免每次用量更新都把全部 Key 整份序列化覆盖
        apiKeyPersistenceService.saveSingleApiKey(apiKeyCache, kh);
        log.debug("更新API Key Token使用量: {} (tokens: {})", kid, tokens);
    }

    /**
     * 重置指定 API Key 的每日配额计数器
     *
     * @param kid API Key ID
     */
    public Mono<Void> resetDailyQuota(String kid) {
        return Mono.fromRunnable(() -> {
            String kh = keyIdIndex.get(kid);
            if (kh == null) throw new IllegalArgumentException("API Key不存在: " + kid);
            ApiKey ak = apiKeyCache.get(kh);
            if (ak == null || ak.getUsage() == null) {
                throw new IllegalArgumentException("API Key或usage不存在: " + kid);
            }
            ak.getUsage().resetDaily();
            // #1245：重置也要可见地失败（计数器已在内存里重置，不落库其它副本会继续按旧值算）
            apiKeyPersistenceService.upsertSingleApiKey(apiKeyCache, kh);
            log.info("重置API Key每日配额: {}", kid);
        });
    }

    private ApiKeyVO convertToVO(ApiKey ak) {
        ApiKeyVO vo = ApiKeyVO.builder().keyId(ak.getKeyId()).description(ak.getDescription())
            .permissions(ak.getPermissions()).enabled(ak.isEnabled()).expired(ak.isExpired())
            .allowedIpAddresses(ak.getAllowedIpAddresses() == null
                ? List.of() : List.copyOf(ak.getAllowedIpAddresses()))
            .createdAt(ak.getCreatedAt()).createdBy(ak.getCreatedBy()).creatorIpAddress(ak.getCreatorIpAddress())
            .rotationPeriodDays(ak.getRotationPeriodDays()).lastRotatedAt(ak.getLastRotatedAt())
            .needsRotation(ak.needsRotation()).expiresAt(ak.getExpiresAt())
            .hourlyRequestLimit(ak.getHourlyRequestLimit())
            .hourlyTokenLimit(ak.getHourlyTokenLimit())
            .dailyRequestLimit(ak.getDailyRequestLimit())
            .dailyTokenLimit(ak.getDailyTokenLimit())
            .monthlyRequestLimit(ak.getMonthlyRequestLimit())
            .monthlyTokenLimit(ak.getMonthlyTokenLimit())
            .rateLimitPerMinute(ak.getRateLimitPerMinute())
            .quotaAlertThreshold(ak.getQuotaAlertThreshold())
            .todayRequestCount(ak.getTodayRequestCount())
            .todayTokenUsage(ak.getTodayTokenUsage())
            .quotaAlertTriggered(ak.isQuotaAlertTriggered())
            .build();
        if (ak.getUsage() != null) {
            vo.setTotalRequests(ak.getUsage().getTotalRequests());
            vo.setSuccessfulRequests(ak.getUsage().getSuccessfulRequests());
            vo.setFailedRequests(ak.getUsage().getFailedRequests());
            vo.setLastUsedAt(ak.getUsage().getLastUsedAt());
        }
        vo.calculateRemainingDays();
        return vo;
    }

    private List<ApiKey> loadApiKeysFromConfig() {
        return securityProperties.getApiKey().getKeys().stream()
            .peek(item -> {
                apiKeyPersistenceService.initializeApiKeyFields(item);
                // #813：YAML 里写的还是旧权限（read/write/delete/admin），必须与「控制台创建」走同一套
                // 归一化（:145 那条路径），否则内置 Key 只拿到 ROLE_READ / ROLE_WRITE，
                // 调任何服务都会被 ServiceRequestHandler#hasServicePermission 判成 403。
                item.setPermissions(validatePermissions(item.getPermissions()));
            })
            .toList();
    }

    public Map<String, ApiKey> getApiKeyCache() { return apiKeyCacheView; }
    public Map<String, String> getKeyIdIndex() { return keyIdIndexView; }

    /**
     * 验证权限列表是否有效.
     *
     * <p>权限值必须是 ServiceTypeConstants 中定义的服务类型（如 chat, embedding 等）。
     *
     * @param permissions 权限列表
     * @return 验证后的权限列表（已过滤无效值）
     */
    public List<String> validatePermissions(final List<String> permissions) {
        // #1586：与批量导入共用同一份规则，避免两条路径的过滤口径漂移。
        return ApiKeyPermissionRules.normalize(permissions);
    }
}
