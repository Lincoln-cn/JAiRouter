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

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 请求头脱敏（issue #1509）。
 *
 * <p>控制台侧 {@code web_socket} 握手把 JWT 放在 {@code Sec-WebSocket-Protocol} 的
 * {@code bearer.<jwt>} 子协议里（见 {@code common/ws/WsTokenSubProtocol}）。该头名不含
 * authorization/token/key/secret/password 之类的关键字，按旧规则会被整条明文写入链路日志。</p>
 *
 * <p>这里的规则：敏感头整体替换；{@code Sec-WebSocket-Protocol} 只替换 {@code bearer.*}
 * 子协议、保留 {@code jairrouter.v1} 这类协议标识，便于排障又不落凭据。</p>
 */
final class HeaderRedactor {

    static final String REDACTED = "[REDACTED]";

    private static final String WS_PROTOCOL = "sec-websocket-protocol";

    private static final String BEARER_PREFIX = "bearer.";

    private HeaderRedactor() {
    }

    static Map<String, String> redact(final Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return headers;
        }
        final Map<String, String> sanitized = new LinkedHashMap<>();
        headers.forEach((name, value) -> sanitized.put(
                name,
                isSensitive(name) ? redactValue(name, value) : value));
        return sanitized;
    }

    /**
     * 头名是否属于必须脱敏的类别。
     */
    static boolean isSensitive(final String headerName) {
        if (headerName == null) {
            return false;
        }
        final String lowerName = headerName.toLowerCase();
        return lowerName.contains("authorization")
               || lowerName.contains("token")
               || lowerName.contains("key")
               || lowerName.contains("secret")
               || lowerName.contains("password")
               || lowerName.equals(WS_PROTOCOL);
    }

    /**
     * 按头类型脱敏取值：WebSocket 子协议保留协议标识、只打码凭据段；其余敏感头整体打码。
     */
    static String redactValue(final String headerName, final String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        if (headerName != null && headerName.equalsIgnoreCase(WS_PROTOCOL)) {
            return redactSubProtocols(value);
        }
        return REDACTED;
    }

    private static String redactSubProtocols(final String value) {
        final List<String> parts = Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(part -> !part.isEmpty())
                .toList();
        return parts.stream()
                .map(part -> part.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())
                        ? BEARER_PREFIX + REDACTED
                        : part)
                .collect(Collectors.joining(", "));
    }
}
