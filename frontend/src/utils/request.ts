import axios, { type AxiosInstance, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios'
import type { ApiResponse } from '@/types'

// Create axios instance
const request: AxiosInstance = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL,
  timeout: 60000, // 增加到60秒
  headers: {
    'Content-Type': 'application/json'
  }
})

// Request interceptor
request.interceptors.request.use(
  (config: InternalAxiosRequestConfig) => {
    // 记录请求信息用于调试（#1514：生产构建不打请求明细）
    if (import.meta.env.DEV) {
      console.log('发送请求:', {
        method: config.method?.toUpperCase(),
        url: config.url,
        baseURL: config.baseURL,
        fullURL: `${config.baseURL}${config.url}`
      })
    }
    
    // Add JWT token using the correct header name for JAiRouter
    const token = localStorage.getItem('admin_token')
    
    // 检查是否是JWT token获取接口，如果不是则添加token头部
    const isTokenEndpoint = config.url && (
      config.url.includes('/auth/jwt/login') || 
      config.url.includes('/auth/jwt/refresh')
    )
    
    if (token && config.headers && !isTokenEndpoint) {
      config.headers['X-Jairouter-Token'] = token
    }
    // issue #1818：记下本次请求实际发出的令牌，401 时用它判断「失效的是不是当前会话」
    ;(config as { _jairRouterToken?: string | null })._jairRouterToken =
      isTokenEndpoint ? null : token
    return config
  },
  error => {
    return Promise.reject(error)
  }
)

// Response interceptor
request.interceptors.response.use(
  (response: AxiosResponse<ApiResponse>) => {
    return response
  },
  error => {
    if (error.response?.status === 401) {
      // 检查请求是否来自API测试场
      // 通过检查请求URL中是否包含v1 API端点来判断
      const isPlaygroundApiRequest = error.config?.url && (
        error.config.url.includes('/v1/chat/completions') ||
        error.config.url.includes('/v1/embeddings') ||
        error.config.url.includes('/v1/rerank') ||
        error.config.url.includes('/v1/audio/speech') ||
        error.config.url.includes('/v1/audio/transcriptions') ||
        error.config.url.includes('/v1/images/generations') ||
        error.config.url.includes('/v1/images/edits')
      )
      
      if (!isPlaygroundApiRequest) {
        // issue #1818：只清理「本次请求实际发出的令牌」，否则并发刷新后旧请求的 401
        // 会把另一标签页刚写入的新令牌删掉。
        const sentToken = (error.config as { _jairRouterToken?: string | null } | undefined)
          ?._jairRouterToken ?? null
        const currentToken = localStorage.getItem('admin_token')
        const tokenRefreshed = sentToken !== null && currentToken !== sentToken
        if (!tokenRefreshed && sentToken !== null) {
          // Handle unauthorized access for platform management requests
          localStorage.removeItem('admin_token')
          // 同时清掉 Pinia 里的登录态：只删 localStorage 的话，跳转到登录页后守卫读 store
          // 仍认为已登录，可以回退进页面并继续拿到 401（issue #1498）。
          import('@/stores/user').then(({ useUserStore }) => {
            useUserStore().clearToken()
          })
          // 使用router进行跳转，确保使用正确的base path
          import('@/router').then(({ default: router }) => {
            router.push({ name: 'login' })
          })
        }
      }
      // API测试场的401错误不进行路由跳转，让组件自行处理和显示错误信息
    }

    // 管理面业务失败现在返回 4xx/5xx（issue #94），错误信息仍是后端约定的
    // RouterResponse{success:false, message, errorCode}。若不处理，
    // 调用方 ElMessage.error(e.message) 只会显示 "Request failed with status code 400"，
    // 后端的中文提示会丢失。这里把后端 message 提升到 error.message，并保留 errorCode 便于排障。
    const serverBody = error.response?.data
    if (serverBody && serverBody.success === false) {
      if (typeof serverBody.message === 'string' && serverBody.message) {
        error.message = serverBody.message
      }
      if (serverBody.errorCode) {
        error.serverErrorCode = serverBody.errorCode
      }
    }

    return Promise.reject(error)
  }
)

export default request
