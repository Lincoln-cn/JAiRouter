/**
 * 网关内置适配器端到端验证（真实网关 + 本地测试桩）。
 *
 * 覆盖全部 13 个内置适配器：normal、claude、gemini、cohere、gpustack、ollama、vllm、xinference、
 * localai、nvidia（NVIDIA NIM）、lmstudio（LM Studio）、llamacpp（llama.cpp）、strata（Strata）。
 * 按各适配器真实协议使用桩：OpenAI 兼容端点、Anthropic /v1/messages、Ollama 原生 /api/chat 与
 * NDJSON、Gemini generateContent/streamGenerateContent/batchEmbedContents、Cohere v2 /v2/chat。
 *
 * 前置：以 dev profile 启动含这些适配器的网关（默认 http://127.0.0.1:8080）：
 *   ./mvnw -Dmaven.test.skip=true -Dfrontend.build.skip=true package
 *   java -jar target/model-router-3.12.1.jar --spring.profiles.active=dev
 * 若本地 dev H2 库报 Flyway 校验和不匹配，可改用全新库启动（不改动原库）：
 *   DATABASE_URL="jdbc:h2:file:./target/e2e-data/jairouter;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE" java -jar target/model-router-3.12.1.jar --spring.profiles.active=dev
 * 然后：node scripts/test/adapters-e2e.mjs [baseUrl]
 *
 * 环境变量：E2E_BASE_URL、E2E_USER（默认 admin）、E2E_PASS、E2E_HEALTH_TIMEOUT_MS（默认 90000）。
 * 行为：脚本内在临时端口启动十三家桩服务 → 登录 → 创建临时 API Key →
 *       为每个适配器按支持的能力创建实例（带对应认证头）→ 等 HEALTHY →
 *       调 /v1 各端点断言请求穿行与响应形状 → 清理实例与 API Key → 打印 PASS/FAIL 汇总。
 */
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import {
  MOCK_ADAPTER_KINDS,
  ONE_PIXEL_PNG_B64,
  startMockUpstreams
} from './adapters-mock-server.mjs'

const BASE = (process.argv[2] || process.env.E2E_BASE_URL || 'http://127.0.0.1:8080').replace(/\/+$/, '')
const USER = process.env.E2E_USER || 'admin'
const PASS = process.env.E2E_PASS || 'ChangeMeOnFirstStartup123456'
const CHAT_KINDS = [
  'normal',
  'claude',
  'gemini',
  'cohere',
  'gpustack',
  'ollama',
  'vllm',
  'xinference',
  'localai',
  'nvidia',
  'lmstudio',
  'llamacpp',
  'strata'
]
const STREAM_KINDS = CHAT_KINDS
const VISION_KINDS = [
  'normal',
  'claude',
  'gpustack',
  'vllm',
  'xinference',
  'localai',
  'nvidia',
  'lmstudio',
  'llamacpp',
  'strata'
]
const EMBEDDING_KINDS = [
  'normal',
  'gemini',
  'gpustack',
  'ollama',
  'vllm',
  'xinference',
  'localai',
  'nvidia',
  'lmstudio',
  'llamacpp'
]
const RERANK_KINDS = ['normal', 'gpustack', 'vllm', 'xinference', 'localai', 'llamacpp']
const IMAGE_KINDS = ['normal', 'gpustack', 'localai', 'nvidia', 'strata']
const SERVICE_TYPES = {
  chat: '/v1/chat/completions',
  embedding: '/v1/embeddings',
  rerank: '/v1/rerank',
  imgGen: '/v1/images/generations'
}
const INSTANCE_PLAN = [
  ...CHAT_KINDS.map((kind) => ({ serviceType: 'chat', kind })),
  // Gemini 原生流式端点与生成端点路径不同（:streamGenerateContent vs :generateContent），单独建一个 chat 实例。
  { serviceType: 'chat', kind: 'gemini', variant: 'stream' },
  ...EMBEDDING_KINDS.map((kind) => ({ serviceType: 'embedding', kind })),
  ...RERANK_KINDS.map((kind) => ({ serviceType: 'rerank', kind })),
  ...IMAGE_KINDS.map((kind) => ({ serviceType: 'imgGen', kind }))
]

