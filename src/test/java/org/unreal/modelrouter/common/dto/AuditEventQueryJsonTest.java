package org.unreal.modelrouter.common.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #1851：审计页时间筛选改为下发带 T 的 ISO 本地时间后，后端 DTO 必须能原样绑定。
 */
@DisplayName("AuditEventQuery JSON 绑定（#1851）")
class AuditEventQueryJsonTest {

    @Test
    void bindsIsoLocalDateTimeWithT() {
        ObjectMapper mapper = new ObjectMapper();

        AuditEventQuery query = mapper.readValue(
                "{\"startTime\":\"2026-12-14T10:00:00\",\"endTime\":\"2026-12-14T11:30:00\"}",
                AuditEventQuery.class);

        assertEquals(LocalDateTime.of(2026, 12, 14, 10, 0, 0), query.getStartTime());
        assertEquals(LocalDateTime.of(2026, 12, 14, 11, 30, 0), query.getEndTime());
    }
}
