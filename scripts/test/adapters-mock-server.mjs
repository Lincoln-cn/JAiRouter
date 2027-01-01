/**
 * 网关内置适配器的本地测试桩（13 种 kind，覆盖协议层面各异的全部内置适配器）。
 *
 * 按各上游真实协议的端点与响应形状建模（调研结论见 docs/zh/reference/adapter-updates.md）：
 *  - 13 种 kind：normal / claude / gemini / cohere / gpustack / ollama / vllm / xinference /
 *              localai / nvidia / lmstudio / llamacpp / strata，默认端口见 MOCK_ADAPTER_DEFAULT_PORTS。
 *  - OpenAI 兼容（normal / vllm / gpustack / localai / xinference / nvidia / lmstudio / llamacpp / strata）：
 *              GET /v1/models、POST /v1/chat/completions（含 SSE）、/v1/embeddings、/v1/rerank、
 *              /v1/reranking、/v1/images/generations（按各 kind 能力表开放）
 *  - Anthropic 协议（claude / strata）：POST /v1/messages、/v1/messages/count_tokens
 *  - Ollama 原生（ollama）：POST /api/chat（NDJSON 流式）、/api/embeddings
 *  - Gemini 原生（gemini）：POST /v1beta/models/<name>:generateContent、:streamGenerateContent、
 *              :batchEmbedContents（按实例 path 结尾判定）
 *  - Cohere v2（cohere）：POST /v2/chat（SSE 流式事件 message-start/content-delta/message-end）
 *
 * 认证：默认要求 `Authorization: Bearer <token>`（默认 `stub-token-<kind>`）；claude 校验
 * `x-api-key`、gemini 校验 `x-goog-api-key`（网关对这两家不发送 Authorization）。不匹配返回 401。
 *
 * 控制面（不记录请求、不要求鉴权）：
 *  - GET  /__stub/requests  查看已记录的上游请求（供 e2e 断言网关实际发出的内容）
 *  - POST /__stub/reset     清空请求记录
 *
 * 独立运行：node scripts/test/adapters-mock-server.mjs [--host 127.0.0.1] [--port-<kind> <port>] ...
 * 在 e2e 内：import { startMockUpstreams } from './adapters-mock-server.mjs'
 */
import http from 'node:http'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

