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

package org.unreal.modelrouter.common.serializer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetLevel;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetPeriod;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetRequest;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetScopeType;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetStatus;
import org.unreal.modelrouter.auth.security.quota.budget.CostBudgetView;
import org.unreal.modelrouter.monitor.dto.CostReportDTO;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 成本金额的 JSON 契约测试（#2074）。
 *
 * <p>浏览器只能用 IEEE-754 number 解析 JSON 数字，超过 2^53 的金额（或较小的 8 位小数）
 * 会被舍入/丢位。这里守住三组接口的金额输出必须是普通十进制字符串，同时确认预算写入请求
 * 仍能接收该字符串并无损转成 BigDecimal。</p>
 */
@DisplayName("成本金额 JSON 契约 #2074")
class BigDecimalPlainStringSerializationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("预算配置视图的限额以普通十进制字符串输出且全部位数保留")
    void budgetViewSerializesLimitAsPlainString() throws Exception {
        String limit = "9999999999.99999999";
        CostBudgetView view = new CostBudgetView(1L, CostBudgetScopeType.GLOBAL, "*",
                CostBudgetPeriod.MONTHLY, "USD", new BigDecimal(limit), true, null, null);

        String json = objectMapper.writeValueAsString(view);

        assertTrue(json.contains("\"limitAmount\":\"" + limit + "\""), json);
    }

    @Test
    @DisplayName("预算状态金额与利用率全部输出字符串，极小值不用科学计数法")
    void budgetStatusSerializesAllDecimalFieldsAsPlainStrings() throws Exception {
        CostBudgetStatus status = new CostBudgetStatus(1L, CostBudgetScopeType.GLOBAL, "*",
                CostBudgetPeriod.DAILY, "USD",
                new BigDecimal("0.00000001"), new BigDecimal("0.00000001"),
                new BigDecimal("0.00000002"), new BigDecimal("1.000000"),
                CostBudgetLevel.EXCEEDED, true, null, null, null);

        String json = objectMapper.writeValueAsString(status);

        assertTrue(json.contains("\"limitAmount\":\"0.00000001\""), json);
        assertTrue(json.contains("\"spentAmount\":\"0.00000001\""), json);
        assertTrue(json.contains("\"remainingAmount\":\"0.00000002\""), json);
        assertTrue(json.contains("\"utilizationRatio\":\"1.000000\""), json);
        assertFalse(json.contains("E-8"), json);
    }

    @Test
    @DisplayName("成本报表的币种合计输出字符串，不丢小数位")
    void costReportSerializesTotalCostAsString() throws Exception {
        CostReportDTO report = CostReportDTO.builder()
                .byCurrency(List.of(CostReportDTO.CurrencyCost.builder()
                        .currency("USD")
                        .totalCost(new BigDecimal("0.00000001"))
                        .requestCount(1L)
                        .totalTokens(2L)
                        .build()))
                .build();

        String json = objectMapper.writeValueAsString(report);

        assertTrue(json.contains("\"totalCost\":\"0.00000001\""), json);
    }

    @Test
    @DisplayName("预算写入请求可接收 JSON 字符串形式的金额并不丢位")
    void budgetRequestAcceptsPlainStringLimitWithoutLoss() throws Exception {
        String limit = "9999999999.99999999";
        String json = "{\"scopeType\":\"GLOBAL\",\"period\":\"MONTHLY\",\"currency\":\"USD\","
                + "\"limitAmount\":\"" + limit + "\",\"enabled\":true}";

        CostBudgetRequest request = objectMapper.readValue(json, CostBudgetRequest.class);

        assertEquals(0, new BigDecimal(limit).compareTo(request.limitAmount()));
        assertEquals(limit, request.limitAmount().toPlainString());
    }
}
