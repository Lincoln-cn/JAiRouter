import { ElMessage } from 'element-plus'

/**
 * 加载/操作失败时的统一可见反馈（#1507）。
 *
 * <p>改造前大量页面的 catch 只有 console.error：403/500 与「确实没有数据」在界面上完全同形，
 * 用户看不出是失败。这里把「写控制台」与「提示用户」绑在一起，避免各页面各写一遍。</p>
 *
 * <p>高频底层噪声（SSE/WS 单条消息解析失败、图表刷新失败）不走这里 —— 它们会刷屏，
 * 仍保留 console.error。</p>
 *
 * @param message 展示给用户的中文文案
 * @param error   原始异常，仅写入控制台
 */
export function notifyFailure(message: string, error?: unknown): void {
  console.error(message, error)
  ElMessage.error(message)
}
