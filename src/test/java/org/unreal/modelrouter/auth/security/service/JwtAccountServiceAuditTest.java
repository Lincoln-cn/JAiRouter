package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.ObjectMapper;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.common.dto.CreateJwtAccountRequest;
import org.unreal.modelrouter.persistence.jpa.entity.JwtAccountEntity;
import org.unreal.modelrouter.persistence.jpa.repository.JwtAccountRepository;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1370 的单元层守卫：JWT 账号的创建 / 改密 / 软删除 / 启停 / 改角色
 * <b>必须发安全审计事件</b>，且事件里<b>绝不出现密码明文或哈希</b>。
 *
 * <p>这些断言同时是 A/B 探针：去掉 {@code JwtAccountService} 里任何一处
 * {@code audit(..)} 调用，本类对应 {@code @Test} 立刻变红。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("issue #1370：JWT 账号变更审计事件守卫")
class JwtAccountServiceAuditTest {

    /** 密码明文哨兵与哈希哨兵：任何一条都不允许出现在审计事件里 */
    private static final String PLAIN_PASSWORD = "P@ssw0rd-PLAIN-SENTINEL";
    private static final String ENCODED_PASSWORD = "$2a$10$encoded-hash-SENTINEL";

    @Mock
    private JwtAccountRepository jwtAccountRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private SecurityAuditService securityAuditService;

    private JwtAccountService jwtAccountService;

