package org.unreal.modelrouter.router.capability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v3.11 A1：实例能力标签三态解析单测.
 *
 * <p>保留键 {@code capability.tools}：true → SUPPORTED，false → UNSUPPORTED，
 * 缺失/非法 → UNKNOWN；解析器只读自己认识的键。</p>
 */
@DisplayName("实例能力元数据解析")
class CapabilityMetadataResolverTest {

    private CapabilityMetadataResolver resolver;
    private Logger resolverLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        resolver = new CapabilityMetadataResolver();
        resolverLogger = (Logger) LoggerFactory.getLogger(CapabilityMetadataResolver.class);
        appender = new ListAppender<>();
        appender.start();
        resolverLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        resolverLogger.detachAppender(appender);
        appender.stop();
    }

    private CapabilitySupport resolve(final String value) {
        final Map<String, String> tags = new HashMap<>();
        tags.put("capability.tools", value);
        return resolver.resolve(tags, Capability.TOOLS, "instance-a");
    }

    @Test
    @DisplayName("true / 带空白与大写的 TRUE → SUPPORTED")
    void trueValuesAreSupported() {
        assertEquals(CapabilitySupport.SUPPORTED, resolve("true"));
        assertEquals(CapabilitySupport.SUPPORTED, resolve(" TRUE "));
        assertEquals(CapabilitySupport.SUPPORTED, resolve("True"));
    }

    @Test
    @DisplayName("false / 带空白与大写的 FALSE → UNSUPPORTED")
    void falseValuesAreUnsupported() {
        assertEquals(CapabilitySupport.UNSUPPORTED, resolve("false"));
        assertEquals(CapabilitySupport.UNSUPPORTED, resolve(" False "));
        assertEquals(CapabilitySupport.UNSUPPORTED, resolve("FALSE"));
    }

    @Test
    @DisplayName("键缺失、tags 为 null / 空 Map → UNKNOWN")
    void missingKeyIsUnknown() {
        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(null, Capability.TOOLS, "instance-a"));
        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(Map.of(), Capability.TOOLS, "instance-a"));
        assertEquals(CapabilitySupport.UNKNOWN,
                resolver.resolve(Map.of("tier", "pro"), Capability.TOOLS, "instance-a"));
    }

    @Test
    @DisplayName("空串 / 非法值 → UNKNOWN")
    void invalidValuesAreUnknown() {
        assertEquals(CapabilitySupport.UNKNOWN, resolve(""));
        assertEquals(CapabilitySupport.UNKNOWN, resolve("   "));
        assertEquals(CapabilitySupport.UNKNOWN, resolve("yes"));
        assertEquals(CapabilitySupport.UNKNOWN, resolve("1"));
        assertEquals(CapabilitySupport.UNKNOWN, resolve("enabled"));
    }

    @Test
    @DisplayName("其它 capability.* 与普通标签不参与能力判断")
    void unrelatedTagsAreIgnored() {
        final Map<String, String> tags = Map.of(
                "capability.vision", "true",
                "capability.tools.extra", "true",
                "tools", "true");

        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(tags, Capability.TOOLS, "instance-a"));
    }

    @Test
    @DisplayName("同一实例同一键的非法值只打一次 WARN，不刷屏")
    void invalidValueWarnsOncePerInstanceAndKey() {
        final Map<String, String> tags = Map.of("capability.tools", "maybe");

        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(tags, Capability.TOOLS, "instance-a"));
        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(tags, Capability.TOOLS, "instance-a"));
        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(tags, Capability.TOOLS, "instance-a"));

        assertEquals(1, appender.list.size(), "同一实例同一键只应告警一次");
        final ILoggingEvent event = appender.list.get(0);
        assertEquals(Level.WARN, event.getLevel());
        assertTrue(event.getFormattedMessage().contains("capability.tools"));
        assertTrue(event.getFormattedMessage().contains("maybe"));
        assertTrue(event.getFormattedMessage().contains("instance-a"));
    }

    @Test
    @DisplayName("不同实例的非法值各告警一次；合法值不告警")
    void warnDeduplicationIsScopedToInstance() {
        assertEquals(CapabilitySupport.SUPPORTED, resolve("true"));
        assertTrue(appender.list.isEmpty(), "合法值不应打 WARN");

        final Map<String, String> invalid = Map.of("capability.tools", "maybe");
        resolver.resolve(invalid, Capability.TOOLS, "instance-a");
        resolver.resolve(invalid, Capability.TOOLS, "instance-a");
        resolver.resolve(invalid, Capability.TOOLS, "instance-b");
        resolver.resolve(invalid, Capability.TOOLS, "instance-b");

        assertEquals(2, appender.list.size());
        assertTrue(appender.list.get(0).getFormattedMessage().contains("instance-a"));
        assertTrue(appender.list.get(1).getFormattedMessage().contains("instance-b"));
    }

    @Test
    @DisplayName("VISION 复用三态解析，与 capability.tools 声明互相独立")
    void visionSupportsSameTriStateAndIsIndependentFromTools() {
        assertEquals(CapabilitySupport.SUPPORTED,
                resolver.resolve(Map.of("capability.vision", " TRUE "), Capability.VISION, "instance-v"));
        assertEquals(CapabilitySupport.UNSUPPORTED,
                resolver.resolve(Map.of("capability.vision", "false"), Capability.VISION, "instance-v"));
        assertEquals(CapabilitySupport.UNKNOWN,
                resolver.resolve(Map.of("capability.tools", "true"), Capability.VISION, "instance-v"));
        assertEquals(CapabilitySupport.UNKNOWN,
                resolver.resolve(Map.of("vision", "true"), Capability.VISION, "instance-v"));
    }

    @Test
    @DisplayName("VISION 非法值告警点名 capability.vision 且保持 UNKNOWN")
    void invalidVisionValueWarnsUnderVisionKey() {
        final Map<String, String> tags = Map.of("capability.vision", "maybe");

        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(tags, Capability.VISION, "instance-v"));
        assertEquals(CapabilitySupport.UNKNOWN, resolver.resolve(tags, Capability.VISION, "instance-v"));

        assertEquals(1, appender.list.size());
        assertEquals(Level.WARN, appender.list.get(0).getLevel());
        assertTrue(appender.list.get(0).getFormattedMessage().contains("capability.vision"));
    }
}
