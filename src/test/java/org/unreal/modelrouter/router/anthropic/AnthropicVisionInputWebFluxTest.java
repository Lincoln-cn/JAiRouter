package org.unreal.modelrouter.router.anthropic;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.DispatcherHandler;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.server.WebHandler;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.exceptionhandler.GlobalControllerExceptionHandler;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v3.12-V2 真实 WebFlux 集成：Anthropic 请求体反序列化、翻译链与安全 400 协议.
 */
@DisplayName("V2 Anthropic 图片输入 WebFlux 绑定与错误响应")
class AnthropicVisionInputWebFluxTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PATH = "/v1/messages";
    private static final String VALID_B64 = "QUJDREVGR0g=";
    private static final String BASE64_SECRET =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJ";
    private static final String QUERY_SECRET = "QUERY_LEAK_MARKER";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("真实 WebFlux 绑定含图 Anthropic 请求，经翻译器返回 OpenAI wireMessages")
    void validImageRequestThroughWebFluxProducesOpenAiWire() throws Exception {
        final String body = """
                {"model":"claude-vision","messages":[{"role":"user","content":[
                  {"type":"text","text":"请描述"},
                  {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}},
                  {"type":"image","source":{"type":"url","url":"https://images.example.com/a.jpg?w=100"}}]}]}"""
                .formatted(VALID_B64);

        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(VisionProbeConfig.class)) {
            final HttpHandler httpHandler = WebHttpHandlerBuilder.applicationContext(context).build();
            final MockServerWebExchange exchange = dispatch(httpHandler, body);

            assertEquals(HttpStatus.OK, exchange.getResponse().getStatusCode());
            final JsonNode json = jsonOf(bodyOf(exchange));
            assertEquals("claude-vision", json.path("model").asText());
            final JsonNode wire = json.path("wireMessages");
            assertEquals(1, wire.size());
            assertEquals("user", wire.get(0).path("role").asText());
            final JsonNode parts = wire.get(0).path("content");
            assertEquals(3, parts.size());
            assertEquals("text", parts.get(0).path("type").asText());
            assertEquals("请描述", parts.get(0).path("text").asText());
            assertEquals("image_url", parts.get(1).path("type").asText());
            assertEquals("data:image/png;base64," + VALID_B64,
                    parts.get(1).path("image_url").path("url").asText());
            assertEquals("https://images.example.com/a.jpg?w=100",
                    parts.get(2).path("image_url").path("url").asText());
        }
    }

    @Test
    @DisplayName("非法图片输入经真实 advice 返回 Anthropic 形状 400，响应与日志不含原文")
    void invalidImageRequestsReturnSafe400WithoutLeakingPayload() throws Exception {
        final List<InvalidScenario> scenarios = List.of(
                new InvalidScenario("schema/base64 非法",
                        imageBody("""
                                {"type":"base64","media_type":"image/png","data":"%%%s%%"}"""
                                .formatted(BASE64_SECRET)),
                        "invalid base64 data", BASE64_SECRET, "%%"),
                new InvalidScenario("schema/URL 非法",
                        imageBody("""
                                {"type":"url","url":"ftp://images.example.com/private.png?token=%s"}"""
                                .formatted(QUERY_SECRET)),
                        "image source url must be a valid absolute http(s) URL", QUERY_SECRET),
                new InvalidScenario("schema/不支持的 source type",
                        imageBody("""
                                {"type":"%s","data":"%s"}""".formatted(QUERY_SECRET, BASE64_SECRET)),
                        "unsupported image source type", QUERY_SECRET, BASE64_SECRET),
                new InvalidScenario("翻译/assistant 图片",
                        assistantImageBody(),
                        "image parts are only supported in user messages", VALID_B64),
                new InvalidScenario("翻译/tool_result 内嵌图片",
                        toolResultImageBody(),
                        "image inside tool_result is not supported yet", VALID_B64));

        final Logger logger = (Logger) LoggerFactory.getLogger(GlobalControllerExceptionHandler.class);
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(VisionProbeConfig.class)) {
            final HttpHandler httpHandler = WebHttpHandlerBuilder.applicationContext(context).build();
            for (final InvalidScenario scenario : scenarios) {
                appender.list.clear();
                final MockServerWebExchange exchange = dispatch(httpHandler, scenario.body());

                assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode(), scenario.name());
                final String response = bodyOf(exchange);
                final JsonNode json = jsonOf(response);
                assertEquals("error", json.path("type").asText(), scenario.name());
                assertEquals("invalid_request_error", json.path("error").path("type").asText(), scenario.name());
                assertEquals(scenario.expectedMessage(), json.path("error").path("message").asText(),
                        scenario.name());
                for (final String secret : scenario.secrets()) {
                    assertFalse(response.contains(secret), scenario.name() + " 响应包含敏感原文: " + response);
                }

                final List<ILoggingEvent> matching = new ArrayList<>();
                for (final ILoggingEvent event : appender.list) {
                    if (event.getFormattedMessage().contains("无效的聊天请求")) {
                        matching.add(event);
                    }
                }
                assertFalse(matching.isEmpty(), scenario.name() + " 应命中 InvalidChatRequestException 安全日志");
                final String log = matching.get(0).getFormattedMessage();
                assertTrue(log.contains(scenario.expectedMessage()), scenario.name() + ": " + log);
                for (final String secret : scenario.secrets()) {
                    assertFalse(log.contains(secret), scenario.name() + " 日志包含敏感原文: " + log);
                }
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static String imageBody(final String sourceJson) {
        return """
                {"model":"claude-vision","messages":[{"role":"user","content":[
                  {"type":"image","source":%s}]}]}""".formatted(sourceJson);
    }

    private static String assistantImageBody() {
        return """
                {"model":"claude-vision","messages":[{"role":"assistant","content":[
                  {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}}]}]}"""
                .formatted(VALID_B64);
    }

    private static String toolResultImageBody() {
        return """
                {"model":"claude-vision","messages":[{"role":"user","content":[
                  {"type":"tool_result","tool_use_id":"t1","content":[
                    {"type":"image","source":{"type":"base64","media_type":"image/png","data":"%s"}}]}]}]}"""
                .formatted(VALID_B64);
    }

    private MockServerWebExchange dispatch(final HttpHandler httpHandler, final String body) {
        final MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post(PATH)
                .header("Content-Type", "application/json")
                .body(body));
        httpHandler.handle(exchange.getRequest(), exchange.getResponse()).block(TIMEOUT);
        return exchange;
    }

    private String bodyOf(final MockServerWebExchange exchange) {
        final MockServerHttpResponse response = (MockServerHttpResponse) exchange.getResponse();
        final String body = response.getBodyAsString().block(TIMEOUT);
        return body == null ? "" : body;
    }

    private JsonNode jsonOf(final String body) throws Exception {
        return objectMapper.readTree(body);
    }

    private record InvalidScenario(String name, String body, String expectedMessage, String... secrets) {
    }

    /**
     * 最小 WebFlux 组合：真实请求体解码 + AnthropicRequestTranslator + 真实全局 advice.
     */
    @Configuration
    @EnableWebFlux
    public static class VisionProbeConfig {

        @Bean
        public VisionProbeController visionProbeController() {
            return new VisionProbeController();
        }

        @Bean
        public GlobalControllerExceptionHandler globalControllerExceptionHandler() {
            return new GlobalControllerExceptionHandler();
        }

        @Bean(name = "webHandler")
        public WebHandler webHandler(final ApplicationContext context) {
            return new DispatcherHandler(context);
        }
    }

    @RestController
    public static class VisionProbeController {

        private final AnthropicRequestTranslator translator = new AnthropicRequestTranslator();

        @PostMapping(PATH)
        public Mono<ResponseEntity<Map<String, Object>>> echo(
                @RequestBody final AnthropicMessagesRequest request) {
            final ChatDTO.Request chat = translator.toChatRequest(request, Boolean.FALSE);
            final Map<String, Object> response = new LinkedHashMap<>();
            response.put("model", chat.model());
            response.put("wireMessages", chat.wireMessages());
            response.put("messages", chat.messages());
            return Mono.just(ResponseEntity.ok(response));
        }
    }
}