const tag = `e2e-ad-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`
const results = []
let failed = 0
let stubs = null
let token = null
const state = { instances: [], keyId: null }
const modelNames = new Map()

function check(name, ok, detail = '') {
  const passed = !!ok
  results.push({ name, ok: passed })
  if (!passed) failed += 1
  const suffix = detail ? ` | ${String(detail).replace(/\s+/g, ' ').slice(0, 400)}` : ''
  console.log(`${passed ? 'PASS' : 'FAIL'} | ${name}${suffix}`)
  return passed
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const dataOf = (res) => res.json?.data

async function req(pathname, { method = 'GET', token: jwt, apiKey, body, headers: extra = {}, timeoutMs = 30000 } = {}) {
  const headers = { ...extra }
  if (jwt) headers['Jairouter_Token'] = jwt
  if (apiKey) headers['X-API-Key'] = apiKey
  let payload
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
    payload = JSON.stringify(body)
  }
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  try {
    const res = await fetch(`${BASE}${pathname}`, { method, headers, body: payload, signal: controller.signal })
    const text = await res.text()
    let json = null
    try {
      json = JSON.parse(text)
    } catch {
      /* 非 JSON 响应（SSE 或错误文本） */
    }
    return { status: res.status, text, json, contentType: res.headers.get('content-type') || '' }
  } finally {
    clearTimeout(timer)
  }
}

function modelOf(serviceType, kind) {
  return modelNames.get(`${serviceType}:${kind}`)
}

function instanceName(item) {
  return `${tag}-${item.serviceType}-${item.kind}${item.variant ? `-${item.variant}` : ''}`
}

function modelKeyOf(item) {
  return item.variant
    ? `${item.serviceType}:${item.kind}:${item.variant}`
    : `${item.serviceType}:${item.kind}`
}

/** 流式测试用的模型名：Gemini 流式走单独的 :streamGenerateContent 实例，其余与普通 chat 实例相同。 */
function streamModelOf(kind) {
  return kind === 'gemini' ? modelNames.get('chat:gemini:stream') : modelOf('chat', kind)
}

/** 按适配器真实协议选择实例级认证头：claude 用 x-api-key、gemini 用 x-goog-api-key，其余用 Bearer。 */
function headersFor(kind, stubToken) {
  if (kind === 'claude') return { 'x-api-key': stubToken }
  if (kind === 'gemini') return { 'x-goog-api-key': stubToken }
  return { Authorization: `Bearer ${stubToken}` }
}

/** 按适配器真实协议选择上游 path（具体上游端点由实例 path 决定）。 */
function pathFor(item, name) {
  const { serviceType, kind } = item
  if (kind === 'claude' && serviceType === 'chat') return '/v1/messages'
  if (kind === 'ollama') {
    if (serviceType === 'chat') return '/api/chat'
    if (serviceType === 'embedding') return '/api/embeddings'
  }
  if (kind === 'cohere' && serviceType === 'chat') return '/v2/chat'
  if (kind === 'gemini') {
    if (serviceType === 'chat') {
      const suffix = item.variant === 'stream' ? ':streamGenerateContent' : ':generateContent'
      return `/v1beta/models/${encodeURIComponent(name)}${suffix}`
    }
    if (serviceType === 'embedding') return `/v1beta/models/${encodeURIComponent(name)}:batchEmbedContents`
  }
  return SERVICE_TYPES[serviceType]
}

function upstreamPath(serviceType, kind, model, variant = null) {
  return pathFor({ serviceType, kind, variant }, model)
}

function stubHit(kind, pathname, marker) {
  return stubs.kinds[kind].requests.find(
    (entry) => entry.method === 'POST' && entry.path === pathname && JSON.stringify(entry.body).includes(marker)
  )
}

function containsImagePart(body) {
  const messages = Array.isArray(body?.messages) ? body.messages : []
  return messages.some(
    (message) =>
      Array.isArray(message?.content) &&
      message.content.some((part) => part?.type === 'image_url' || part?.type === 'image')
  )
}

