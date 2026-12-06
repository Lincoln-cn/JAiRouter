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

package org.unreal.modelrouter.monitor.tracing.logger.builder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 请求头脱敏规则（issue #1509）。
 */
@DisplayName("请求头脱敏：WebSocket 子协议里的 JWT 不落盘")
class HeaderRedactorTest {

    private static final String WS_HEADER = "Sec-WebSocket-Protocol";

    private static final String JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJhZG1pbiJ9.c2lnbmF0dXJl";

    @Test
    @DisplayName("bearer.<jwt> 子协议被打码，协议标识保留")
    void redactsBearerSubProtocolButKeepsProtocolName() {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put(WS_HEADER, "jairrouter.v1, bearer." + JWT);

        final Map<String, String> sanitized = HeaderRedactor.redact(headers);

        assertThat(sanitized.get(WS_HEADER)).isEqualTo("jairrouter.v1, bearer.[REDACTED]");
        assertThat(sanitized.get(WS_HEADER)).doesNotContain(JWT);
    }

    @Test
    @DisplayName("多个 bearer 子协议全部打码，非凭据子协议保留")
    void redactsEveryBearerSubProtocol() {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put(WS_HEADER, "jairrouter.v1, bearer." + JWT + ", bearer.another.token");

        final Map<String, String> sanitized = HeaderRedactor.redact(headers);

        assertThat(sanitized.get(WS_HEADER))
                .isEqualTo("jairrouter.v1, bearer.[REDACTED], bearer.[REDACTED]");
    }

    @Test
    @DisplayName("authorization 等敏感头整体打码")
    void redactsAuthorizationHeaders() {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + JWT);
        headers.put("X-API-Key", "sk-test-api-key-12345678");
        headers.put("X-Auth-Token", JWT);

        final Map<String, String> sanitized = HeaderRedactor.redact(headers);

        assertThat(sanitized.get("Authorization")).isEqualTo("[REDACTED]");
        assertThat(sanitized.get("X-API-Key")).isEqualTo("[REDACTED]");
        assertThat(sanitized.get("X-Auth-Token")).isEqualTo("[REDACTED]");
    }

    @Test
    @DisplayName("普通请求头原样保留")
    void keepsOrdinaryHeaders() {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("User-Agent", "curl/8.5.0");

        final Map<String, String> sanitized = HeaderRedactor.redact(headers);

        assertThat(sanitized).containsEntry("Content-Type", "application/json")
                .containsEntry("User-Agent", "curl/8.5.0");
    }

    @Test
    @DisplayName("没有 bearer 段时只做去空白，不吞掉协议名")
    void keepsPlainSubProtocols() {
        assertThat(HeaderRedactor.redactValue(WS_HEADER, "jairrouter.v1"))
                .isEqualTo("jairrouter.v1");
    }

    @Test
    @DisplayName("空值、空 map 与 null 头名不抛异常")
    void handlesEmptyInputs() {
        assertThat(HeaderRedactor.redact(null)).isNull();
        assertThat(HeaderRedactor.redact(Map.of())).isEmpty();
        assertThat(HeaderRedactor.redactValue(WS_HEADER, "")).isEmpty();
        assertThat(HeaderRedactor.isSensitive(null)).isFalse();
    }
}
