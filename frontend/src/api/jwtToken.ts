import request from '@/utils/request'
import type {RouterResponse} from '@/types'
import { i18n } from '@/i18n'
const { t: gt } = i18n.global as unknown as {
  t: (key: string, named?: Record<string, string | number>) => string
}

// 定义JWT令牌信息类型（基于设计文档的JwtTokenInfo）
export interface JwtTokenInfo {
    id: string              // 令牌ID (UUID)
    userId: string          // 用户ID
    tokenHash: string       // 令牌哈希值 (SHA-256)
    issuedAt: string        // 颁发时间
    expiresAt: string       // 过期时间
    status: 'ACTIVE' | 'REVOKED' | 'EXPIRED'  // 令牌状态
    deviceInfo?: string     // 设备信息
    ipAddress?: string      // IP地址
    revokeReason?: string   // 撤销原因
    revokedAt?: string      // 撤销时间
    revokedBy?: string      // 撤销者
    createdAt: string       // 创建时间
    updatedAt: string       // 更新时间
}

// 分页结果类型
export interface PagedResult<T> {
    content: T[]
    totalElements: number
    totalPages: number
    size: number
    page: number
    first: boolean
    last: boolean
    hasNext: boolean
    hasPrevious: boolean
}

// 清理结果类型（对应后端 JwtCleanupService.CleanupResult）
export interface CleanupResult {
    removedTokens: number
    removedBlacklistEntries: number
    startTime: string
    endTime: string
    durationMs: number
    success: boolean
    errorMessage?: string | null
    details?: Record<string, unknown> | null
    totalRemoved?: number
}

// 定义令牌撤销请求类型
export interface TokenRevokeRequest {
    token: string
    userId?: string
    reason?: string
}

// 定义批量令牌撤销请求类型
export interface BatchTokenRevokeRequest {
    tokens: string[]
    reason?: string
}

// 批量撤销结果摘要（issue #1297：等待全部撤销完成后返回聚合摘要）
export interface BatchRevokeResult {
    total: number        // 实际尝试撤销的令牌数（空白令牌被跳过）
    succeeded: number    // 成功撤销数
    failed: number       // 失败数
    failures: string[]   // 逐条失败留痕（令牌#N: 错误消息）
}

// 定义黑名单统计信息类型
export interface BlacklistStats {
    memoryBlacklistSize: number
    blacklistEnabled: boolean
    lastCleanupTime: number | string

    /** 后端后续可能追加的统计字段，前端只展示（#520：unknown 而非 any） */
    [key: string]: unknown
}

// 撤销JWT令牌
export const revokeToken = async (revokeRequest: TokenRevokeRequest): Promise<boolean> => {
    try {
        const response = await request.post<RouterResponse<unknown>>('/auth/jwt/revoke', revokeRequest)
        return response.data.success || false
    } catch (error) {
        console.error('撤销JWT令牌失败:', error)
        throw error
    }
}

// 批量撤销JWT令牌（issue #1297：等待全部撤销完成后返回聚合摘要；全部失败时后端返回错误）
export const revokeTokensBatch = async (batchRevokeRequest: BatchTokenRevokeRequest): Promise<BatchRevokeResult> => {
    try {
        const response = await request.post<RouterResponse<BatchRevokeResult>>('/auth/jwt/revoke/batch', batchRevokeRequest)
        const summary = response.data.data
        if (!summary) {
            throw new Error('批量撤销响应缺少结果摘要')
        }
        return summary
    } catch (error) {
        console.error('批量撤销JWT令牌失败:', error)
        throw error
    }
}

// 获取黑名单统计信息
export const getBlacklistStats = async (): Promise<BlacklistStats> => {
    try {
        const response = await request.get<RouterResponse<BlacklistStats>>('/auth/jwt/blacklist/stats')
        return response.data.data || {memoryBlacklistSize: 0, blacklistEnabled: false, lastCleanupTime: ''}
    } catch (error) {
        console.error('获取黑名单统计信息失败:', error)
        throw error
    }
}

// 获取令牌列表（新增的持久化API）
export const getTokens = async (
    page: number = 0, 
    size: number = 20, 
    userId?: string, 
    status?: string
): Promise<PagedResult<JwtTokenInfo>> => {
    try {
        const params: { page: number; size: number; userId?: string; status?: string } = { page, size }
        if (userId) params.userId = userId
        if (status) params.status = status
        
        const response = await request.get<RouterResponse<PagedResult<JwtTokenInfo>>>('/auth/jwt/tokens', { params })
        return response.data.data || {
            content: [],
            totalElements: 0,
            totalPages: 0,
            size: 0,
            page: 0,
            first: true,
            last: true,
            hasNext: false,
            hasPrevious: false
        }
    } catch (error) {
        console.error('获取令牌列表失败:', error)
        throw error
    }
}

// 获取令牌详情（新增的持久化API）
export const getTokenDetails = async (tokenId: string): Promise<JwtTokenInfo> => {
    try {
        const response = await request.get<RouterResponse<JwtTokenInfo>>(`/auth/jwt/tokens/${tokenId}`)
        if (!response.data.data) {
            throw new Error(gt('apiErrors.tokenNotFound'))
        }
        return response.data.data
    } catch (error) {
        console.error('获取令牌详情失败:', error)
        throw error
    }
}

// 清理过期令牌（新增的持久化API）
export const cleanupExpiredTokens = async (): Promise<CleanupResult> => {
    try {
        const response = await request.post<RouterResponse<CleanupResult>>('/auth/jwt/cleanup')
        return response.data.data || {
            removedTokens: 0,
            removedBlacklistEntries: 0,
            startTime: '',
            endTime: '',
            durationMs: 0,
            success: true,
            errorMessage: null,
            details: null
        }
    } catch (error) {
        console.error('清理过期令牌失败:', error)
        throw error
    }
}