    @BeforeEach
    void setUp() {
        jwtAccountService = new JwtAccountService(jwtAccountRepository, passwordEncoder,
                new ObjectMapper(), securityAuditService);
        when(passwordEncoder.encode(anyString())).thenReturn(ENCODED_PASSWORD);
        when(jwtAccountRepository.save(any(JwtAccountEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(securityAuditService.recordEvent(any())).thenReturn(Mono.empty());
    }

    private CreateJwtAccountRequest request(final String username) {
        CreateJwtAccountRequest request = new CreateJwtAccountRequest();
        request.setUsername(username);
        request.setPassword(PLAIN_PASSWORD);
        request.setRoles(List.of("USER"));
        request.setEnabled(true);
        return request;
    }

    private static JwtAccountEntity entity(final String username) {
        return JwtAccountEntity.builder()
                .id(1L)
                .username(username)
                .password(ENCODED_PASSWORD)
                .roles("[\"USER\"]")
                .enabled(true)
                .deleted(Boolean.FALSE)
                .build();
    }

    private List<SecurityAuditEvent> recorded() {
        ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
        verify(securityAuditService, atLeastOnce()).recordEvent(captor.capture());
        return captor.getAllValues();
    }

    /** 事件全量文本：类型在枚举内 + 一个字节的密码哨兵都不能出现 */
    private static void assertEventIsSafeAndInEnum(final SecurityAuditEvent event) {
        assertDoesNotThrow(() -> AuditEventType.valueOf(event.getEventType()),
                "event_type 必须是 AuditEventType 的枚举名（否则实体映射直接抛）");
        final String all = String.valueOf(event.getEventType())
                + "|" + event.getDetails()
                + "|" + event.getAction()
                + "|" + event.getResource()
                + "|" + event.getAdditionalData();
        assertFalse(all.contains(PLAIN_PASSWORD), "审计事件泄漏密码明文: " + all);
        assertFalse(all.contains(ENCODED_PASSWORD), "审计事件泄漏密码哈希: " + all);
        assertFalse(all.toLowerCase().contains("password123"), "审计事件泄漏密码: " + all);
    }

    @Nested
    @DisplayName("创建账号")
    class CreateAccount {

        @Test
        @DisplayName("创建成功后发 ACCOUNT_CREATED：操作者 + 目标 + 变更类型齐备")
        void createsAccount_emitsAccountCreated() {
            jwtAccountService.createAccount(request("alice"));

            List<SecurityAuditEvent> events = recorded();
            assertEquals(1, events.size(), "创建账号应恰好发一条审计事件");
            SecurityAuditEvent event = events.get(0);
            assertEquals(AuditEventType.ACCOUNT_CREATED.name(), event.getEventType());
            assertEquals("CREATE", event.getAction());
            assertEquals("jwt_accounts", event.getResource());
            assertNotNull(event.getUserId(), "必须记操作者");
            assertNotNull(event.getAdditionalData());
            assertEquals("alice", event.getAdditionalData().get("account"));
            assertTrue(event.getAdditionalData().get("roles") instanceof List, "应记角色列表");
            assertEventIsSafeAndInEnum(event);
        }
    }

    @Nested
    @DisplayName("改密 / 改角色 / 启停")
    class UpdateAccount {

        @Test
        @DisplayName("改密发 ACCOUNT_PASSWORD_CHANGED，且只记「已变更」")
        void changesPassword_emitsPasswordChanged() {
            when(jwtAccountRepository.findByUsername("alice")).thenReturn(Optional.of(entity("alice")));
            CreateJwtAccountRequest request = new CreateJwtAccountRequest();
            request.setPassword(PLAIN_PASSWORD);

            jwtAccountService.updateAccount("alice", request);

            List<SecurityAuditEvent> events = recorded();
            assertEquals(1, events.size(), "只改密码应恰好发一条审计事件");
            SecurityAuditEvent event = events.get(0);
            assertEquals(AuditEventType.ACCOUNT_PASSWORD_CHANGED.name(), event.getEventType());
            assertEquals("PASSWORD_CHANGE", event.getAction());
            assertEquals("alice", event.getAdditionalData().get("account"));
            assertEquals(Boolean.TRUE, event.getAdditionalData().get("passwordChanged"));
            // 变更类型只记「已变更」：事件里不允许存在任何密码痕迹
            assertEventIsSafeAndInEnum(event);
        }

        @Test
        @DisplayName("改角色发 PERMISSION_CHANGED，记角色集合")
        void changesRoles_emitsPermissionChanged() {
            when(jwtAccountRepository.findByUsername("alice")).thenReturn(Optional.of(entity("alice")));
            CreateJwtAccountRequest request = new CreateJwtAccountRequest();
            request.setRoles(List.of("ADMIN", "USER"));

            jwtAccountService.updateAccount("alice", request);

            List<SecurityAuditEvent> events = recorded();
            assertEquals(1, events.size());
            SecurityAuditEvent event = events.get(0);
            assertEquals(AuditEventType.PERMISSION_CHANGED.name(), event.getEventType());
            assertEquals("PERMISSION_CHANGE", event.getAction());
            assertEquals("alice", event.getAdditionalData().get("account"));
            assertEquals(List.of("ADMIN", "USER"), event.getAdditionalData().get("roles"));
            assertEventIsSafeAndInEnum(event);
        }

        @Test
        @DisplayName("启停发 ACCOUNT_STATUS_CHANGED")
        void togglesEnabled_emitsStatusChanged() {
            when(jwtAccountRepository.findByUsername("alice")).thenReturn(Optional.of(entity("alice")));
            CreateJwtAccountRequest request = new CreateJwtAccountRequest();
            request.setEnabled(Boolean.FALSE);

            jwtAccountService.updateAccount("alice", request);

            List<SecurityAuditEvent> events = recorded();
            assertEquals(1, events.size());
            SecurityAuditEvent event = events.get(0);
            assertEquals(AuditEventType.ACCOUNT_STATUS_CHANGED.name(), event.getEventType());
            assertEquals("STATUS_CHANGE", event.getAction());
            assertEquals(Boolean.FALSE, event.getAdditionalData().get("enabled"));
            assertEventIsSafeAndInEnum(event);
        }

        @Test
        @DisplayName("一次 PUT 同时改密码 + 角色 + 启停 ⇒ 三类事件都发")
        void changesAll_emitsThreeEvents() {
            when(jwtAccountRepository.findByUsername("alice")).thenReturn(Optional.of(entity("alice")));
            CreateJwtAccountRequest request = request("alice");
            request.setEnabled(Boolean.FALSE);

            jwtAccountService.updateAccount("alice", request);

            List<String> types = recorded().stream().map(SecurityAuditEvent::getEventType).toList();
            assertTrue(types.contains(AuditEventType.ACCOUNT_PASSWORD_CHANGED.name()), "缺改密事件: " + types);
            assertTrue(types.contains(AuditEventType.PERMISSION_CHANGED.name()), "缺角色变更事件: " + types);
            assertTrue(types.contains(AuditEventType.ACCOUNT_STATUS_CHANGED.name()), "缺启停事件: " + types);
            recorded().forEach(JwtAccountServiceAuditTest::assertEventIsSafeAndInEnum);
        }
    }

    @Nested
    @DisplayName("软删除 / 启停端点")
    class DeleteAndToggle {

        @Test
        @DisplayName("软删除发 ACCOUNT_DELETED")
        void deletesAccount_emitsAccountDeleted() {
            when(jwtAccountRepository.findByUsername("alice")).thenReturn(Optional.of(entity("alice")));

            jwtAccountService.deleteAccount("alice");

            List<SecurityAuditEvent> events = recorded();
            assertEquals(1, events.size());
            SecurityAuditEvent event = events.get(0);
            assertEquals(AuditEventType.ACCOUNT_DELETED.name(), event.getEventType());
            assertEquals("DELETE", event.getAction());
            assertEquals("alice", event.getAdditionalData().get("account"));
            assertEventIsSafeAndInEnum(event);
        }

        @Test
        @DisplayName("PATCH /status 启停端点发 ACCOUNT_STATUS_CHANGED")
        void toggleStatus_emitsStatusChanged() {
            when(jwtAccountRepository.findByUsername("alice")).thenReturn(Optional.of(entity("alice")));

            jwtAccountService.toggleAccountStatus("alice", false);

            List<SecurityAuditEvent> events = recorded();
            assertEquals(1, events.size());
            SecurityAuditEvent event = events.get(0);
            assertEquals(AuditEventType.ACCOUNT_STATUS_CHANGED.name(), event.getEventType());
            assertEquals(Boolean.FALSE, event.getAdditionalData().get("enabled"));
            assertEventIsSafeAndInEnum(event);
        }
    }

    @Nested
    @DisplayName("降级口径")
    class Degradation {

        @Test
        @DisplayName("审计写入失败只 warn：主流程照常返回，不抛异常")
        void auditFailure_doesNotBreakMainFlow() {
            when(securityAuditService.recordEvent(any()))
                    .thenReturn(Mono.error(new RuntimeException("db down")));

            jwtAccountService.createAccount(request("alice"));

            verify(jwtAccountRepository).save(any(JwtAccountEntity.class));
        }
    }
}