/** 十三家桩的标识（与网关内置适配器名一致）。 */
export const MOCK_ADAPTER_KINDS = [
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

/** 独立运行时的默认端口（nvidia 9101、lmstudio 9102、llamacpp 9103、strata 9104、其余 9105 起）。 */
export const MOCK_ADAPTER_DEFAULT_PORTS = {
  normal: 9105,
  claude: 9111,
  gemini: 9112,
  cohere: 9113,
  gpustack: 9107,
  ollama: 9110,
  vllm: 9106,
  xinference: 9109,
  localai: 9108,
  nvidia: 9101,
  lmstudio: 9102,
  llamacpp: 9103,
  strata: 9104
}

/** OpenAI 兼容请求/响应形状的 kind（走 /v1/chat/completions 等 OpenAI 端点）。 */
const OPENAI_COMPAT_KINDS = new Set([
  'normal',
  'vllm',
  'gpustack',
  'localai',
  'xinference',
  'nvidia',
  'lmstudio',
  'llamacpp',
  'strata'
])

/** 提供 Anthropic /v1/messages 端点的 kind。 */
const ANTHROPIC_PATH_KINDS = new Set(['claude', 'strata'])

/**
 * 建议的适配器能力集合（与网关内置适配器的 AdapterCapabilities 对齐）。
 * 端点是否 404 由这张表决定：列举的端点真实上游有、这里也实现；未列举的一律 404。
 */
export const MOCK_ADAPTER_CAPABILITIES = {
  normal: ['chat', 'embedding', 'rerank', 'image'],
  claude: ['chat'],
  gemini: ['chat', 'embedding'],
  cohere: ['chat'],
  gpustack: ['chat', 'embedding', 'rerank', 'image'],
  ollama: ['chat', 'embedding'],
  vllm: ['chat', 'embedding', 'rerank'],
  xinference: ['chat', 'embedding', 'rerank'],
  localai: ['chat', 'embedding', 'rerank', 'image'],
  nvidia: ['chat', 'embedding', 'image'],
  lmstudio: ['chat', 'embedding'],
  llamacpp: ['chat', 'embedding', 'rerank'],
  strata: ['chat', 'image']
}

/** 合法的 1x1 透明 PNG（base64），用于 images/generations 的 b64_json 与 vision 输入。 */
export const ONE_PIXEL_PNG_B64 =
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII='

const DEFAULT_TOKENS = Object.fromEntries(
  MOCK_ADAPTER_KINDS.map((kind) => [kind, `stub-token-${kind}`])
)

const MAX_RECORDED_REQUESTS = 500

/** 由文本确定性生成 8 维向量（同一输入始终同一输出）。 */
function embedVector(text, dims = 8) {
  const source = String(text ?? '')
  let seed = 0x9e3779b9
  for (let i = 0; i < source.length; i++) {
    seed = (seed * 31 + source.charCodeAt(i)) >>> 0
  }
  const vector = []
  for (let i = 0; i < dims; i++) {
    seed = (seed * 1103515245 + 12345) >>> 0
    vector.push(Number(((seed % 10000) / 10000).toFixed(4)))
  }
  return vector
}

function sendJson(res, status, payload) {
  if (!res.headersSent) {
    res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' })
  }
  res.end(JSON.stringify(payload))
}

function sendError(res, status, message, type = 'invalid_request_error', code = null) {
  sendJson(res, status, { error: { message, type, code } })
}

function summarizeMessages(messages) {
  let lastText = ''
  let images = 0
  for (const message of messages) {
    if (!message || typeof message !== 'object') continue
    if (Array.isArray(message.content)) {
      for (const part of message.content) {
        if (!part || typeof part !== 'object') continue
        if (part.type === 'text' && typeof part.text === 'string') lastText = part.text
        // OpenAI content part（image_url）与 Anthropic 原生 image block 都计入图片。
        if (part.type === 'image_url' || part.type === 'image') images += 1
      }
    } else if (typeof message.content === 'string' && message.role === 'user') {
      lastText = message.content
    }
  }
  return { lastText, images }
}

function tokenCount(text) {
  return Math.max(1, Math.ceil(String(text ?? '').length / 4))
}

function buildReply(kind, lastText, images) {
  return `from-stub-${kind}: echo=${String(lastText ?? '').slice(0, 80)} [images=${images}]`
}

function handleChat(kind, seq, body, res) {
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  if (!Array.isArray(body.messages)) {
    return sendError(res, 400, "'messages' must be an array")
  }
  const { lastText, images } = summarizeMessages(body.messages)
  const reply = buildReply(kind, lastText, images)
  const promptTokens = body.messages.length * 8 + 8
  const completionTokens = tokenCount(reply)
  const usage = {
    prompt_tokens: promptTokens,
    completion_tokens: completionTokens,
    total_tokens: promptTokens + completionTokens
  }
  const id = `chatcmpl-stub-${kind}-${seq}`
  const created = Math.floor(Date.now() / 1000)

  if (body.stream === true) {
    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-cache',
      Connection: 'keep-alive'
    })
    const base = { id, object: 'chat.completion.chunk', created, model: body.model }
    const frames = [
      { ...base, choices: [{ index: 0, delta: { role: 'assistant' }, finish_reason: null }] },
      { ...base, choices: [{ index: 0, delta: { content: reply }, finish_reason: null }] },
      { ...base, choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] }
    ]
    for (const frame of frames) {
      res.write(`data: ${JSON.stringify(frame)}\n\n`)
    }
    if (body.stream_options && body.stream_options.include_usage === true) {
      res.write(`data: ${JSON.stringify({ ...base, choices: [], usage })}\n\n`)
    }
    res.write('data: [DONE]\n\n')
    res.end()
    return
  }

  sendJson(res, 200, {
    id,
    object: 'chat.completion',
    created,
    model: body.model,
    choices: [
      { index: 0, message: { role: 'assistant', content: reply }, finish_reason: 'stop' }
    ],
    usage
  })
}

