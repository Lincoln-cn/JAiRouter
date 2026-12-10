package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.unreal.modelrouter.auth.security.audit.AuditEntityMapper;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.scheduling.ScheduledTaskLock;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityAuditEventEntity;
import org.unreal.modelrouter.persistence.jpa.repository.SecurityAuditEventRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * #1663 第 3 条：归档导出改为「单 writer + 分页」。
 *
 * <p>钉住两点：① 分页查询逐页取出、不是一次 {@code Integer.MAX_VALUE}；
 * ② 全部页写进同一个文件、行数与事件数一致。</p>
 */
@DisplayName("SecurityLogArchiveService 分页导出（#1663 第 3 条）")
class SecurityLogArchiveExportTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("两页事件全部写入同一个归档文件")
    void exportsAllPagesIntoSingleFile() throws Exception {
        final SecurityAuditEventRepository repository = Mockito.mock(SecurityAuditEventRepository.class);
        final AuditEntityMapper mapper = Mockito.mock(AuditEntityMapper.class);
        final ScheduledTaskLock lock = Mockito.mock(ScheduledTaskLock.class);

        final LocalDateTime start = LocalDateTime.of(2026, 12, 1, 0, 0);
        final LocalDateTime end = LocalDateTime.of(2026, 12, 1, 23, 59);

        final AtomicInteger pageCalls = new AtomicInteger();
        when(repository.findByTimeRange(any(), any(), any(Pageable.class))).thenAnswer(invocation -> {
            final Pageable pageable = invocation.getArgument(2);
            final int page = pageCalls.getAndIncrement();
            final List<SecurityAuditEventEntity> content = switch (page) {
                case 0 -> List.of(entity("e-1"), entity("e-2"));
                case 1 -> List.of(entity("e-3"));
                default -> List.of();
            };
            // 总数为 4001（> 一页 2000）⇒ 第一页 hasNext=true，第二页取到 e-3 后结束
            return new PageImpl<>(content, pageable, 4001);
        });
        when(mapper.entityToSecurityEvent(any())).thenAnswer(invocation -> {
            final SecurityAuditEventEntity entity = invocation.getArgument(0);
            return event(entity.getEventId());
        });

        final SecurityLogArchiveService service = new SecurityLogArchiveService(repository, mapper, lock);
        ReflectionTestUtils.setField(service, "archiveBasePath", tempDir.toString());

        final Long exported = service.archiveSecurityLogs(start, end).block();

        assertEquals(3L, exported);
        assertTrue(pageCalls.get() >= 2, "必须分页读取，而不是一次取全量");

        final Path archiveDir = tempDir.resolve("2026-12-01");
        try (var files = Files.list(archiveDir)) {
            final List<Path> archiveFiles = files.toList();
            assertEquals(1, archiveFiles.size(), "所有页写入同一归档文件");
            final List<String> lines = Files.readAllLines(archiveFiles.get(0));
            assertEquals(3, lines.size());
            assertTrue(lines.get(0).contains("user-e-1"), "第一行来自第一页");
            assertTrue(lines.get(2).contains("user-e-3"), "第三行来自第二页");
        }
    }

    private static SecurityAuditEventEntity entity(final String eventId) {
        final SecurityAuditEventEntity entity = new SecurityAuditEventEntity();
        entity.setEventId(eventId);
        entity.setTimestamp(LocalDateTime.of(2026, 12, 1, 10, 0, 0));
        return entity;
    }

    private static SecurityAuditEvent event(final String eventId) {
        return SecurityAuditEvent.builder()
                .eventId(eventId)
                .timestamp(LocalDateTime.of(2026, 12, 1, 10, 0, 0))
                .eventType("SECURITY_EVENT")
                .userId("user-" + eventId)
                .clientIp("127.0.0.1")
                .action("action")
                .success(true)
                .build();
    }
}
