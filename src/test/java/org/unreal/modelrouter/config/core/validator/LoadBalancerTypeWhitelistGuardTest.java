package org.unreal.modelrouter.config.core.validator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.ConfigurationValidator;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1258：负载均衡类型 / 限流算法白名单必须与工厂实际实现一致。
 *
 * <p>这类「两份清单各写一遍」的结构只要没有守卫，就一定会再次走岔 —— 历史上已经分成三份（启动期校验器、
 * {@code ConfigurationValidator}、{@code ComponentFactory} 的 switch），后果是「文档在教的值被判非法、
 * 进程起不来」与「白名单放行但工厂没有分支、静默回落」。本测试用源码守卫把两边钉在一起：
 * 任何一侧单独增删一个值都会红。</p>
 *
 * <p>为什么是源码守卫而不是实例化工厂：{@code ComponentFactory} 需要注入 {@code ConfigurationValidator}
 * 与可选的 {@code TracingWrapperFactory}，用 mock 实例化只能验证「我 mock 的那几个值」，验不到真实 switch 的分支面。</p>
 */
class LoadBalancerTypeWhitelistGuardTest {

    private static final Path FACTORY = Path.of(
            "src/main/java/org/unreal/modelrouter/router/factory/ComponentFactory.java");
    private static final Path CONFIGURATION_VALIDATOR = Path.of(
            "src/main/java/org/unreal/modelrouter/config/core/ConfigurationValidator.java");
    private static final Path INTEGRITY_VALIDATOR = Path.of(
            "src/main/java/org/unreal/modelrouter/config/core/validator/ConfigIntegrityValidator.java");

    private static final Pattern CASE_LITERAL = Pattern.compile("case\\s+\"([^\"]+)\"\\s*->");

    @Test
    @DisplayName("GRD-1258-001 负载均衡：白名单 == 工厂 switch 分支（双向）")
    void loadBalancerWhitelistMatchesFactory() throws IOException {
        final Set<String> factoryCases = extractSwitchCases(FACTORY, "createLoadBalancer");
        assertEquals(new TreeSet<>(ConfigurationValidator.SUPPORTED_LOAD_BALANCER_TYPES),
                new TreeSet<>(factoryCases),
                "ConfigurationValidator.SUPPORTED_LOAD_BALANCER_TYPES 与 ComponentFactory#createLoadBalancer 的 "
                        + "switch 分支不一致：只在一侧出现的值会导致「校验通过但静默回落」或「校验拒绝导致启动失败」");
    }

    @Test
    @DisplayName("issue #1817：LoadBalancerManager 的权威清单 == ConfigurationValidator（第三份不能各说各话）")
    void managerStrategySetMatchesValidator() {
        assertEquals(new TreeSet<>(ConfigurationValidator.SUPPORTED_LOAD_BALANCER_TYPES),
                new TreeSet<>(LoadBalancerManager.supportedStrategies()),
                "LoadBalancerManager 的权威策略清单必须与 ConfigurationValidator.SUPPORTED_LOAD_BALANCER_TYPES 一致；"
                        + "只在 manager 一侧新增会让 isSupportedStrategy 放行而配置校验拒绝");
    }

    @Test
    @DisplayName("GRD-1258-002 限流算法：白名单 == 工厂 switch 分支（双向）")
    void rateLimitWhitelistMatchesFactory() throws IOException {
        final Set<String> factoryCases = extractSwitchCases(FACTORY, "createRateLimiter");
        assertEquals(new TreeSet<>(ConfigurationValidator.SUPPORTED_RATE_LIMIT_ALGORITHMS),
                new TreeSet<>(factoryCases),
                "ConfigurationValidator.SUPPORTED_RATE_LIMIT_ALGORITHMS 与 ComponentFactory#createRateLimiter 的 "
                        + "switch 分支不一致");
    }

    @Test
    @DisplayName("GRD-1258-003 两个校验器都引用共享白名单，而不是各写一份字面量")
    void bothValidatorsUseTheSharedWhitelist() throws IOException {
        final String configurationValidator = Files.readString(CONFIGURATION_VALIDATOR, StandardCharsets.UTF_8);
        assertTrue(configurationValidator.contains("SUPPORTED_LOAD_BALANCER_TYPES.contains"),
                "ConfigurationValidator#isValidLoadBalanceType 必须引用 SUPPORTED_LOAD_BALANCER_TYPES");
        assertTrue(configurationValidator.contains("SUPPORTED_RATE_LIMIT_ALGORITHMS.contains"),
                "ConfigurationValidator#isValidRateLimitAlgorithm 必须引用 SUPPORTED_RATE_LIMIT_ALGORITHMS");

        final String integrityValidator = Files.readString(INTEGRITY_VALIDATOR, StandardCharsets.UTF_8);
        assertTrue(integrityValidator.contains("ConfigurationValidator.SUPPORTED_LOAD_BALANCER_TYPES"),
                "ConfigIntegrityValidator 的负载均衡白名单必须引用共享常量");
        assertTrue(integrityValidator.contains("ConfigurationValidator.SUPPORTED_RATE_LIMIT_ALGORITHMS"),
                "ConfigIntegrityValidator 的限流算法白名单必须引用共享常量");
        assertFalse(integrityValidator.contains("\"fixed-window\""),
                "fixed-window 只是计数器指标标签，工厂没有实现，不得出现在可配置算法白名单里");
    }

    @Test
    @DisplayName("GRD-1258-004 反空转：源码提取确实取到了分支（否则上面两条会静默成立）")
    void extractionActuallyFindsBranches() throws IOException {
        final Set<String> lb = extractSwitchCases(FACTORY, "createLoadBalancer");
        final Set<String> rl = extractSwitchCases(FACTORY, "createRateLimiter");
        assertTrue(lb.size() >= 5, "负载均衡分支应至少 5 个，实际提取到: " + lb);
        assertTrue(rl.size() >= 4, "限流算法分支应至少 4 个，实际提取到: " + rl);
        assertTrue(lb.contains("random"), "应包含 random，实际: " + lb);
        assertTrue(rl.contains("token-bucket"), "应包含 token-bucket，实际: " + rl);
    }

    /**
     * 从指定方法的 switch 块里提取所有 {@code case "xxx" ->} 字面量.
     *
     * <p>截取范围 = 方法名首次出现处 → 其后第一个 {@code };\\n}，只在该区间内匹配，
     * 避免把同文件其它 switch 的分支算进来。</p>
     */
    private static Set<String> extractSwitchCases(final Path path, final String methodName) throws IOException {
        final String source = Files.readString(path, StandardCharsets.UTF_8);
        final int methodIndex = source.indexOf(methodName + "(");
        assertTrue(methodIndex >= 0, path + " 里找不到方法 " + methodName);

        final int switchIndex = source.indexOf("switch", methodIndex);
        assertTrue(switchIndex > methodIndex, path + " 的 " + methodName + " 里找不到 switch");

        final int blockEnd = source.indexOf("};", switchIndex);
        assertTrue(blockEnd > switchIndex, path + " 的 " + methodName + " 的 switch 没有以 }; 结束");

        final String block = source.substring(switchIndex, blockEnd);
        final Matcher matcher = CASE_LITERAL.matcher(block);
        final Set<String> cases = new TreeSet<>();
        while (matcher.find()) {
            cases.add(matcher.group(1));
        }
        return cases;
    }
}
