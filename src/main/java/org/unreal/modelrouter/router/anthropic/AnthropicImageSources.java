/*
 * Copyright 2024 JAiRouter Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.unreal.modelrouter.router.anthropic;

import org.unreal.modelrouter.common.exception.InvalidChatRequestException;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;

/**
 * Anthropic 图片 {@code source} 的安全解析、校验与 OpenAI 兼容 URL 归一化.
 *
 * <p>只接受 base64 与远程 URL 两种形态；base64 按 V1 的白名单与字符集校验，URL 只接受
 * 绝对 http(s) 且带 host。不访问或改写远程地址，也不记录／回显原始 data 或带签名 URL。</p>
 */
final class AnthropicImageSources {

    private static final String TYPE_BASE64 = "base64";
    private static final String TYPE_URL = "url";
    private static final Set<String> SUPPORTED_MEDIA_TYPES =
            Set.of("image/png", "image/jpeg", "image/webp", "image/gif");

    private AnthropicImageSources() {
    }

    /**
     * 从 Anthropic 图片块的 {@code source} 节点解析并校验.
     *
     * @param node 图片块的 source JSON 节点
     * @return 不可变图片源记录
     * @throws InvalidChatRequestException 结构、类型、base64 或 URL 非法（消息可安全外显）
     */
    static AnthropicMessagesRequest.ImageSource parse(final JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new InvalidChatRequestException("image source must be an object");
        }
        final String type = requiredText(node.get("type"), "image source type must be a non-empty string");
        if (TYPE_BASE64.equals(type)) {
            final String mediaType = requiredText(node.get("media_type"),
                    "image source media_type must be a non-empty string");
            if (!SUPPORTED_MEDIA_TYPES.contains(mediaType.toLowerCase(Locale.ROOT))) {
                throw new InvalidChatRequestException("unsupported image media type");
            }
            final String data = requiredText(node.get("data"), "image source data must be a non-empty string");
            if (!isValidBase64(data)) {
                throw new InvalidChatRequestException("invalid base64 data");
            }
            return new AnthropicMessagesRequest.ImageSource(type, mediaType, data, null);
        }
        if (TYPE_URL.equals(type)) {
            final String url = requiredText(node.get("url"), "image source url must be a non-empty string");
            validateHttpUrl(url);
            return new AnthropicMessagesRequest.ImageSource(type, null, null, url);
        }
        throw new InvalidChatRequestException("unsupported image source type");
    }

    /**
     * 把已解析的图片源转成 OpenAI 兼容的 {@code image_url.url}.
     *
     * @param source 图片源
     * @return base64 → {@code data:<media_type>;base64,<data>}；url → 原 URL
     */
    static String toOpenAiImageUrl(final AnthropicMessagesRequest.ImageSource source) {
        if (source == null) {
            throw new InvalidChatRequestException("image source must be an object");
        }
        final String type = requiredText(source.type(), "image source type must be a non-empty string");
        if (TYPE_BASE64.equals(type)) {
            final String mediaType = requiredText(source.mediaType(),
                    "image source media_type must be a non-empty string");
            if (!SUPPORTED_MEDIA_TYPES.contains(mediaType.toLowerCase(Locale.ROOT))) {
                throw new InvalidChatRequestException("unsupported image media type");
            }
            final String data = requiredText(source.data(), "image source data must be a non-empty string");
            if (!isValidBase64(data)) {
                throw new InvalidChatRequestException("invalid base64 data");
            }
            return "data:" + mediaType + ";base64," + data;
        }
        if (TYPE_URL.equals(type)) {
            final String url = requiredText(source.url(), "image source url must be a non-empty string");
            validateHttpUrl(url);
            return url;
        }
        throw new InvalidChatRequestException("unsupported image source type");
    }

    private static String requiredText(final String value, final String message) {
        if (value == null || value.isBlank()) {
            throw new InvalidChatRequestException(message);
        }
        return value;
    }

    private static String requiredText(final JsonNode node, final String message) {
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new InvalidChatRequestException(message);
        }
        return node.asText();
    }

    private static void validateHttpUrl(final String url) {
        try {
            final URI uri = new URI(url);
            final String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new InvalidChatRequestException("image source url must be a valid absolute http(s) URL");
            }
        } catch (URISyntaxException e) {
            throw new InvalidChatRequestException("image source url must be a valid absolute http(s) URL");
        }
    }

    private static boolean isValidBase64(final String raw) {
        final StringBuilder cleaned = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char ch = raw.charAt(i);
            if (!Character.isWhitespace(ch)) {
                cleaned.append(ch);
            }
        }
        final int length = cleaned.length();
        if (length == 0 || length % 4 != 0) {
            return false;
        }
        int padding = 0;
        for (int i = 0; i < length; i++) {
            final char ch = cleaned.charAt(i);
            if (ch == '=') {
                padding++;
                if (i < length - 2 || padding > 2) {
                    return false;
                }
                continue;
            }
            if (padding > 0) {
                return false;
            }
            final boolean alphabet = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == '+' || ch == '/';
            if (!alphabet) {
                return false;
            }
        }
        return true;
    }
}
