package org.unreal.modelrouter.router.adapter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 下游响应体的安全日志摘要（#725 定型的口径，#1303 抽为公共出口供多处复用）.
 *
 * <p>响应体含用户 prompt / 模型补全内容 / 上游错误页里的 PII，整段落进日志会随采集长期外流。
 * 本类只产出「长度 + UTF-8 字节数 + SHA-256 前缀」，正文一律不进摘要：摘要足以与调用历史或
 * 服务端保全的原始响应做对齐，排障不再需要正文。</p>
 *
 * @author JAiRouter Team
 * @since 3.5.6
 */
public final class ResponseBodyLogSummary {

    /** 响应体摘要的 SHA-256 前缀长度（够在服务端保全的原文里对齐，不构成内容泄漏）. */
    private static final int BODY_DIGEST_PREFIX = 16;

    private ResponseBodyLogSummary() {
    }

    /**
     * 把响应体压成可安全落日志的摘要：字符数/字节数 + SHA-256 前缀.
     *
     * @param body 响应体（可能为 {@code null}）
     * @return 形如 {@code 42 chars/48 bytes sha256=1f3c9a...} 的摘要；{@code null} 体返回 {@code "null"}
     */
    public static String summarizeForLog(final Object body) {
        if (body == null) {
            return "null";
        }
        final String text = body.toString();
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return text.length() + " chars/" + bytes.length + " bytes sha256=" + sha256Prefix(bytes);
    }

    private static String sha256Prefix(final byte[] bytes) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            final StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.substring(0, BODY_DIGEST_PREFIX);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必带算法；真缺失时宁可不给摘要也不能退化成输出正文
            return "unavailable";
        }
    }
}
