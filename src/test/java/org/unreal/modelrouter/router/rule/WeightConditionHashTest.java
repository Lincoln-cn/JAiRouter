package org.unreal.modelrouter.router.rule;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.rule.model.RuleDefinition;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * WEIGHT 条件对 Integer.MIN_VALUE 哈希种子的百分比分桶回归测试（#1968）。
 */
@DisplayName("RuleEngineService WEIGHT 条件哈希边界测试")
class WeightConditionHashTest {

    private static final String CLIENT_IP = "127.0.0.1";
    private static final String MIN_HASH_MODEL = "!ccqbs";

    private RuleDefinition weightRule(final int weight) {
        RuleDefinition.Condition condition = new RuleDefinition.Condition();
        condition.setType(RuleDefinition.ConditionType.WEIGHT);
        condition.setOperator(RuleDefinition.Operator.EQUALS);
        condition.setWeight(weight);
        RuleDefinition rule = new RuleDefinition();
        rule.setId("weight-" + weight);
        rule.setName("weight-" + weight);
        rule.setPriority(1);
        rule.setEnabled(true);
        rule.setConditions(List.of(condition));
        rule.setAction(new RuleDefinition.Action(
                RuleDefinition.ActionType.TARGET_MODEL, "target-model"));
        return rule;
    }

    private RuleDecision evaluate(final RuleEngineService engine, final String clientIp,
                                  final String modelName, final int weight) {
        engine.reloadRules(List.of(weightRule(weight)));
        return engine.evaluate(ModelServiceRegistry.ServiceType.chat, modelName, clientIp, null);
    }

    @Test
    @DisplayName("WEIGHT-HASH-001: 种子哈希为 Integer.MIN_VALUE 时按绝对值 2147483648 的 48 号桶判定")
    void minValueHashUsesExpectedBucket() {
        assertEquals(Integer.MIN_VALUE, (CLIENT_IP + "|" + MIN_HASH_MODEL).hashCode());
        RuleEngineService engine = new RuleEngineService();

        // 48 % 100 的 48 号桶：仅 weight > 48 命中，weight=1 不再被负余数全量命中。
        assertNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 1));
        assertNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 10));
        assertNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 48));
        assertNotNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 49));
        assertNotNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 50));
        assertNotNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 100));
    }

    @Test
    @DisplayName("WEIGHT-HASH-002: MIN_VALUE 种子重复求值稳定")
    void minValueHashIsDeterministic() {
        RuleEngineService engine = new RuleEngineService();
        for (int i = 0; i < 5; i++) {
            assertNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 48));
            assertNotNull(evaluate(engine, CLIENT_IP, MIN_HASH_MODEL, 49));
        }
    }

    @Test
    @DisplayName("WEIGHT-HASH-003: 其它正/负哈希种子的分桶保持不变")
    void ordinarySeedsKeepExistingBuckets() {
        RuleEngineService engine = new RuleEngineService();
        String[][] seeds = {
            {"127.0.0.1", "gpt-4", "59"},
            {"10.0.0.5", "gpt-4", "52"},
            {"192.168.1.7", "claude-3", "9"},
            {"10.0.0.1", "gpt-4", "72"},
            {"10.0.0.2", "gpt-4o", "34"}
        };
        for (String[] seed : seeds) {
            int legacyBucket = Math.abs((seed[0] + "|" + seed[1]).hashCode()) % 100;
            assertEquals(Integer.parseInt(seed[2]), legacyBucket);
            for (int weight : new int[] {1, 34, 50, 59, 72, 100}) {
                RuleDecision decision = evaluate(engine, seed[0], seed[1], weight);
                if (legacyBucket < weight) {
                    assertNotNull(decision, seed[0] + "|" + seed[1] + " weight=" + weight);
                } else {
                    assertNull(decision, seed[0] + "|" + seed[1] + " weight=" + weight);
                }
            }
        }
    }

}
