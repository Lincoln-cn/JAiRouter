package org.unreal.modelrouter.router.rule;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.common.util.IpUtils;
import org.unreal.modelrouter.common.util.SafeRegexValidator;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.rule.model.RuleDefinition;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 规则引擎
 * 按优先级降序匹配规则,首条命中即返回决策;无命中返回 null(走原始路由逻辑)
 * 条件组合:规则内 AND;规则间 OR 用优先级 + 首条命中表达
 */
@Service
public class RuleEngineService {

    private static final Logger logger = LoggerFactory.getLogger(RuleEngineService.class);

    /**
     * 已编译正则的缓存上限（#1267）：规则数量本身有限，但 YAML 与运行时规则都可被改写，
     * 留一个上限避免配置反复变更时缓存的 key 无界增长。
     */
    private static final int MAX_CACHED_PATTERNS = 256;

    private final RuleDefinitionProperties yamlProperties;

    private volatile List<RuleDefinition> rules = new ArrayList<>();

    /**
     * 已编译正则缓存（#1267）。
     *
     * <p>规则引擎对同一个请求会求值两次（选路与服务路由各一次，见 {@code ModelServiceRegistry}），
     * 而每次条件匹配都重新 {@code Pattern.compile(regex)} ⇒ 同一批正则被反复编译。
     * {@link Pattern} 本身线程安全，编译结果可以安全复用。</p>
     *
     * <p>值用 {@link Optional} 包一层：非法或不安全的正则也缓存下来，
     * 否则每次匹配都会重新编译并重复打同一条 warn 日志。编译统一走
     * {@link SafeRegexValidator#compileOrNull(String)}，避免未校验的用户正则触发 ReDoS。</p>
     */
    private final Map<String, Optional<Pattern>> patternCache = new ConcurrentHashMap<>();

    /**
     * 单元测试构造(无 YAML 配置)
     */
    public RuleEngineService() {
        this.yamlProperties = null;
    }

    @Autowired
    public RuleEngineService(final RuleDefinitionProperties yamlProperties) {
        this.yamlProperties = yamlProperties;
    }

    /**
     * 获取 YAML 默认规则(配置属性来源)
     */
    public List<RuleDefinition> getYamlRules() {
        return yamlProperties != null && yamlProperties.getRules() != null
                ? yamlProperties.getRules() : Collections.emptyList();
    }

    /**
     * 热更新规则列表(CRUD 后由 Controller 调用)
     */
    public void reloadRules(final List<RuleDefinition> newRules) {
        List<RuleDefinition> sorted = new ArrayList<>(newRules);
        // 优先级降序;同优先级保持添加顺序(稳定排序)
        sorted.sort((a, b) -> Integer.compare(b.getPriority(), a.getPriority()));
        this.rules = Collections.unmodifiableList(sorted);
        logger.info("规则引擎已加载 {} 条规则", sorted.size());
    }

    /**
     * 求值:按优先级降序匹配,返回首条命中规则;无命中返回 null
     */
    public RuleDecision evaluate(final ModelServiceRegistry.ServiceType serviceType,
                                 final String modelName,
                                 final String clientIp,
                                 final Map<String, String> headers) {
        for (RuleDefinition rule : rules) {
            if (!rule.isEnabled() || rule.getConditions() == null || rule.getConditions().isEmpty()
                    || rule.getAction() == null) {
                continue;
            }
            if (matches(rule, serviceType, modelName, clientIp, headers)) {
                logger.debug("规则命中: id={}, name={}", rule.getId(), rule.getName());
                return new RuleDecision(rule);
            }
        }
        return null;
    }

