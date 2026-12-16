package org.unreal.modelrouter.config.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.dto.CircuitBreakerStateHistoryDTO;
import org.unreal.modelrouter.config.service.CircuitBreakerConfigService;
import org.unreal.modelrouter.persistence.jpa.entity.CircuitBreakerStateHistoryEntity;
import org.unreal.modelrouter.router.circuitbreaker.AdaptiveThresholdManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1926：熔断器历史分页接口的 page/size 夹取。
 */
@ExtendWith(MockitoExtension.class)
class CircuitBreakerConfigControllerPagingTest {

    @Mock
    private CircuitBreakerConfigService circuitBreakerConfigService;

    @Mock
    private AdaptiveThresholdManager adaptiveThresholdManager;

    @InjectMocks
    private CircuitBreakerConfigController controller;

    @Test
    void getHistoryClampsNegativePageAndZeroSize() {
        when(circuitBreakerConfigService.getHistory(any(PageRequest.class))).thenReturn(Page.empty());

        ResponseEntity<RouterResponse<Page<CircuitBreakerStateHistoryDTO>>> response =
                controller.getHistory(-1, 0);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        ArgumentCaptor<PageRequest> captor = ArgumentCaptor.forClass(PageRequest.class);
        verify(circuitBreakerConfigService).getHistory(captor.capture());
        assertEquals(0, captor.getValue().getPageNumber());
        assertEquals(1, captor.getValue().getPageSize());
    }

    @Test
    void getHistoryByServiceTypeClampsNegativePageAndOversizedSize() {
        when(circuitBreakerConfigService.getHistoryByServiceType(eq("chat"), any(PageRequest.class)))
                .thenReturn(Page.empty());

        ResponseEntity<RouterResponse<Page<CircuitBreakerStateHistoryDTO>>> response =
                controller.getHistoryByServiceType("chat", -5, 1000);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        ArgumentCaptor<PageRequest> captor = ArgumentCaptor.forClass(PageRequest.class);
        verify(circuitBreakerConfigService).getHistoryByServiceType(eq("chat"), captor.capture());
        assertEquals(0, captor.getValue().getPageNumber());
        assertEquals(100, captor.getValue().getPageSize());
    }
}