function handleEmbeddings(body, res) {
  if (body.input === undefined || body.input === null) {
    return sendError(res, 400, "'input' is required")
  }
  const inputs = Array.isArray(body.input) ? body.input : [body.input]
  if (inputs.some((item) => typeof item !== 'string')) {
    return sendError(res, 400, "'input' must be a string or an array of strings")
  }
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  const data = inputs.map((text, index) => ({
    object: 'embedding',
    index,
    embedding: embedVector(text)
  }))
  const promptTokens = inputs.reduce((sum, text) => sum + tokenCount(text), 0)
  sendJson(res, 200, {
    object: 'list',
    data,
    model: body.model,
    usage: { prompt_tokens: promptTokens, total_tokens: promptTokens }
  })
}

function handleRerank(kind, body, res) {
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  if (typeof body.query !== 'string') {
    return sendError(res, 400, "'query' is required")
  }
  if (!Array.isArray(body.documents)) {
    return sendError(res, 400, "'documents' must be an array")
  }
  const documents = body.documents
  const topN = Number.isInteger(body.top_n) && body.top_n > 0 ? Math.min(body.top_n, documents.length) : documents.length
  const results = documents.slice(0, topN).map((document, index) => ({
    index,
    relevance_score: Number((0.99 - index * 0.01).toFixed(2)),
    ...(body.return_documents === false ? {} : { document })
  }))
  const totalTokens = tokenCount(body.query) + documents.length * 8
  sendJson(res, 200, {
    id: `rerank-stub-${kind}-${Date.now()}`,
    model: body.model,
    results,
    usage: { prompt_tokens: totalTokens, total_tokens: totalTokens }
  })
}

function handleImages(body, res) {
  if (typeof body.prompt !== 'string' || !body.prompt.trim()) {
    return sendError(res, 400, "'prompt' is required")
  }
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  const count = Number.isInteger(body.n) && body.n > 0 ? Math.min(body.n, 4) : 1
  const data = Array.from({ length: count }, () => ({
    b64_json: ONE_PIXEL_PNG_B64,
    revised_prompt: body.prompt
  }))
  sendJson(res, 200, { created: Math.floor(Date.now() / 1000), data })
}

function summarizeGeminiContents(contents) {
  let lastText = ''
  let images = 0
  if (Array.isArray(contents)) {
    for (const item of contents) {
      const parts = item && Array.isArray(item.parts) ? item.parts : []
      for (const part of parts) {
        if (!part || typeof part !== 'object') continue
        if (typeof part.text === 'string') lastText = part.text
        if (part.inlineData || part.inline_data) images += 1
      }
    }
  }
  return { lastText, images }
}

/** Ollama 原生 /api/chat：非流式返回 message 对象；流式为 application/x-ndjson 每行一个 JSON。 */
function handleOllamaChat(kind, seq, body, res) {
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  if (!Array.isArray(body.messages)) {
    return sendError(res, 400, "'messages' must be an array")
  }
  const { lastText, images } = summarizeMessages(body.messages)
  const reply = buildReply(kind, lastText, images)
  const promptTokens = body.messages.length * 8 + 8
  const completionTokens = tokenCount(reply)
  const createdAt = new Date().toISOString()

  if (body.stream === true) {
    res.writeHead(200, {
      'Content-Type': 'application/x-ndjson; charset=utf-8',
      'Cache-Control': 'no-cache'
    })
    res.write(
      `${JSON.stringify({ model: body.model, created_at: createdAt, message: { role: 'assistant', content: reply }, done: false })}\n`
    )
    res.write(
      `${JSON.stringify({
        model: body.model,
        created_at: createdAt,
        message: { role: 'assistant', content: '' },
        done: true,
        done_reason: 'stop',
        prompt_eval_count: promptTokens,
        eval_count: completionTokens
      })}\n`
    )
    res.end()
    return
  }

  sendJson(res, 200, {
    model: body.model,
    created_at: createdAt,
    message: { role: 'assistant', content: reply },
    done: true,
    done_reason: 'stop',
    prompt_eval_count: promptTokens,
    eval_count: completionTokens
  })
}

