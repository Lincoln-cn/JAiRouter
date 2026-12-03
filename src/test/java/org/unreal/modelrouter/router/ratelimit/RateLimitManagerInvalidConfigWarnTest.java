package org.unreal.modelrouter.router.ratelimit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import org.unreal.modelrouter.router.ratelimit.impl.TokenBucketRateLimiter;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * issue #1380：限流配置非法时按不限流放行（不阻断业务），但必须告警并点名
 * configKey 与非法字段；同一 configKey 只告警一次（防刷屏）。
 *
 * <p>此前 {@code tryAcquireRule} 里 {@code !cfg.isValid()} 与其它条件合并直接
 * {@code return true}，非法配置等于「不限流且无日志」。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("非法限流配置放行且告警一次（#1380）")
class RateLimitManagerInvalidConfigWarnTest {

    @Mock
    private ComponentFactory componentFactory;

    @Mock
    private ServiceTypeResolver serviceTypeResolver;

    @Mock
    private ConfigConverterHelper configConverterHelper;

    @DisplayName("非法配置（capacity=0）放行不阻断业务，且同一 configKey 只 WARN 一次")
    @Test
    void invalidConfig_passesThroughAndWarnsOnlyOnce() {
        RateLimitManager manager = newManager();
        /* capacity=0：enabled=true 但不满足 isValid()，首个非法字段是 capacity */
        RateLimitConfig cfg = new RateLimitConfig("token-bucket", 0, 1, "global");
        cfg.setKey("bad-rule");
        assertThat(cfg.isValid()).isFalse();
        assertThat(cfg.firstInvalidField()).isEqualTo("capacity");

        List<ILoggingEvent> events = captureWarns(() -> {
            /* 连续多次请求都必须放行（不因配置错误阻断业务） */
            assertThat(manager.tryAcquireRule("bad-rule", cfg, context())).isTrue();
            assertThat(manager.tryAcquireRule("bad-rule", cfg, context())).isTrue();
            assertThat(manager.tryAcquireRule("bad-rule", cfg, context())).isTrue();
        });

        assertThat(events).as("非法配置必须告警、且同一 configKey 只告警一次（防刷屏）").hasSize(1);
        String message = events.get(0).getFormattedMessage();
        assertThat(message).as("告警必须点名 configKey：").contains("bad-rule");
        assertThat(message).as("告警必须点名非法字段：").contains("capacity");
    }

    @DisplayName("不同 configKey 的非法配置各自告警一次")
    @Test
    void invalidConfig_differentKeysWarnOnceEach() {
        RateLimitManager manager = newManager();
        RateLimitConfig badA = new RateLimitConfig("token-bucket", 0, 1, "global");
        badA.setKey("rule-a");
        RateLimitConfig badB = new RateLimitConfig("token-bucket", 1, 0, "global");
        badB.setKey("rule-b");
        assertThat(badB.firstInvalidField()).isEqualTo("rate");

        List<ILoggingEvent> events = captureWarns(() -> {
            manager.tryAcquireRule("rule-a", badA, context());
            manager.tryAcquireRule("rule-a", badA, context());
            manager.tryAcquireRule("rule-b", badB, context());
            manager.tryAcquireRule("rule-b", badB, context());
        });

        assertThat(events).as("每个 configKey 各告警一次").hasSize(2);
        assertThat(events.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.toList()))
                .anySatisfy(m -> assertThat(m).contains("rule-a").contains("capacity"))
                .anySatisfy(m -> assertThat(m).contains("rule-b").contains("rate"));
    }

    @DisplayName("禁用（enabled=false）是正常状态：放行且不告警")
    @Test
    void disabledConfig_passesWithoutWarn() {
        RateLimitManager manager = newManager();
        RateLimitConfig cfg = new RateLimitConfig("token-bucket", 1, 1, "global");
        cfg.setKey("off-rule");
        cfg.setEnabled(false);

        List<ILoggingEvent> events = captureWarns(
                () -> assertThat(manager.tryAcquireRule("off-rule", cfg, context())).isTrue());

        assertThat(events).as("禁用不是配置错误，不得告警").isEmpty();
    }

    @DisplayName("合法配置不告警、且真实限流照常生效")
    @Test
    void validConfig_enforcesLimitWithoutWarn() {
        RateLimitManager manager = newManager();
        /* capacity=1：第一个请求放行，第二个必须被限流挡住 */
        RateLimitConfig cfg = new RateLimitConfig("token-bucket", 1, 1, "global");
        cfg.setKey("good-rule");
        assertThat(cfg.isValid()).isTrue();
        assertThat(cfg.firstInvalidField()).isNull();

        List<ILoggingEvent> events = captureWarns(() -> {
            assertThat(manager.tryAcquireRule("good-rule", cfg, context())).isTrue();
            assertThat(manager.tryAcquireRule("good-rule", cfg, context()))
                    .as("合法配置必须走真实限流（capacity=1 ⇒ 第二次拒绝）").isFalse();
        });

        assertThat(events).as("合法配置不得告警").isEmpty();
    }

    /** 挂 ListAppender 捕获 RateLimitManager 的 WARN，跑完动作后返回命中「配置非法」的事件 */
    private List<ILoggingEvent> captureWarns(final Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(RateLimitManager.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            return appender.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("配置非法"))
                    .collect(Collectors.toList());
        } finally {
            logger.detachAppender(appender);
        }
    }

    private RateLimitManager newManager() {
        when(serviceTypeResolver.parseServiceType(any())).thenReturn(ServiceType.chat);
        when(configConverterHelper.convertRateLimitConfig(any()))
                .thenAnswer(invocation -> {
                    ModelRouterProperties.RateLimitConfig source =
                            invocation.getArgument(0, ModelRouterProperties.RateLimitConfig.class);
                    return new RateLimitConfig("token-bucket", source.getCapacity(), source.getRate(),
                            source.getScope());
                });
        when(componentFactory.createScopedRateLimiter(any(RateLimitConfig.class)))
                .thenAnswer(invocation ->
                        new ScopedRateLimiterWrapper(invocation.getArgument(0), TokenBucketRateLimiter::new));
        return new RateLimitManager(componentFactory, serviceTypeResolver, configConverterHelper,
                new ModelRouterProperties());
    }

    private RateLimitContext context() {
        return new RateLimitContext(ServiceType.chat, "gpt-4", "203.0.113.7", 1, null, null);
    }
}
