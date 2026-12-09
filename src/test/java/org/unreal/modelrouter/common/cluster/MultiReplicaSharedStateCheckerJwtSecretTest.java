package org.unreal.modelrouter.common.cluster;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多副本下 JWT 签名密钥必须共用的启动告警（#919）。
 *
 * <p>{@code jairouter.security.jwt.secret} 的默认值是 {@code ${JWT_SECRET:${random.uuid}}}：
 * 未设置环境变量时每个副本各自随机生成，副本 A 签发的令牌在副本 B 上验签失败（间歇性 401）。
 * 生产 profile 有门闩兜底，dev / staging 没有，因此补一条启动告警。</p>
 *
 * <p>#1644：原先用 {@code OutputCaptureExtension} 的共享缓冲区 + {@code before.length()}
 * 截取「本次新增输出」判定静默，在 CI 上偶发把 919-001 的告警读成 919-003 的输出而红。
 * 改为给被测类的 logger 挂 {@link ListAppender}，只断言本次调用产生的事件，与全局输出
 * 缓冲区彻底隔离。</p>
 */
class MultiReplicaSharedStateCheckerJwtSecretTest {

    private Logger checkerLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attachAppender() {
        checkerLogger = (Logger) LoggerFactory.getLogger(MultiReplicaSharedStateChecker.class);
        appender = new ListAppender<>();
        appender.start();
        checkerLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        checkerLogger.detachAppender(appender);
        appender.stop();
    }

    private static MultiReplicaSharedStateChecker checker() {
        return new MultiReplicaSharedStateChecker(new MockEnvironment());
    }

    private List<String> warnMessages() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    @DisplayName("919-001: 多副本且未设置 JWT_SECRET → 告警说明令牌无法跨副本")
    void warnsWhenMultiReplicaWithoutJwtSecret() {
        checker().warnIfJwtSecretNotShared(true, null);

        List<String> warnings = warnMessages();
        assertEquals(1, warnings.size(), "应只产生一条告警：" + warnings);
        assertTrue(warnings.get(0).contains("未设置 JWT_SECRET"), warnings.get(0));
        assertTrue(warnings.get(0).contains("间歇性 401"), warnings.get(0));
    }

    @Test
    @DisplayName("919-002: 设置了 JWT_SECRET 就不再告警")
    void staysSilentWhenJwtSecretConfigured() {
        checker().warnIfJwtSecretNotShared(true, "shared-secret-for-all-replicas");
        assertTrue(warnMessages().isEmpty(), "不应产生告警：" + warnMessages());
    }

    @Test
    @DisplayName("919-003: 单副本不打扰")
    void staysSilentForSingleReplica() {
        checker().warnIfJwtSecretNotShared(false, null);
        assertTrue(warnMessages().isEmpty(), "不应产生告警：" + warnMessages());
    }
}