/** Ollama 原生 /api/embeddings（旧形状：请求字段 prompt，响应字段 embedding）。 */
function handleOllamaEmbeddings(body, res) {
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  let text
  if (typeof body.prompt === 'string') text = body.prompt
  else if (typeof body.input === 'string') text = body.input
  else if (Array.isArray(body.input)) text = body.input[0]
  if (typeof text !== 'string') {
    return sendError(res, 400, "'prompt' (or 'input') is required")
  }
  sendJson(res, 200, { model: body.model, embedding: embedVector(text) })
}

/** Cohere v2 /v2/chat：非流式返回 message.content 数组；流式为 SSE 的 message-start/content-delta/message-end。 */
function handleCohereChat(kind, seq, body, res) {
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  if (!Array.isArray(body.messages)) {
    return sendError(res, 400, "'messages' must be an array")
  }
  const { lastText, images } = summarizeMessages(body.messages)
  const reply = buildReply(kind, lastText, images)
  const inputTokens = body.messages.length * 8 + 8
  const outputTokens = tokenCount(reply)
  const usage = {
    billed_units: { input_tokens: inputTokens, output_tokens: outputTokens },
    tokens: { input_tokens: inputTokens, output_tokens: outputTokens }
  }
  const id = `cohere-stub-${kind}-${seq}`

  if (body.stream === true) {
    res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-cache' })
    const write = (payload) => res.write(`data: ${JSON.stringify(payload)}\n\n`)
    write({ type: 'message-start', id })
    write({ type: 'content-delta', index: 0, delta: { message: { content: { text: reply } } } })
    write({ type: 'message-end', delta: { finish_reason: 'COMPLETE', usage } })
    res.end()
    return
  }

  sendJson(res, 200, {
    id,
    model: body.model,
    message: { role: 'assistant', content: [{ type: 'text', text: reply }] },
    finish_reason: 'COMPLETE',
    usage
  })
}

/** Gemini 原生 generateContent（非流式）。 */
function handleGeminiChat(kind, body, res) {
  if (!Array.isArray(body.contents)) {
    return sendError(res, 400, "'contents' must be an array")
  }
  const { lastText, images } = summarizeGeminiContents(body.contents)
  const reply = buildReply(kind, lastText, images)
  const promptTokens = body.contents.length * 8 + 8
  const completionTokens = tokenCount(reply)
  sendJson(res, 200, {
    candidates: [{ content: { role: 'model', parts: [{ text: reply }] }, finishReason: 'STOP', index: 0 }],
    usageMetadata: {
      promptTokenCount: promptTokens,
      candidatesTokenCount: completionTokens,
      totalTokenCount: promptTokens + completionTokens
    },
    modelVersion: 'gemini-stub'
  })
}

/** Gemini 原生 streamGenerateContent（SSE，data 载荷为 JSON；模型名在实例 path 中）。 */
function handleGeminiChatStream(kind, body, res) {
  if (!Array.isArray(body.contents)) {
    return sendError(res, 400, "'contents' must be an array")
  }
  const { lastText, images } = summarizeGeminiContents(body.contents)
  const reply = buildReply(kind, lastText, images)
  const promptTokens = body.contents.length * 8 + 8
  const completionTokens = tokenCount(reply)
  const usageMetadata = {
    promptTokenCount: promptTokens,
    candidatesTokenCount: completionTokens,
    totalTokenCount: promptTokens + completionTokens
  }
  res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-cache' })
  const base = { modelVersion: 'gemini-stub', usageMetadata }
  res.write(
    `data: ${JSON.stringify({
      ...base,
      candidates: [{ content: { role: 'model', parts: [{ text: reply }] }, index: 0 }]
    })}\n\n`
  )
  res.write(
    `data: ${JSON.stringify({
      ...base,
      candidates: [{ content: { role: 'model', parts: [] }, finishReason: 'STOP', index: 0 }]
    })}\n\n`
  )
  res.end()
}

/** Gemini 原生 batchEmbedContents（请求 requests[].content.parts[].text；响应 embeddings[].values）。 */
function handleGeminiEmbeddings(body, res) {
  if (!Array.isArray(body.requests) || body.requests.length === 0) {
    return sendError(res, 400, "'requests' must be a non-empty array")
  }
  const embeddings = body.requests.map((request) => {
    const parts = request && request.content && Array.isArray(request.content.parts) ? request.content.parts : []
    const text = parts.map((part) => (part && typeof part.text === 'string' ? part.text : '')).join('')
    return { values: embedVector(text) }
  })
  sendJson(res, 200, { embeddings })
}