    private boolean matches(final RuleDefinition rule,
                            final ModelServiceRegistry.ServiceType serviceType,
                            final String modelName,
                            final String clientIp,
                            final Map<String, String> headers) {
        for (RuleDefinition.Condition condition : rule.getConditions()) {
            if (!matchesCondition(condition, serviceType, modelName, clientIp, headers)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesCondition(final RuleDefinition.Condition condition,
                                     final ModelServiceRegistry.ServiceType serviceType,
                                     final String modelName,
                                     final String clientIp,
                                     final Map<String, String> headers) {
        if (condition == null || condition.getType() == null || condition.getOperator() == null) {
            return false;
        }
        return switch (condition.getType()) {
            case SERVICE_TYPE -> matchesValue(String.valueOf(serviceType), condition);
            case MODEL_NAME -> matchesValue(modelName, condition);
            case HEADER -> matchesHeader(headers, condition);
            case CLIENT_IP -> matchesClientIp(clientIp, condition);
            case WEIGHT -> matchesWeight(clientIp, modelName, condition);
        };
    }

    private boolean matchesValue(final String actual, final RuleDefinition.Condition condition) {
        if (actual == null) {
            return false;
        }
        String expected = condition.getValue() == null ? "" : condition.getValue();
        return switch (condition.getOperator()) {
            case EQUALS -> actual.equalsIgnoreCase(expected);
            case CONTAINS -> actual.toLowerCase().contains(expected.toLowerCase());
            case STARTS_WITH -> actual.toLowerCase().startsWith(expected.toLowerCase());
            case REGEX -> matchesRegex(actual, expected);
            case CIDR_MATCH -> false; // 仅适用于 IP
        };
    }

    private boolean matchesHeader(final Map<String, String> headers, final RuleDefinition.Condition condition) {
        if (headers == null || condition.getField() == null || condition.getField().isBlank()) {
            return false;
        }
        String headerValue = headers.entrySet().stream()
                .filter(e -> e.getKey().equalsIgnoreCase(condition.getField()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
        if (headerValue == null) {
            return false;
        }
        String expected = condition.getValue() == null ? "" : condition.getValue();
        return switch (condition.getOperator()) {
            case EQUALS -> headerValue.equalsIgnoreCase(expected);
            case CONTAINS -> headerValue.toLowerCase().contains(expected.toLowerCase());
            case STARTS_WITH -> headerValue.toLowerCase().startsWith(expected.toLowerCase());
            case REGEX -> matchesRegex(headerValue, expected);
            case CIDR_MATCH -> false;
        };
    }

    private boolean matchesClientIp(final String clientIp, final RuleDefinition.Condition condition) {
        if (clientIp == null) {
            return false;
        }
        String expected = condition.getValue() == null ? "" : condition.getValue();
        return switch (condition.getOperator()) {
            case EQUALS -> clientIp.equalsIgnoreCase(expected);
            case CIDR_MATCH -> cidrMatches(clientIp, expected);
            case CONTAINS, STARTS_WITH, REGEX -> matchesValue(clientIp, condition);
        };
    }

    /**
     * WEIGHT 条件:基于 (clientIp + modelName) 稳定哈希,命中百分比区间 [0, weight)
     * 同一请求稳定命中同一规则;weight 默认 50 表示 50%
     */
    private boolean matchesWeight(final String clientIp, final String modelName,
                                   final RuleDefinition.Condition condition) {
        int weight = condition.getWeight() != null ? condition.getWeight()
                : parseWeight(condition.getValue());
        if (weight <= 0) {
            return false;
        }
        String seed = String.valueOf(clientIp) + "|" + modelName;
        // issue #1968: 必须提升为 long 再取绝对值，否则 Integer.MIN_VALUE 的负余数会让任意正权重都命中。
        long hash = Math.abs((long) seed.hashCode());
        return hash % 100 < Math.min(weight, 100);
    }

    private int parseWeight(final String value) {
        if (value == null) {
            return 50;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 50;
        }
    }

    private boolean matchesRegex(final String actual, final String regex) {
        final Optional<Pattern> compiled = compileCached(regex);
        return compiled.isPresent() && compiled.get().matcher(actual).find();
    }

    /**
     * 取编译后的正则，同一表达式只在首次使用时编译（#1267）。
     *
     * @param regex 正则表达式
     * @return 编译结果；非法表达式返回 {@link Optional#empty()}（并已打过一条 warn）
     */
    private Optional<Pattern> compileCached(final String regex) {
        final Optional<Pattern> cached = patternCache.get(regex);
        if (cached != null) {
            return cached;
        }
        if (patternCache.size() >= MAX_CACHED_PATTERNS) {
            patternCache.clear();
        }
        return patternCache.computeIfAbsent(regex, key -> {
            final Pattern compiled = SafeRegexValidator.compileOrNull(key);
            if (compiled == null) {
                logger.warn("规则正则表达式不安全或非法: {}", key);
            }
            return Optional.ofNullable(compiled);
        });
    }

    /**
     * CIDR 匹配,支持 192.168.1.0/24 与精确 IP(掩码 /32)
     *
     * <p>#151 §3.3：实现已提升到 {@link IpUtils#matchesCidr} 供全局复用，此处仅委托，行为不变。</p>
     */
    private boolean cidrMatches(final String ip, final String cidr) {
        return IpUtils.matchesCidr(ip, cidr);
    }
}
