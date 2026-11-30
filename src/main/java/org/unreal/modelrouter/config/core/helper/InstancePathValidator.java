package org.unreal.modelrouter.config.core.helper;

/**
 * 实例 {@code path} 写入侧校验（issue #1280）：path 只能是相对路径。
 *
 * <p>实例的 {@code path} 表示「该实例的接口路径」，最终与实例 {@code baseUrl} 拼成出站
 * 请求 URL。Spring 的 URI 构造在 path 是绝对 URL（如 {@code http://169.254.169.254/latest/meta-data/}）
 * 时会忽略 baseUrl、直接把 path 当成目标地址 —— 云元数据这类被 {@link SsrfGuard} 显式封禁的
 * 地址就能借此绕过（{@code UrlSecurityValidator} 有意放行私网/回环，拦不住这条路径）。</p>
 *
 * <p>本类是写入侧的第一道闸门；出站侧另有同源断言
 * （{@code org.unreal.modelrouter.router.adapter.OutboundRequestUriGuard}）做纵深防御，
 * 防止其他写入路径（如直接改库）绕过这里的校验。</p>
 */
public final class InstancePathValidator {

    private InstancePathValidator() {
    }

    /**
     * 校验实例 path 只能是相对路径，并把空路径归一为 {@code null}。
     *
     * <p>规则：</p>
     * <ul>
     *   <li>{@code null} 或空白 → 视为空路径，允许，返回 {@code null}；</li>
     *   <li>其余相对路径（{@code /v1/chat/completions}、{@code v1/chat/completions} 等）允许，原样返回；</li>
     *   <li>拒绝：含 {@code ://} 的（绝对 URL）；以 {@code //} 或 {@code \} 开头的（协议相对/UNC 形态）；
     *       含控制字符（换行、回车等）的。</li>
     * </ul>
     *
     * @param rawPath 落库前的原始 path
     * @return 归一后的 path（空路径为 {@code null}）
     * @throws IllegalArgumentException path 违规
     */
    public static String validateInstancePath(final String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        for (int i = 0; i < rawPath.length(); i++) {
            if (Character.isISOControl(rawPath.charAt(i))) {
                throw new IllegalArgumentException(
                        "实例 path 只能是相对路径，不得包含控制字符（换行、回车等）: " + describe(rawPath));
            }
        }
        if (rawPath.contains("://")) {
            throw new IllegalArgumentException(
                    "实例 path 只能是相对路径，不得是绝对 URL: " + describe(rawPath));
        }
        if (rawPath.startsWith("//") || rawPath.startsWith("\\")) {
            throw new IllegalArgumentException(
                    "实例 path 只能是相对路径，不得以 // 或 \\ 开头（协议相对地址）: " + describe(rawPath));
        }
        return rawPath;
    }

    /**
     * 把不可信输入转成可安全放进异常消息/日志的形态：控制字符转 {@code ?}，并截断长度。
     */
    private static String describe(final String rawPath) {
        final int limit = 100;
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rawPath.length() && i < limit; i++) {
            char ch = rawPath.charAt(i);
            sb.append(Character.isISOControl(ch) ? '?' : ch);
        }
        if (rawPath.length() > limit) {
            sb.append("…");
        }
        return sb.toString();
    }
}