function handleAnthropicMessages(kind, seq, body, res) {
  if (typeof body.model !== 'string' || !body.model.trim()) {
    return sendError(res, 400, "'model' is required")
  }
  if (!Array.isArray(body.messages)) {
    return sendError(res, 400, "'messages' must be an array")
  }
  const { lastText, images } = summarizeMessages(body.messages)
  const reply = buildReply(kind, lastText, images)
  const id = `msg_stub_${kind}_${seq}`
  const outputTokens = tokenCount(reply)
  const message = {
    id,
    type: 'message',
    role: 'assistant',
    model: body.model,
    content: [{ type: 'text', text: reply }],
    stop_reason: 'end_turn',
    stop_sequence: null,
    usage: { input_tokens: 8, output_tokens: outputTokens }
  }
  if (body.stream === true) {
    res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-cache' })
    const write = (event, payload) => res.write(`event: ${event}\ndata: ${JSON.stringify(payload)}\n\n`)
    write('message_start', {
      type: 'message_start',
      message: { ...message, content: [], stop_reason: null, usage: { input_tokens: 8, output_tokens: 1 } }
    })
    write('content_block_start', { type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } })
    write('content_block_delta', { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: reply } })
    write('content_block_stop', { type: 'content_block_stop', index: 0 })
    write('message_delta', {
      type: 'message_delta',
      delta: { stop_reason: 'end_turn', stop_sequence: null },
      usage: { output_tokens: outputTokens }
    })
    write('message_stop', { type: 'message_stop' })
    res.end()
    return
  }
  sendJson(res, 200, message)
}

function handleCountTokens(body, res) {
  const inputTokens = tokenCount(JSON.stringify(body.messages ?? ''))
  sendJson(res, 200, { input_tokens: inputTokens })
}

