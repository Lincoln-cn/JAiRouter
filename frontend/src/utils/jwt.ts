/**
 * 解码 JWT 的 payload 段。
 *
 * issue #1819：此前调用方用 `JSON.parse(atob(token.split('.')[1]))` 直接解码。
 * JWT 的 payload 是 base64url 且按 UTF-8 编码，`atob` 只能处理 ASCII：
 * 非 ASCII 字符（如中文账号名）会被解成乱码、`JSON.parse` 抛错，前端于是拿到
 * 空角色/空权限——表现为「后端有权限、前端全拒绝」。
 *
 * 这里做三件事：base64url → base64（`-`/`_` 还原、补 padding）、按字节解码、
 * 按 UTF-8 还原文本。解不出来时返回 null，调用方保持原有的空值语义。
 */
export const decodeJwtPayload = (
  jwtToken: string | null | undefined
): Record<string, unknown> | null => {
  if (!jwtToken) {
    return null
  }
  const parts = jwtToken.split('.')
  if (parts.length < 2 || !parts[1]) {
    return null
  }
  try {
    const base64 = parts[1].replace(/-/g, '+').replace(/_/g, '/')
    const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4)
    const binary = atob(padded)
    const bytes = Uint8Array.from(binary, (char) => char.charCodeAt(0))
    const json = new TextDecoder('utf-8').decode(bytes)
    const payload: unknown = JSON.parse(json)
    return payload !== null && typeof payload === 'object'
      ? (payload as Record<string, unknown>)
      : null
  } catch {
    return null
  }
}
