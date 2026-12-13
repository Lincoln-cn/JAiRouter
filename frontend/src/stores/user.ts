import { defineStore } from 'pinia'
import { ref, computed, onScopeDispose } from 'vue'
import request from '@/utils/request'
import { i18n } from '@/i18n'
import { decodeJwtPayload } from '@/utils/jwt'
import type { ApiResponse, RouterResponse } from '@/types'

// i18n.global.t 轻量包装（兜底 Error 文案，调用时求值，随语言切换生效）
const gt = (key: string): string =>
  (i18n.global as unknown as { t: (key: string) => string }).t(key)

/**
 * 从 `catch` 捕获的未知异常里取后端错误文案。
 * 优先取 axios 风格的 `response.data.message`，其次 `Error.message`；
 * 两者都没有则返回 undefined，由调用方回落 i18n 文案（#521：替代 `catch (error: any)`）。
 */
const extractErrorMessage = (error: unknown): string | undefined => {
  if (typeof error !== 'object' || error === null) return undefined
  const err = error as { response?: { data?: { message?: string } }; message?: string }
  return err.response?.data?.message ?? err.message
}

// 用户信息接口
export interface UserInfo {
  username: string
  roles?: string[]
  permissions?: string[]
  [key: string]: unknown
}

// 定义登录响应数据类型
interface LoginResponseData {
  token: string
  tokenType: string
  expiresIn: number
}

/** 菜单 audience（与 menu.ts 的 Audience 同名同义）。 */
export type Audience = 'admin' | 'maintainer' | 'user' | 'observer' | 'auditor'