function createStub(kind, token) {
  const requests = []
  let seq = 0

  const isAllowed = (method, pathname) => {
    if (method === 'GET' || method === 'HEAD') return true
    const capabilities = MOCK_ADAPTER_CAPABILITIES[kind]
    if (OPENAI_COMPAT_KINDS.has(kind)) {
      if (pathname === '/v1/chat/completions') return capabilities.includes('chat')
      if (pathname === '/v1/embeddings') return capabilities.includes('embedding')
      if (pathname === '/v1/rerank' || pathname === '/v1/reranking') return capabilities.includes('rerank')
      if (pathname === '/v1/images/generations') return capabilities.includes('image')
    }
    if (ANTHROPIC_PATH_KINDS.has(kind)) {
      if (pathname === '/v1/messages') return capabilities.includes('chat')
      if (pathname === '/v1/messages/count_tokens') return true
    }
    if (kind === 'ollama') {
      if (pathname === '/api/chat') return capabilities.includes('chat')
      if (pathname === '/api/embeddings') return capabilities.includes('embedding')
    }
    if (kind === 'gemini') {
      if (pathname.endsWith(':generateContent') || pathname.endsWith(':streamGenerateContent')) {
        return capabilities.includes('chat')
      }
      if (pathname.endsWith(':batchEmbedContents')) return capabilities.includes('embedding')
    }
    if (kind === 'cohere' && pathname === '/v2/chat') return capabilities.includes('chat')
    return false
  }

  const server = http.createServer((req, res) => {
    const rawUrl = String(req.url || '/')
    const pathname = rawUrl.split('?')[0]
    const method = req.method || 'GET'

    // 控制面：不要求鉴权、不记录。
    if (pathname === '/__stub/requests' && method === 'GET') {
      return sendJson(res, 200, { kind, count: requests.length, requests })
    }
    if (pathname === '/__stub/reset' && method === 'POST') {
      requests.length = 0
      return sendJson(res, 200, { kind, reset: true })
    }

    const chunks = []
    req.on('data', (chunk) => chunks.push(chunk))
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8')
      let body = raw.length > 0 ? raw : ''
      let parsed = null
      if (raw.length > 0) {
        try {
          parsed = JSON.parse(raw)
          if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) body = parsed
        } catch {
          parsed = null
        }
      } else if (method !== 'GET' && method !== 'HEAD') {
        parsed = {}
        body = {}
      }

      const authorization = String(req.headers.authorization || '')
      const apiKey = String(req.headers['x-api-key'] || '')
      const googApiKey = String(req.headers['x-goog-api-key'] || '')
      // 网关对 claude/gemini 使用各自的原生鉴权头（实例 headers 注入），其余走 Bearer。
      const authHeader = kind === 'claude' ? 'x-api-key' : kind === 'gemini' ? 'x-goog-api-key' : 'authorization'
      const authOk =
        kind === 'claude'
          ? apiKey === token
          : kind === 'gemini'
            ? googApiKey === token
            : authorization === `Bearer ${token}`
      const seqNo = ++seq
      requests.push({
        seq: seqNo,
        kind,
        method,
        path: pathname,
        authorization: authorization || null,
        apiKey: apiKey || null,
        googApiKey: googApiKey || null,
        authHeader,
        authOk,
        body: parsed ?? body,
        contentType: String(req.headers['content-type'] || ''),
        receivedAt: Date.now()
      })
      while (requests.length > MAX_RECORDED_REQUESTS) requests.shift()

      if (method === 'GET' || method === 'HEAD') {
        if (pathname.endsWith('/models')) {
          return sendJson(res, 200, {
            object: 'list',
            data: [
              { id: `${kind}-stub-chat`, object: 'model', created: 0, owned_by: kind }
            ]
          })
        }
        return sendJson(res, 200, { status: 'ok', stub: kind })
      }

      if (method !== 'POST') {
        return sendError(res, 405, `Method ${method} not supported by stub ${kind}`)
      }
      if (!isAllowed(method, pathname)) {
        return sendError(res, 404, `Unsupported endpoint for stub ${kind}: ${method} ${pathname}`, 'invalid_request_error', 'not_found')
      }
      if (!authOk) {
        return sendError(res, 401, `Incorrect API key provided for stub ${kind}`, 'invalid_request_error', 'invalid_api_key')
      }
      if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
        return sendError(res, 400, 'Request body must be a JSON object')
      }

      if (pathname === '/v1/chat/completions') return handleChat(kind, seqNo, parsed, res)
      if (pathname === '/v1/embeddings') return handleEmbeddings(parsed, res)
      if (pathname === '/v1/rerank' || pathname === '/v1/reranking') return handleRerank(kind, parsed, res)
      if (pathname === '/v1/images/generations') return handleImages(parsed, res)
      if (pathname === '/v1/messages') return handleAnthropicMessages(kind, seqNo, parsed, res)
      if (pathname === '/v1/messages/count_tokens') return handleCountTokens(parsed, res)
      if (kind === 'ollama' && pathname === '/api/chat') return handleOllamaChat(kind, seqNo, parsed, res)
      if (kind === 'ollama' && pathname === '/api/embeddings') return handleOllamaEmbeddings(parsed, res)
      if (kind === 'cohere' && pathname === '/v2/chat') return handleCohereChat(kind, seqNo, parsed, res)
      if (kind === 'gemini' && pathname.endsWith(':generateContent')) return handleGeminiChat(kind, parsed, res)
      if (kind === 'gemini' && pathname.endsWith(':streamGenerateContent')) {
        return handleGeminiChatStream(kind, parsed, res)
      }
      if (kind === 'gemini' && pathname.endsWith(':batchEmbedContents')) {
        return handleGeminiEmbeddings(parsed, res)
      }
      return sendError(res, 404, `Unsupported endpoint for stub ${kind}: ${method} ${pathname}`, 'invalid_request_error', 'not_found')
    })
  })

  return {
    server,
    requests,
    clear: () => {
      requests.length = 0
    }
  }
}

