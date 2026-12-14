import request from '@/utils/request'
import type { RouterResponse } from '@/types'

/**
 * 路由行为配置 API
 *
 * 对应后端 RoutingConfigController：
 * - GET /api/config/routing/tags-header  读取调用方标签头准入配置
 * - PUT /api/config/routing/tags-header  部分更新（null 字段不修改）
 *
 * 这两个开关属于 issue #1734 引入的标签头准入控制：`enabled` 是总闸，
 * `allowedPrefix` 是调用方可用的键前缀（空前缀表示不做命名空间隔离）。
 */

/** 标签头准入配置 */
export interface TagsHeaderConfig {
  /** 是否接受调用方 X-JAiRouter-Tags 参与选路 */
  enabled: boolean
  /** 调用方可用的键前缀；空前缀表示不隔离 */
  allowedPrefix: string
  /**
   * 当前值来源：persisted=控制台改过并已落库，default=仍用 yml 默认值，
   * unreadable=存储读取/解析失败（显示的是本副本内存值，见 #1824）
   */
  source?: 'persisted' | 'default' | 'unreadable'
}

/** 更新载荷（不传的字段保持不变） */
export interface TagsHeaderPayload {
  enabled?: boolean
  allowedPrefix?: string
}

/**
 * 读取标签头准入配置
 *
 * GET /api/config/routing/tags-header → RouterResponse<TagsHeaderConfig>
 * 异常时优雅降级返回 null。
 */
export const getTagsHeaderConfig = async (): Promise<TagsHeaderConfig | null> => {
  try {
    const response = await request.get<RouterResponse<TagsHeaderConfig>>(
      '/config/routing/tags-header'
    )
    return response.data.data ?? null
  } catch {
    return null
  }
}

/**
 * 更新标签头准入配置
 *
 * PUT /api/config/routing/tags-header
 * body: { enabled?, allowedPrefix? }，未传字段保持不变；成功返回新配置。
 */
export const updateTagsHeaderConfig = async (
  payload: TagsHeaderPayload
): Promise<TagsHeaderConfig> => {
  const response = await request.put<RouterResponse<TagsHeaderConfig>>(
    '/config/routing/tags-header',
    payload
  )
  return response.data.data as TagsHeaderConfig
}
