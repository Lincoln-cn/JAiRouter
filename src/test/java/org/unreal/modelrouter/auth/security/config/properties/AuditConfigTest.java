/*
 * Copyright (c) 2025 JAiRouter Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.unreal.modelrouter.auth.security.config.properties;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AuditConfig 测试类
 */
@DisplayName("AuditConfig测试")
class AuditConfigTest {

    private AuditConfig auditConfig;

    @BeforeEach
    void setUp() {
        auditConfig = new AuditConfig();
    }

    @Nested
    @DisplayName("默认值测试")
    class DefaultValueTests {

        @Test
        @DisplayName("默认启用审计日志")
        void testDefaultEnabled() {
            assertTrue(auditConfig.isEnabled());
        }

        @Test
        @DisplayName("默认保留天数为90天")
        void testDefaultRetentionDays() {
            assertEquals(90, auditConfig.getRetentionDays());
        }

        @Test
        @DisplayName("默认日志级别为INFO")
        void testDefaultLogLevel() {
            assertEquals("INFO", auditConfig.getLogLevel());
        }

        @Test
        @DisplayName("默认清理时间为凌晨2点")
        void testDefaultCleanupSchedule() {
            assertEquals("0 0 2 * * *", auditConfig.getCleanupSchedule());
        }

        @Test
        @DisplayName("默认不限制存储大小")
        void testDefaultMaxStorageSizeMb() {
            assertEquals(0L, auditConfig.getMaxStorageSizeMb());
        }
    }

    @Nested
    @DisplayName("风险等级保留策略测试")
    class RetentionByRiskLevelTests {

        @Test
        @DisplayName("获取LOW风险等级保留天数")
        void testLowRiskRetention() {
            assertEquals(30, auditConfig.getRetentionDaysByRiskLevel("LOW"));
        }

        @Test
        @DisplayName("获取MEDIUM风险等级保留天数")
        void testMediumRiskRetention() {
            assertEquals(90, auditConfig.getRetentionDaysByRiskLevel("MEDIUM"));
        }

        @Test
        @DisplayName("获取HIGH风险等级保留天数")
        void testHighRiskRetention() {
            assertEquals(365, auditConfig.getRetentionDaysByRiskLevel("HIGH"));
        }

        @Test
        @DisplayName("获取CRITICAL风险等级保留天数")
        void testCriticalRiskRetention() {
            assertEquals(730, auditConfig.getRetentionDaysByRiskLevel("CRITICAL"));
        }

        @Test
        @DisplayName("未知风险等级使用默认值")
        void testUnknownRiskRetention() {
            assertEquals(90, auditConfig.getRetentionDaysByRiskLevel("UNKNOWN"));
        }

        @Test
        @DisplayName("小写键 low=7 绑定后按大写枚举名查询必须命中 7（issue #1428）")
        void testLowercaseConfigKeyMatchesEnumName() {
            // yml 写 retention-by-risk-level.low: 7 时，绑定进来的键是小写 "low"
            // （实测 Spring 对 Map 属性按此形态合并进 map），而调用方传 RiskLevel 枚举名 "LOW"
            Map<String, Integer> bound = new HashMap<>();
            bound.put("low", 7);
            auditConfig.setRetentionByRiskLevel(bound);

            assertEquals(7, auditConfig.getRetentionDaysByRiskLevel("LOW"));
        }

        @Test
        @DisplayName("精确大写键仍返回原值（issue #1428）")
        void testExactUppercaseKeyReturnsOriginalValue() {
            Map<String, Integer> bound = new HashMap<>();
            bound.put("LOW", 7);
            auditConfig.setRetentionByRiskLevel(bound);
            assertEquals(7, auditConfig.getRetentionDaysByRiskLevel("LOW"));

            // 大小写并存时（真实绑定下 yml 小写键会与 Java 默认的大写项并存）仍精确匹配优先
            bound.put("low", 1);
            assertEquals(7, auditConfig.getRetentionDaysByRiskLevel("LOW"));
        }

        @Test
        @DisplayName("未配置任何等级时按内置默认值（issue #1428：默认值不再预置在字段上）")
        void testEmptyMapFallsBackToBuiltinDefaults() {
            auditConfig.setRetentionByRiskLevel(new HashMap<>());
            assertEquals(30, auditConfig.getRetentionDaysByRiskLevel("LOW"));
            assertEquals(90, auditConfig.getRetentionDaysByRiskLevel("MEDIUM"));
            assertEquals(365, auditConfig.getRetentionDaysByRiskLevel("HIGH"));
            assertEquals(730, auditConfig.getRetentionDaysByRiskLevel("CRITICAL"));
        }
    }

    @Nested
    @DisplayName("Setter测试")
    class SetterTests {

        @Test
        @DisplayName("设置所有属性")
        void testSetAllProperties() {
            auditConfig.setEnabled(false);
            auditConfig.setRetentionDays(60);
            auditConfig.setLogLevel("DEBUG");
            auditConfig.setCleanupSchedule("0 0 3 * * *");
            auditConfig.setMaxStorageSizeMb(1000L);

            assertFalse(auditConfig.isEnabled());
            assertEquals(60, auditConfig.getRetentionDays());
            assertEquals("DEBUG", auditConfig.getLogLevel());
            assertEquals("0 0 3 * * *", auditConfig.getCleanupSchedule());
            assertEquals(1000L, auditConfig.getMaxStorageSizeMb());
        }
    }
}