export const useUserStore = defineStore('user', () => {
  const token = ref<string | null>(localStorage.getItem('admin_token'))
  const userInfo = ref<UserInfo | null>(null)
  // v2.9.8 RBAC: 当前用户权限码列表（来自 JWT permissions claim，无 ROLE_ 前缀）
  const permissions = ref<string[]>([])
  let refreshTimer: number | null = null

  // 从JWT token解析角色
  const parseRolesFromToken = (jwtToken: string): string[] => {
    const payload = decodeJwtPayload(jwtToken)
    if (!payload) return []
    const roles = payload.roles ?? payload.authorities
    return Array.isArray(roles) ? (roles as string[]) : []
  }

  // v2.9.8 RBAC: 从JWT token解析权限码（同 parseRolesFromToken 模式）
  // 旧版本签发的令牌无 permissions claim 时返回空数组
  const parsePermissionsFromToken = (jwtToken: string): string[] => {
    const payload = decodeJwtPayload(jwtToken)
    if (!payload) return []
    return Array.isArray(payload.permissions) ? (payload.permissions as string[]) : []
  }

  // 从JWT token解析用户名
  const parseUsernameFromToken = (jwtToken: string): string => {
    const payload = decodeJwtPayload(jwtToken)
    return payload && typeof payload.sub === 'string' ? payload.sub : ''
  }

  /**
   * 用令牌刷新内存态（不写 localStorage）：登录/刷新成功、以及跨标签页同步时共用。
   * 与 `setToken` 拆开是为了让「跟随其它标签页已写入的令牌」不会再次覆盖存储。
   */
  const applyToken = (raw: string | null) => {
    token.value = raw
    if (!raw) {
      userInfo.value = null
      permissions.value = []
      return
    }
    const roles = parseRolesFromToken(raw)
    const perms = parsePermissionsFromToken(raw)
    permissions.value = perms
    userInfo.value = { username: parseUsernameFromToken(raw), roles, permissions: perms }
  }

  // v3.0.3 修复：冷启动（F5 / 深链 / 新标签页）时 localStorage 只有 admin_token，
  // userInfo 与 permissions 均为空 → 路由守卫的 meta.roles 判定（/security/*、/system/*）
  // 误判为无角色并重定向到仪表板。这里在 store 初始化时用既有 token 补齐用户信息
  // （与 setToken 同源解析），使冷启动与应用内行为一致。
  if (token.value) {
    applyToken(token.value)
  }

  // #1780：多标签页共享同一个 admin_token。任一标签页刷新令牌后，其它标签页必须跟随，
  // 否则它们会继续拿内存里的旧令牌去刷新，被后端按「刷新即吊销」判为失败并互相踢下线。
  if (typeof window !== 'undefined') {
    const onStorage = (event: StorageEvent): void => {
      if (event.key === 'admin_token') {
        applyToken(event.newValue)
      }
    }
    window.addEventListener('storage', onStorage)
    // issue #1822：HMR 重载模块或测试逐个 createPinia() 会叠加监听；store 的 effectScope
    // 销毁时成对解绑（生产下 store 常驻，仅在热更新/测试中触发）。
    onScopeDispose(() => window.removeEventListener('storage', onStorage))
  }

  // 检查是否为管理员
  const isAdmin = computed(() => {
    return userInfo.value?.roles?.includes('ADMIN') || false
  })

  // 检查是否有指定角色
  const hasRole = (role: string): boolean => {
    return userInfo.value?.roles?.includes(role) || false
  }

  // 检查是否有任意一个角色
  const hasAnyRole = (roles: string[]): boolean => {
    if (!userInfo.value?.roles) return false
    return roles.some(role => userInfo.value!.roles!.includes(role))
  }

  // 角色 → 菜单 audience 的映射（与后端角色模板一一对应；未知角色不映射任何 audience）
  const AUDIENCE_BY_ROLE: Record<string, Audience> = {
    ADMIN: 'admin',
    OPERATOR: 'maintainer',
    USER: 'user',
    VIEWER: 'observer',
    AUDITOR: 'auditor',
    SLA_READONLY: 'maintainer',
    SLA_OPERATOR: 'maintainer'
  }

  /**
   * 当前用户所属的 audience 集合
   *
   * 未知角色不做映射（宁可少给可见面）：若某天新增角色模板而这里没登记，
   * 该角色只会看到「未声明 audience」的菜单项（概览、客户端接入）。
   */
  const audiences = computed<Audience[]>(() => {
    const roles = (userInfo.value?.roles ?? []).map(role => role.trim().toUpperCase())
    // ADMIN 是权限超集，也是「身份超集」：jwt.yml 里的 admin 账号同时挂了 USER，
    // 若按角色逐个累加，概览组会同时给出「仪表板」和「我的用量」两套首页，
    // 用户每次登录都要判断自己现在是谁。这里让 ADMIN 只保留 admin 身份。
    if (roles.includes('ADMIN')) {
      return ['admin']
    }
    const set = new Set<Audience>()
    roles.forEach(role => {
      const audience = AUDIENCE_BY_ROLE[role]
      if (audience) set.add(audience)
    })
    return Array.from(set)
  })

  // v2.9.8 RBAC: 检查是否拥有指定权限码（menu/路由守卫过滤用）
  const hasPermission = (code: string): boolean => {
    // ADMIN 拥有全部权限（超集）
    if (isAdmin.value) return true
    const list = permissions.value
    // 权限数据为空 = 没有任何权限码（旧令牌缺 permissions claim、自定义角色未授权）。
    // 后端对未命中 URL 规则按 DENY_ALL 拒绝（PermissionAuthorizationManager#DEFAULT_POLICY），
    // 前端必须同口径：放行只会得到「菜单全显示、逐页 403」的假门控（#1780）。
    if (!list || list.length === 0) return false
    return list.includes(code)
  }

  const setToken = (newToken: string) => {
    applyToken(newToken)
    localStorage.setItem('admin_token', newToken)
  }

  const clearToken = () => {
    token.value = null
    localStorage.removeItem('admin_token')
    userInfo.value = null
    permissions.value = []

    if (refreshTimer) {
      clearInterval(refreshTimer)
      refreshTimer = null
    }
  }

  const isAuthenticated = () => {
    return !!token.value
  }

  // 启动定时刷新令牌
  const startTokenRefresh = () => {
    if (refreshTimer) {
      clearInterval(refreshTimer)
    }

    refreshTimer = window.setInterval(async () => {
      if (token.value) {
        try {
          await refreshToken()
        } catch (error) {
          console.error('自动刷新令牌失败:', error)
          // 只清本页状态，**不删共享的 admin_token**：删了会把其它标签页一起踢下线。
          // 普通请求每次都从 localStorage 读令牌，所以本页登出不影响它们（#1780）。
          token.value = null
          userInfo.value = null
          permissions.value = []
          if (refreshTimer) {
            clearInterval(refreshTimer)
            refreshTimer = null
          }
          import('@/router').then(({ default: router }) => {
            router.push('/login')
          })
        }
      }
    }, 30 * 60 * 1000)
  }

  // 刷新令牌方法
  const refreshToken = async () => {
    // 与普通请求同源：每次都取 localStorage 里的最新值，而不是 store 初始化时的内存副本。
    // 另一个标签页刚刷新过时，这里会直接拿到新令牌，避免用已吊销的旧令牌（#1780）。
    const current = localStorage.getItem('admin_token') ?? token.value
    if (!current) {
      throw new Error(gt('errors.tokenRefreshFailed'))
    }
    try {
      const response = await request.post<ApiResponse<LoginResponseData>>('/auth/jwt/refresh', {
        token: current
      })

      if (response.data.success && response.data.data) {
        const newToken = response.data.data.token
        setToken(newToken)
        return response.data
      } else {
        throw new Error(response.data.message || gt('errors.tokenRefreshFailed'))
      }
    } catch (error) {
      // 另一个标签页抢先刷新并吊销了旧令牌：共享存储里已经是新令牌，本页跟随即可，
      // 不应视为失败，更不能清掉存储把对方也踢下线。
      const latest = localStorage.getItem('admin_token')
      if (latest && latest !== current) {
        applyToken(latest)
        return undefined
      }
      console.error('令牌刷新请求失败:', error)
      throw new Error(extractErrorMessage(error) || gt('errors.tokenRefreshFailed'))
    }
  }

  // 登录方法
  const login = async (username: string, password: string) => {
    try {
      const response = await request.post<ApiResponse<LoginResponseData>>('/auth/jwt/login', {
        username,
        password
      })
      
      if (response.data.success && response.data.data) {
        const jwtToken = response.data.data.token
        setToken(jwtToken)
        startTokenRefresh()
        return response.data
      } else {
        throw new Error(response.data.message || gt('errors.loginFailed'))
      }
    } catch (error) {
      console.error('登录请求失败:', error)
      throw new Error(extractErrorMessage(error) || gt('errors.loginFailed'))
    }
  }

  // 登出方法
  const logout = async () => {
    try {
      if (token.value) {
        const username = parseUsernameFromToken(token.value)
        await request.post('/auth/jwt/revoke', {
          token: token.value,
          userId: username,
          reason: '用户主动登出'
        })
      }
    } catch (error) {
      console.error('登出请求失败:', error)
    } finally {
      clearToken()
    }
  }

  // 获取用户信息（POST /auth/jwt/validate，后端仅 @PostMapping）
  const getUserInfo = async () => {
    try {
      const response = await request.post<RouterResponse<{ valid: boolean; userId: string; message: string }>>(
        '/auth/jwt/validate',
        { token: token.value }
      )
      
      if (response.data.success && response.data.data) {
        const validation = response.data.data
        if (validation.valid && validation.userId) {
          // Validate endpoint returns userId; preserve roles/permissions parsed from JWT
          if (userInfo.value) {
            userInfo.value.username = validation.userId
          } else {
            userInfo.value = { username: validation.userId }
          }
          return userInfo.value
        }
      }
    } catch (error) {
      console.error('获取用户信息失败:', error)
      clearToken()
      throw error
    }
  }

  return {
    token,
    userInfo,
    permissions,
    isAdmin,
    setToken,
    clearToken,
    isAuthenticated,
    hasRole,
    hasAnyRole,
    audiences,
    hasPermission,
    login,
    logout,
    getUserInfo,
    refreshToken,
    startTokenRefresh,
    parseRolesFromToken,
    parsePermissionsFromToken,
    parseUsernameFromToken
  }
})
