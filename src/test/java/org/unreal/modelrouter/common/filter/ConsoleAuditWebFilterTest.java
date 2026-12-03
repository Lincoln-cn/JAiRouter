package org.unreal.modelrouter.common.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.config.event.AuditLogEvent;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 控制台写操作审计过滤器（#1160）
 *
 * <p>核心断言只有一条：**写操作必须发出审计事件、读操作必须不发**。
 * 这条链路此前断在「没有发布点」，一旦这里回归，管理操作页的操作人会静默退回
 * 「未知」，而不会有任何报错 —— 所以用测试把它钉住。</p>
 */
class ConsoleAuditWebFilterTest {

    @Test
    @DisplayName("AUDIT-001 控制台写操作发布一条 serviceConfig 审计事件")
    void writeOperationPublishesAuditEvent() {
        final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        final ConsoleAuditWebFilter filter = new ConsoleAuditWebFilter(publisher);

        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.put("/api/config/health").build());

        filter.filter(exchange, passthrough()).block();

        final ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(captor.capture());
        assertTrue(captor.getValue() instanceof AuditLogEvent, "应发布 AuditLogEvent");
        assertEquals("health.config.update", ((AuditLogEvent) captor.getValue()).operation());
    }

    @Test
    @DisplayName("AUDIT-002 读操作不发布审计事件")
    void readOperationDoesNotPublish() {
        final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        final ConsoleAuditWebFilter filter = new ConsoleAuditWebFilter(publisher);

        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/config/health").build());

        filter.filter(exchange, passthrough()).block();

        verify(publisher, never()).publishEvent(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("AUDIT-003 非控制台路径的写操作不发布审计事件")
    void nonConsolePathDoesNotPublish() {
        final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        final ConsoleAuditWebFilter filter = new ConsoleAuditWebFilter(publisher);

        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.POST, "/v1/chat/completions").build());

        filter.filter(exchange, passthrough()).block();

        verify(publisher, never()).publishEvent(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("AUDIT-004 未登记操作名的写操作不发布审计事件")
    void unregisteredOperationDoesNotPublish() {
        final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        final ConsoleAuditWebFilter filter = new ConsoleAuditWebFilter(publisher);

        final MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.put("/api/unknown/thing").build());

        filter.filter(exchange, passthrough()).block();

        verify(publisher, never()).publishEvent(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("AUDIT-005 审计发布异常只 warn 一次且不影响主流程（#1393）")
    void auditPublishFailureWarnsOnceAndDoesNotBreakFlow() {
        final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        doThrow(new RuntimeException("audit store down"))
                .when(publisher).publishEvent(org.mockito.ArgumentMatchers.any(Object.class));
        final ConsoleAuditWebFilter filter = new ConsoleAuditWebFilter(publisher);

        final Logger appLogger = (Logger) LoggerFactory.getLogger(ConsoleAuditWebFilter.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        appLogger.addAppender(appender);
        try {
            // 连续两次写操作：主流程都不因审计失败而中断
            filter.filter(MockServerWebExchange.from(MockServerHttpRequest.put("/api/config/health").build()), passthrough()).block();
            filter.filter(MockServerWebExchange.from(MockServerHttpRequest.put("/api/config/health").build()), passthrough()).block();

            // 主流程继续：两次都走到了发布点
            verify(publisher, times(2)).publishEvent(org.mockito.ArgumentMatchers.any(Object.class));
            // warn 只出现一次（后续降为 debug 防刷屏），且含操作名可定位
            final long warnCount = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("发布控制台审计事件失败"))
                    .count();
            assertEquals(1, warnCount, "审计失败应 warn 一次并节流后续（#1393）");
        } finally {
            appLogger.detachAppender(appender);
        }
    }

    private static WebFilterChain passthrough() {
        return exchange -> Mono.empty();
    }
}