async function createInstance(jwt, item, name) {
  const payload = {
    name,
    baseUrl: stubs.kinds[item.kind].url,
    path: pathFor(item, name),
    weight: 1,
    status: 'active',
    adapter: item.kind,
    headers: headersFor(item.kind, stubs.kinds[item.kind].token),
    tags: item.serviceType === 'chat' && VISION_KINDS.includes(item.kind) ? { 'capability.vision': 'true' } : {}
  }
  let last = null
  for (let attempt = 1; attempt <= 5; attempt++) {
    last = await req(`/api/config/instance/${item.serviceType}`, { method: 'POST', token: jwt, body: payload })
    if (last.status >= 200 && last.status < 300) return last
    if (last.status === 500 && /保存配置.*失败/.test(last.text)) {
      await sleep(400 * attempt)
      continue
    }
    break
  }
  return last
}

async function pollHealth(jwt) {
  const timeoutMs = Number(process.env.E2E_HEALTH_TIMEOUT_MS || 90000)
  const deadline = Date.now() + (Number.isFinite(timeoutMs) && timeoutMs > 0 ? timeoutMs : 90000)
  let summary = ''
  let allHealthy = false
  while (Date.now() < deadline) {
    const statuses = []
    allHealthy = true
    for (const serviceType of Object.keys(SERVICE_TYPES)) {
      const mine = state.instances.filter((item) => item.serviceType === serviceType)
      if (mine.length === 0) continue
      const res = await req(`/api/config/instance/${serviceType}`, { token: jwt })
      const list = Array.isArray(res.json?.data) ? res.json.data : []
      for (const inst of mine) {
        const found = list.find((entry) => String(entry.instanceId ?? entry.id) === String(inst.id))
        const hs = found ? found.healthStatus : res.status === 200 ? 'MISSING' : `HTTP_${res.status}`
        statuses.push(`${inst.serviceType}/${inst.kind}=${hs}`)
        if (String(hs).toUpperCase() !== 'HEALTHY') allHealthy = false
      }
    }
    summary = statuses.join(' ')
    if (allHealthy) return { allHealthy, summary }
    await sleep(2000)
  }
  return { allHealthy, summary }
}

async function cleanup() {
  const errors = []
  if (stubs && token) {
    for (const inst of [...state.instances].reverse()) {
      try {
        const res = await req(`/api/config/instance/${inst.serviceType}/${encodeURIComponent(inst.id)}`, {
          method: 'DELETE',
          token
        })
        if (![200, 204, 404].includes(res.status)) {
          errors.push(`删除实例 ${inst.serviceType}/${inst.kind} 失败: HTTP ${res.status}`)
        }
      } catch (error) {
        errors.push(`删除实例 ${inst.serviceType}/${inst.kind} 异常: ${error.message}`)
      }
    }
  }
  if (state.keyId && token) {
    try {
      const res = await req(`/api/auth/api-keys/${encodeURIComponent(state.keyId)}`, { method: 'DELETE', token })
      if (![200, 204, 404].includes(res.status)) errors.push(`删除 API Key 失败: HTTP ${res.status}`)
    } catch (error) {
      errors.push(`删除 API Key 异常: ${error.message}`)
    }
  }
  if (stubs) {
    await stubs.close().catch((error) => errors.push(`关闭桩服务异常: ${error.message}`))
  }
  if (errors.length > 0) {
    check('cleanup:ok', false, errors.join('; '))
  } else if (stubs) {
    check('cleanup:ok', true, `已清理 ${state.instances.length} 个实例与 ${state.keyId ? 1 : 0} 个临时 API Key，并关闭 ${MOCK_ADAPTER_KINDS.length} 个桩`)
  }
}