/**
 * 启动十三家桩服务（MOCK_ADAPTER_KINDS）。
 *
 * @param {object} [options]
 * @param {string} [options.host='127.0.0.1']
 * @param {Record<string, number>} [options.ports] 各 kind 端口；传 0 表示由系统分配临时端口
 * @param {Record<string, string>} [options.tokens] 各 kind 期望的认证 token
 * @returns {Promise<{kinds: Record<string, object>, ports: Record<string, number>, capabilities: object, close: () => Promise<void>}>}
 */
export async function startMockUpstreams(options = {}) {
  const host = options.host || '127.0.0.1'
  const portOverrides = options.ports || {}
  const tokenOverrides = options.tokens || {}
  const kinds = {}

  for (const kind of MOCK_ADAPTER_KINDS) {
    const token = tokenOverrides[kind] || DEFAULT_TOKENS[kind]
    const stub = createStub(kind, token)
    const requestedPort = portOverrides[kind] !== undefined ? portOverrides[kind] : MOCK_ADAPTER_DEFAULT_PORTS[kind]
    await new Promise((resolve, reject) => {
      const onError = (error) => reject(new Error(`无法启动 ${kind} 桩（${host}:${requestedPort}）：${error.message}`))
      stub.server.once('error', onError)
      stub.server.listen(requestedPort, host, () => {
        stub.server.removeListener('error', onError)
        resolve()
      })
    })
    const address = stub.server.address()
    const port = address && typeof address === 'object' ? address.port : requestedPort
    kinds[kind] = {
      kind,
      token,
      host,
      port,
      url: `http://${host}:${port}`,
      requests: stub.requests,
      reset: stub.clear,
      server: stub.server,
      close: () =>
        new Promise((resolve, reject) => {
          if (!stub.server.listening) return resolve()
          stub.server.close((error) => (error ? reject(error) : resolve()))
        })
    }
  }

  return {
    kinds,
    host,
    ports: Object.fromEntries(MOCK_ADAPTER_KINDS.map((kind) => [kind, kinds[kind].port])),
    capabilities: MOCK_ADAPTER_CAPABILITIES,
    async close() {
      await Promise.all(MOCK_ADAPTER_KINDS.map((kind) => kinds[kind].close().catch(() => {})))
    }
  }
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)
if (isMain) {
  let host = '127.0.0.1'
  const ports = { ...MOCK_ADAPTER_DEFAULT_PORTS }
  const tokens = { ...DEFAULT_TOKENS }
  const args = process.argv.slice(2)
  const kindsPattern = MOCK_ADAPTER_KINDS.join('|')
  const portPattern = new RegExp(`^--port-(${kindsPattern})$`)
  const tokenPattern = new RegExp(`^--token-(${kindsPattern})$`)
  const portList = MOCK_ADAPTER_KINDS.map((kind) => `[--port-${kind} ${MOCK_ADAPTER_DEFAULT_PORTS[kind]}]`).join(' ')
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]
    if (arg === '--help' || arg === '-h') {
      console.log(`用法：node scripts/test/adapters-mock-server.mjs [--host 127.0.0.1] ${portList} [--token-<kind> <token>] ...`)
      console.log('默认校验 Authorization: Bearer <token>；claude 校验 x-api-key、gemini 校验 x-goog-api-key。控制面 GET /__stub/requests、POST /__stub/reset。')
      process.exit(0)
    }
    const portMatch = portPattern.exec(arg)
    if (portMatch) {
      ports[portMatch[1]] = Number(args[++i])
      continue
    }
    const tokenMatch = tokenPattern.exec(arg)
    if (tokenMatch) {
      tokens[tokenMatch[1]] = args[++i]
      continue
    }
    if (arg === '--host') {
      host = args[++i]
    }
  }
  const stubs = await startMockUpstreams({ host, ports, tokens })
  for (const kind of MOCK_ADAPTER_KINDS) {
    const item = stubs.kinds[kind]
    console.log(`[stub:${kind}] ${item.url} capabilities=${MOCK_ADAPTER_CAPABILITIES[kind].join(',')} token=${item.token}`)
  }
  console.log('控制面：GET /__stub/requests 查看已记录请求；POST /__stub/reset 清空。Ctrl+C 停止。')
  const shutdown = async () => {
    await stubs.close()
    process.exit(0)
  }
  process.on('SIGINT', shutdown)
  process.on('SIGTERM', shutdown)
}