async function main() {
  // 0. 网关可达性（先于桩服务启动，避免把端口绑住却连不上网关）
  let reachable = false
  let healthDetail = ''
  try {
    const res = await fetch(`${BASE}/actuator/health`, { signal: AbortSignal.timeout(5000) })
    healthDetail = `status=${res.status}`
    reachable = true
  } catch (error) {
    healthDetail = error.message
  }
  if (!check('gateway:reachable', reachable, `${BASE}/actuator/health (${healthDetail})`)) {
    console.error('网关不可达。请先打包并启动：')
    console.error('  ./mvnw -Dmaven.test.skip=true -Dfrontend.build.skip=true package')
    console.error('  java -jar target/model-router-3.12.1.jar --spring.profiles.active=dev')
    return
  }

  // 1. 桩服务（临时端口，避免与独立运行的桩或已有进程冲突）
  stubs = await startMockUpstreams({
    host: '127.0.0.1',
    ports: Object.fromEntries(MOCK_ADAPTER_KINDS.map((kind) => [kind, 0]))
  })
  console.log(
    `桩服务（临时端口）：${MOCK_ADAPTER_KINDS.map((kind) => `${kind}=${stubs.kinds[kind].url}`).join(' ')}`
  )

  // 2. 登录与临时 API Key
  const login = await req('/api/auth/jwt/login', { method: 'POST', body: { username: USER, password: PASS } })
  token = dataOf(login)?.token
  check('auth:login', login.status === 200 && typeof token === 'string' && token.length > 0, `status=${login.status}`)
  if (!token) {
    check('auth:login-body', false, login.text.slice(0, 200))
    return
  }

  const keyRes = await req('/api/auth/api-keys', {
    method: 'POST',
    token,
    body: {
      description: `${tag}-key`,
      permissions: ['READ'],
      enabled: true,
      rateLimitPerMinute: 600
    }
  })
  const keyData = dataOf(keyRes)
  const apiKey = keyData?.keyValue
  state.keyId = keyData?.keyId ?? keyData?.id ?? null
  check('auth:create-api-key', (keyRes.status === 200 || keyRes.status === 201) && typeof apiKey === 'string', `status=${keyRes.status}`)
  if (!apiKey) {
    check('auth:create-api-key-body', false, keyRes.text.slice(0, 200))
    return
  }

  // 3. 全部内置适配器已注册（MOCK_ADAPTER_KINDS 共 13 个）
  const adaptersRes = await req('/api/config/adapter/list', { token })
  const adapters = Array.isArray(adaptersRes.json?.data) ? adaptersRes.json.data : []
  for (const kind of MOCK_ADAPTER_KINDS) {
    const found = adapters.find((adapter) => adapter?.name === kind)
    check(`adapter:registered:${kind}`, !!found, found ? `source=${found.source}` : `未出现在 /api/config/adapter/list（status=${adaptersRes.status}）`)
  }

  // 4. 创建实例（chat×13+gemini 流式×1、embedding×10、rerank×6、imgGen×5）
  for (const item of INSTANCE_PLAN) {
    const name = instanceName(item)
    const res = await createInstance(token, item, name)
    const data = dataOf(res)
    const id = data?.instanceId ?? data?.id
    const ok = (res.status === 200 || res.status === 201) && id !== undefined && id !== null
    const label = `${item.serviceType}:${item.kind}${item.variant ? `:${item.variant}` : ''}`
    check(`instance:create:${label}`, ok, `status=${res.status} id=${id ?? '-'}${ok ? '' : ` body=${res.text.slice(0, 200)}`}`)
    if (ok) {
      state.instances.push({ ...item, id, name })
      modelNames.set(modelKeyOf(item), name)
    }
  }

  // 5. 等待全部 HEALTHY（ServerChecker 周期性体检）
  const health = await pollHealth(token)
  check('instances:healthy', health.allHealthy, health.summary)

  // 6. chat 非流式 + 上游断言（请求确实打到对应桩且带着实例级认证头）
  for (const kind of CHAT_KINDS) {
    const model = modelOf('chat', kind)
    if (!model) {
      check(`e2e:chat:${kind}`, false, 'chat 实例未创建')
      continue
    }
    const cid = `${tag}-chat-${kind}`
    try {
      const res = await req('/v1/chat/completions', {
        method: 'POST',
        apiKey,
        body: { model, messages: [{ role: 'user', content: `ping ${cid}` }], max_tokens: 16 }
      })
      const content = res.json?.choices?.[0]?.message?.content ?? res.json?.message?.content
      check(
        `e2e:chat:${kind}`,
        res.status === 200 &&
          typeof content === 'string' &&
          content.includes(`from-stub-${kind}`) &&
          content.includes(cid),
        `status=${res.status} content=${String(content ?? '')} body=${res.text.slice(0, 160)}`
      )
    } catch (error) {
      check(`e2e:chat:${kind}`, false, `异常：${error.message}`)
    }
    const hit = stubHit(kind, upstreamPath('chat', kind, model), cid)
    const upstreamOk =
      !!hit &&
      hit.authOk === true &&
      (kind === 'gemini'
        ? Array.isArray(hit.body?.contents) && JSON.stringify(hit.body.contents).includes(cid)
        : hit.body?.model === model)
    check(
      `e2e:chat-upstream:${kind}`,
      upstreamOk,
      hit
        ? `model=${hit.body?.model ?? '-'} authOk=${hit.authOk} path=${hit.path}`
        : '桩未收到该请求'
    )
  }

  // 7. 流式（SSE）
  for (const kind of STREAM_KINDS) {
    const model = streamModelOf(kind)
    if (!model) {
      check(`e2e:stream:${kind}`, false, 'chat 实例未创建')
      continue
    }
    const cid = `${tag}-stream-${kind}`
    try {
      const res = await req('/v1/chat/completions', {
        method: 'POST',
        apiKey,
        headers: { Accept: 'text/event-stream' },
        timeoutMs: 60000,
        body: {
          model,
          messages: [{ role: 'user', content: `stream ${cid}` }],
          max_tokens: 16,
          stream: true,
          // OpenAI 语义：显式要求 usage 时网关才会在 [DONE] 之前补 usage 帧并统一重发 [DONE]
          //（Gemini / Cohere / Ollama 的原生流协议本身没有 [DONE] 终止帧）。
          stream_options: { include_usage: true }
        }
      })
      const ok =
        res.status === 200 &&
        res.contentType.includes('text/event-stream') &&
        res.text.includes('data:') &&
        res.text.includes(`from-stub-${kind}`) &&
        res.text.includes('[DONE]')
      check(`e2e:stream:${kind}`, ok, `status=${res.status} content-type=${res.contentType} len=${res.text.length} tail=${JSON.stringify(res.text.slice(-160))}`)
    } catch (error) {
      check(`e2e:stream:${kind}`, false, `异常：${error.message}`)
    }
    const hit = stubHit(kind, upstreamPath('chat', kind, model, kind === 'gemini' ? 'stream' : null), cid)
    const upstreamOk =
      !!hit &&
      (kind === 'gemini'
        ? Array.isArray(hit.body?.contents) && JSON.stringify(hit.body.contents).includes(cid)
        : hit.body?.stream === true)
    check(
      `e2e:stream-upstream:${kind}`,
      upstreamOk,
      hit ? `stream=${hit.body?.stream ?? '-'} path=${hit.path}` : '桩未收到该请求'
    )
  }

  // 8. vision（image_url 部件穿透到上游）
  const imageDataUrl = `data:image/png;base64,${ONE_PIXEL_PNG_B64}`
  for (const kind of VISION_KINDS) {
    const model = modelOf('chat', kind)
    if (!model) {
      check(`e2e:vision:${kind}`, false, 'chat 实例未创建')
      continue
    }
    const cid = `${tag}-vision-${kind}`
    try {
      const res = await req('/v1/chat/completions', {
        method: 'POST',
        apiKey,
        body: {
          model,
          messages: [
            {
              role: 'user',
              content: [
                { type: 'text', text: `see ${cid}` },
                { type: 'image_url', image_url: { url: imageDataUrl } }
              ]
            }
          ],
          max_tokens: 16
        }
      })
      const content = res.json?.choices?.[0]?.message?.content
      check(
        `e2e:vision:${kind}`,
        res.status === 200 &&
          typeof content === 'string' &&
          content.includes('images=1') &&
          content.includes(cid),
        `status=${res.status} content=${String(content ?? '')} body=${res.text.slice(0, 160)}`
      )
    } catch (error) {
      check(`e2e:vision:${kind}`, false, `异常：${error.message}`)
    }
    const hit = stubHit(kind, upstreamPath('chat', kind, model), cid)
    const hasImage = !!hit && containsImagePart(hit.body)
    check(`e2e:vision-upstream:${kind}`, hasImage, hit ? (hasImage ? 'body.messages 含图片部件' : 'body.messages 缺少图片部件') : '桩未收到该请求')
  }

  // 9. embedding
  for (const kind of EMBEDDING_KINDS) {
    const model = modelOf('embedding', kind)
    if (!model) {
      check(`e2e:embedding:${kind}`, false, 'embedding 实例未创建')
      continue
    }
    const cid = `${tag}-embed-${kind}`
    try {
      const res = await req('/v1/embeddings', { method: 'POST', apiKey, body: { model, input: `embed ${cid}` } })
      const embedding = kind === 'gemini' ? res.json?.embeddings?.[0]?.values : res.json?.data?.[0]?.embedding
      const shapeOk = kind === 'gemini' ? Array.isArray(res.json?.embeddings) : res.json?.object === 'list'
      check(
        `e2e:embedding:${kind}`,
        res.status === 200 &&
          shapeOk &&
          Array.isArray(embedding) &&
          embedding.length === 8 &&
          embedding.every((value) => typeof value === 'number'),
        `status=${res.status} object=${res.json?.object} dims=${Array.isArray(embedding) ? embedding.length : '-'} body=${res.text.slice(0, 160)}`
      )
    } catch (error) {
      check(`e2e:embedding:${kind}`, false, `异常：${error.message}`)
    }
    const hit = stubHit(kind, upstreamPath('embedding', kind, model), cid)
    check(`e2e:embedding-upstream:${kind}`, !!hit && hit.authOk === true, hit ? `authOk=${hit.authOk}` : '桩未收到该请求')
  }

  // 10. rerank
  for (const kind of RERANK_KINDS) {
    const model = modelOf('rerank', kind)
    if (!model) {
      check(`e2e:rerank:${kind}`, false, 'rerank 实例未创建')
      continue
    }
    const cid = `${tag}-rerank-${kind}`
    try {
      const res = await req('/v1/rerank', {
        method: 'POST',
        apiKey,
        body: { model, query: `rank ${cid}`, documents: ['alpha', 'beta'] }
      })
      const results = res.json?.results
      check(
        `e2e:rerank:${kind}`,
        res.status === 200 &&
          Array.isArray(results) &&
          results.length === 2 &&
          typeof results[0]?.relevance_score === 'number',
        `status=${res.status} results=${Array.isArray(results) ? results.length : '-'} body=${res.text.slice(0, 160)}`
      )
    } catch (error) {
      check(`e2e:rerank:${kind}`, false, `异常：${error.message}`)
    }
    const hit = stubHit(kind, '/v1/rerank', cid)
    check(
      `e2e:rerank-upstream:${kind}`,
      !!hit && Array.isArray(hit.body?.documents) && hit.body.documents.length === 2 && hit.body?.query?.includes(cid),
      hit ? `documents=${Array.isArray(hit.body?.documents) ? hit.body.documents.length : '-'}` : '桩未收到该请求'
    )
  }

  // 11. 图像生成
  for (const kind of IMAGE_KINDS) {
    const model = modelOf('imgGen', kind)
    if (!model) {
      check(`e2e:imageGenerate:${kind}`, false, 'imgGen 实例未创建')
      continue
    }
    const cid = `${tag}-image-${kind}`
    try {
      const res = await req('/v1/images/generations', {
        method: 'POST',
        apiKey,
        timeoutMs: 60000,
        body: { model, prompt: `draw ${cid}`, n: 1, size: '256x256' }
      })
      const b64 = res.json?.data?.[0]?.b64_json
      check(
        `e2e:imageGenerate:${kind}`,
        res.status === 200 && typeof b64 === 'string' && b64.length > 0,
        `status=${res.status} body=${res.text.slice(0, 160)}`
      )
    } catch (error) {
      check(`e2e:imageGenerate:${kind}`, false, `异常：${error.message}`)
    }
    const hit = stubHit(kind, '/v1/images/generations', cid)
    check(`e2e:imageGenerate-upstream:${kind}`, !!hit && hit.authOk === true, hit ? `authOk=${hit.authOk}` : '桩未收到该请求')
  }
}

async function run() {
  let failure = null
  try {
    await main()
  } catch (error) {
    failure = error
    check('script:unexpected-error', false, error?.stack || error?.message || String(error))
  } finally {
    try {
      await cleanup()
    } catch (error) {
      check('cleanup:unexpected-error', false, error?.stack || error?.message || String(error))
    }
  }
  const total = results.length
  const passed = total - failed
  console.log(`\n汇总：${passed}/${total} 通过，${failed} 失败${failure ? '（脚本异常中断）' : ''}`)
  if (failed > 0) process.exitCode = 1
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)
if (isMain) {
  await run()
}
