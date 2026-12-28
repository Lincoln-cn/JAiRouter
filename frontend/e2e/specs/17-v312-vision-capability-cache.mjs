/**
 * v3.12 定向 E2E：vision 能力路由、传输门槛、503 脱敏与语义缓存旁路（#2098）
 *
 * 运行在开启 `jairouter.response-cache.enabled` 与
 * `jairouter.semantic-cache.enabled` 的真实 dev 后端上，配合本地假上游：
 *  - capability.vision 声明 + 适配器传输能力双重门槛，unknown-policy ALLOW / DENY 两套对照与 TOOLS+VISION AND；
 *  - 假上游收到原始图片 wire（多图与图文交错保序），不支持的实例零请求；
 *  - 无候选 503 不泄漏图片 base64/URL query，后端运行日志同样不出现原文；
 *  - 含图请求绕过语义缓存读与写，精确缓存同图/异图/无图相互隔离。
 */
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import { BASE, api, apiThrottled, createAuthedContext, uniq } from '../harness.mjs'

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

const TOOLS = [
  {
    type: 'function',
    function: {
      name: 'weather',
      description: 'get weather',
      parameters: { type: 'object', properties: { city: { type: 'string' } } }
    }
  }
]

// 合法 1x1 PNG，尾部附带少量自定义字节用于区分 A/B；网关只校验 base64 与 PNG 魔数，不解码渲染。
const PNG_SEED_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII='
const withTail = (tail) =>
  Buffer.concat([Buffer.from(PNG_SEED_B64, 'base64'), Buffer.from(tail)]).toString('base64')
const PNG_A_B64 = withTail('v312-e2e-image-A')
const PNG_B_B64 = withTail('v312-e2e-image-B')
const IMAGE_A = `data:image/png;base64,${PNG_A_B64}`
const IMAGE_B = `data:image/png;base64,${PNG_B_B64}`
const PNG_PREFIX = IMAGE_A.slice(0, 64)
const UNKNOWN_POLICY = (process.env.E2E_UNKNOWN_POLICY || 'ALLOW').toUpperCase()

function snippet(value, max = 400) {
  const text = typeof value === 'string' ? value : JSON.stringify(value)
  return (text || '').slice(0, max)
}

function dataOf(res) {
  return res?.body && typeof res.body === 'object' ? res.body.data : null
}

function listOf(res) {
  const data = dataOf(res)
  if (Array.isArray(data)) return data
  if (Array.isArray(data?.items)) return data.items
  if (Array.isArray(data?.content)) return data.content
  return []
}

async function startFakeUpstream(label, sink) {
  let sequence = 0
  const server = http.createServer((req, res) => {
    let raw = ''
    req.on('data', (chunk) => {
      raw += chunk
    })
    req.on('end', () => {
      const pathname = String(req.url || '').split('?')[0]
      if (req.method === 'GET') {
        // 健康探针：normal/OpenAI 兼容探 /v1/models，Ollama 探 /api/tags，统一给 200。
        res.writeHead(200, { 'Content-Type': 'application/json' })
        if (pathname.endsWith('/api/tags')) {
          res.end(
            JSON.stringify({
              models: [
                {
                  name: `fake-${label}`,
                  model: `fake-${label}`,
                  modified_at: new Date().toISOString(),
                  size: 1,
                  digest: '0000000000000000000000000000000000000000000000000000000000000000'
                }
              ]
            })
          )
        } else {
          res.end(
            JSON.stringify({
              object: 'list',
              data: [
                {
                  id: `fake-${label}`,
                  object: 'model',
                  created: Math.floor(Date.now() / 1000),
                  owned_by: 'fake'
                }
              ]
            })
          )
        }
        return
      }

      let body = null
      try {
        body = JSON.parse(raw)
      } catch {
        body = null
      }
      sink.push({ label, method: req.method, path: pathname, raw, body })
      if (req.method !== 'POST' || pathname !== '/v1/chat/completions') {
        res.writeHead(404, { 'Content-Type': 'application/json' })
        res.end('{}')
        return
      }
      sequence += 1
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(
        JSON.stringify({
          id: `chatcmpl-${label}-${sequence}`,
          object: 'chat.completion',
          created: Math.floor(Date.now() / 1000),
          model: body?.model || 'fake',
          choices: [
            {
              index: 0,
              message: { role: 'assistant', content: `from-${label}-${sequence}` },
              finish_reason: 'stop'
            }
          ],
          usage: { prompt_tokens: 12, completion_tokens: 5, total_tokens: 17 }
        })
      )
    })
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  return { label, server, port: server.address().port }
}

async function stopFakeUpstream(entry) {
  await new Promise((resolve) => {
    let done = false
    const finish = () => {
      if (done) return
      done = true
      resolve()
    }
    entry.server.close(finish)
    entry.server.closeAllConnections?.()
    setTimeout(finish, 1500).unref?.()
  })
}

export default {
  id: 'v312-vision-capability-cache',
  name: 'v3.12 vision 能力路由与语义缓存旁路（#2098）',
  suite: 'v312',
  order: 312,

  async run({ browser, check }) {
    const tag = uniq('e2e312')
    const marker = `v312-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
    const urlSecret = `qsec-${marker}`
    const signedImageUrl = `https://images.example.test/private/${marker}.png?token=${urlSecret}#frag-${marker}`
    const page = await createAuthedContext(browser)
    const state = { keyId: null, instanceIds: [], fakeServers: [] }
    const sink = []
    const keys = {}

    const logCandidates = [
      process.env.E2E_BACKEND_LOG,
      path.resolve(process.cwd(), 'target', 'e2e-v312-backend.log'),
      path.resolve(process.cwd(), '..', 'target', 'e2e-v312-backend.log')
    ].filter(Boolean)
    const backendLogPath = logCandidates.find((candidate) => fs.existsSync(candidate)) || logCandidates[0]

    const hitCount = (label) => sink.filter((hit) => hit.label === label && hit.method === 'POST').length
    const hitsOf = (label) => sink.filter((hit) => hit.label === label && hit.method === 'POST')

    const models = {
      filterA: {
        name: `${tag}-filter`,
        instances: [
          { label: 'goodA', adapter: 'normal', weight: 1, tags: { 'capability.tools': 'true', 'capability.vision': 'true' } },
          { label: 'falseA', adapter: 'normal', weight: 100, tags: { 'capability.tools': 'true', 'capability.vision': 'false' } }
        ]
      },
      unknownB: {
        name: `${tag}-unknown-allow`,
        instances: [
          { label: 'unknownB', adapter: 'normal', weight: 1, tags: { 'capability.tools': 'true' } },
          { label: 'falseB', adapter: 'normal', weight: 100, tags: { 'capability.tools': 'true', 'capability.vision': 'false' } }
        ]
      },
      andC: {
        name: `${tag}-vision-and-tools`,
        instances: [
          { label: 'bothC', adapter: 'normal', weight: 1, tags: { 'capability.tools': 'true', 'capability.vision': 'true' } },
          { label: 'visionOnlyC', adapter: 'normal', weight: 100, tags: { 'capability.tools': 'false', 'capability.vision': 'true' } },
          { label: 'toolsOnlyC', adapter: 'normal', weight: 100, tags: { 'capability.tools': 'true', 'capability.vision': 'false' } }
        ]
      },
      noneD: {
        name: `${tag}-no-transport`,
        instances: [
          { label: 'transportD', adapter: 'ollama', weight: 1, tags: { 'capability.tools': 'true', 'capability.vision': 'true' } },
          { label: 'falseD', adapter: 'normal', weight: 100, tags: { 'capability.tools': 'true', 'capability.vision': 'false' } }
        ]
      },
      cacheE: {
        name: `${tag}-cache`,
        instances: [
          { label: 'cacheE', adapter: 'normal', weight: 1, tags: { 'capability.tools': 'true', 'capability.vision': 'true' } }
        ]
      }
    }
    const fakeByLabel = new Map()

    const cleanup = async () => {
      const errors = []
      try {
        const instances = listOf(await api(page, '/api/config/instance/chat'))
        for (const instance of instances) {
          if (state.instanceIds.map(String).includes(String(instance.id))) {
            const res = await api(page, `/api/config/instance/chat/${instance.id}`, { method: 'DELETE' })
            if (![200, 204, 404].includes(res.status)) errors.push(`instance:${instance.id}:${res.status}`)
          }
        }
      } catch (error) {
        errors.push(`instance:${error.message}`)
      }
      if (state.keyId) {
        try {
          const res = await api(page, `/api/auth/api-keys/${encodeURIComponent(state.keyId)}`, { method: 'DELETE' })
          if (![200, 204, 404].includes(res.status)) errors.push(`key:${state.keyId}:${res.status}`)
        } catch (error) {
          errors.push(`key:${error.message}`)
        }
      }
      for (const entry of state.fakeServers) {
        try {
          await stopFakeUpstream(entry)
        } catch (error) {
          errors.push(`server:${entry.label}:${error.message}`)
        }
      }
      check('v312:cleanup:ok', errors.length === 0, errors.slice(0, 6).join('; '))
    }

    try {
      // ───────────────────────────── 1. 隔离数据与假上游 ─────────────────────────────
      const keyRes = await apiThrottled(page, '/api/auth/api-keys', {
        method: 'POST',
        body: { description: `${tag}-vision`, rateLimitPerMinute: 240 }
      })
      const keyData = dataOf(keyRes) || {}
      const keyId = keyData.keyId ?? keyData.id ?? null
      const keyValue = keyData.keyValue ?? null
      if (keyId) state.keyId = keyId
      keys.vision = { keyId, keyValue }
      check(
        'v312:setup:api-key',
        keyRes.status === 200 && !!keyId && !!keyValue,
        `status=${keyRes.status} keyId=${keyId || ''} hasValue=${!!keyValue} ${snippet(keyRes.body)}`
      )
      if (!keyId || !keyValue) throw new Error('API Key 准备失败，无法继续 vision E2E')

      for (const model of Object.values(models)) {
        for (const instance of model.instances) {
          const entry = await startFakeUpstream(instance.label, sink)
          state.fakeServers.push(entry)
          fakeByLabel.set(instance.label, entry)
        }
      }

      let allCreated = true
      for (const [modelKey, model] of Object.entries(models)) {
        for (const instance of model.instances) {
          await sleep(250)
          let last = null
          let createdId = null
          for (let attempt = 0; attempt < 5; attempt += 1) {
            last = await api(page, '/api/config/instance/chat', {
              method: 'POST',
              body: {
                name: model.name,
                baseUrl: `http://127.0.0.1:${fakeByLabel.get(instance.label).port}`,
                path: '/v1/chat/completions',
                weight: instance.weight,
                status: 'active',
                adapter: instance.adapter,
                tags: instance.tags,
                headers: {}
              }
            })
            if ([200, 201].includes(last.status)) {
              createdId = dataOf(last)?.instanceId ?? dataOf(last)?.id ?? null
              break
            }
            if (last.status === 500 && /保存配置版本失败/.test(JSON.stringify(last.body || ''))) {
              await sleep(400 * (attempt + 1))
              continue
            }
            break
          }
          if (createdId !== null && createdId !== undefined) state.instanceIds.push(createdId)
          check(
            `v312:setup:create-instance-${modelKey}-${instance.label}`,
            [200, 201].includes(last?.status) && !!createdId,
            `status=${last?.status} instanceId=${createdId ?? ''} ${snippet(last?.body)}`
          )
          if (![200, 201].includes(last?.status) || !createdId) allCreated = false
        }
      }
      if (!allCreated) throw new Error('vision E2E 测试实例创建失败，无法继续')

      const expectedHealth = Object.values(models).reduce((sum, model) => sum + model.instances.length, 0)
      let healthy = false
      let lastHealth = ''
      for (let attempt = 0; attempt < 60; attempt += 1) {
        const mine = listOf(await api(page, '/api/config/instance/chat')).filter((instance) =>
          String(instance.name || '').startsWith(tag)
        )
        lastHealth = mine.map((instance) => `${instance.baseUrl}:${instance.healthStatus}`).join(' | ')
        if (mine.length === expectedHealth && mine.every((instance) => instance.healthStatus === 'HEALTHY')) {
          healthy = true
          break
        }
        await sleep(2000)
      }
      check('v312:setup:instances-healthy', healthy, lastHealth.slice(0, 500))
      if (!healthy) throw new Error('假上游实例未在预期时间内变为 HEALTHY')

      const chat = async (model, { prompt, images = [], contentParts, tools = false, temperature } = {}) => {
        const content = contentParts
          ? contentParts
          : images.length
            ? [{ type: 'text', text: prompt }, ...images.map((url) => ({ type: 'image_url', image_url: { url } }))]
            : prompt
        const requestBody = {
          model,
          messages: [{ role: 'user', content }],
          stream: false,
          ...(tools ? { tools: TOOLS } : {}),
          ...(temperature === undefined ? {} : { temperature })
        }
        const res = await fetch(`${new URL(BASE).origin}/v1/chat/completions`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-API-Key': keys.vision.keyValue },
          body: JSON.stringify(requestBody)
        })
        const text = await res.text()
        let json = null
        try {
          json = JSON.parse(text)
        } catch {
          json = null
        }
        return { status: res.status, text, json }
      }
      const contentOf = (result) => result.json?.choices?.[0]?.message?.content ?? ''
      const okFrom = (result, label) => result.status === 200 && contentOf(result).startsWith(`from-${label}-`)

      // ───────────────────── 2. 实例能力过滤：声明 false 零请求、未知默认放行 ─────────────────────
      const mFilter = models.filterA.name
      const plainA = await chat(mFilter, { prompt: `v312 plain capability unaffected ${tag}` })
      check(
        'v312:routing:plain-request-unaffected',
        plainA.status === 200 && /^from-(goodA|falseA)-\d+$/.test(contentOf(plainA)),
        `status=${plainA.status} content=${contentOf(plainA)}`
      )
      const beforeGoodA = hitCount('goodA')
      const beforeFalseA = hitCount('falseA')
      const imageARuns = []
      for (let i = 0; i < 3; i += 1) {
        imageARuns.push(await chat(mFilter, { prompt: `v312 describe image A ${tag} ${i}`, images: [IMAGE_A] }))
      }
      check(
        'v312:routing:declared-false-excluded-for-vision',
        imageARuns.every((result) => okFrom(result, 'goodA')) &&
          hitCount('goodA') - beforeGoodA === 3 &&
          hitCount('falseA') - beforeFalseA === 0,
        `results=${imageARuns.map((r) => `${r.status}:${contentOf(r)}`).join('|')} goodDelta=${
          hitCount('goodA') - beforeGoodA
        } falseDelta=${hitCount('falseA') - beforeFalseA}`
      )
      const forwardedA = hitsOf('goodA').at(-1)?.body
      const contentA = forwardedA?.messages?.[0]?.content
      check(
        'v312:routing:vision-wire-preserved-upstream',
        Array.isArray(contentA) &&
          contentA.length === 2 &&
          contentA[0]?.type === 'text' &&
          typeof contentA[0]?.text === 'string' &&
          contentA[0].text.startsWith('v312 describe image A') &&
          contentA[1]?.type === 'image_url' &&
          contentA[1]?.image_url?.url === IMAGE_A,
        snippet(contentA)
      )

      const beforeMulti = hitCount('goodA')
      const multiTextBefore = `v312 multi before ${tag}`
      const multiTextBetween = `v312 multi between ${tag}`
      const multiResult = await chat(mFilter, {
        contentParts: [
          { type: 'text', text: multiTextBefore },
          { type: 'image_url', image_url: { url: IMAGE_A } },
          { type: 'text', text: multiTextBetween },
          { type: 'image_url', image_url: { url: IMAGE_B } }
        ]
      })
      const forwardedMulti = hitsOf('goodA').at(-1)?.body
      const multiContent = forwardedMulti?.messages?.[0]?.content
      check(
        'v312:routing:multi-image-wire-order-preserved',
        okFrom(multiResult, 'goodA') &&
          hitCount('goodA') - beforeMulti === 1 &&
          Array.isArray(multiContent) &&
          multiContent.length === 4 &&
          multiContent[0]?.type === 'text' &&
          multiContent[0]?.text === multiTextBefore &&
          multiContent[1]?.type === 'image_url' &&
          multiContent[1]?.image_url?.url === IMAGE_A &&
          multiContent[2]?.type === 'text' &&
          multiContent[2]?.text === multiTextBetween &&
          multiContent[3]?.type === 'image_url' &&
          multiContent[3]?.image_url?.url === IMAGE_B,
        `status=${multiResult.status} content=${snippet(multiContent, 300)}`
      )

      const mUnknown = models.unknownB.name
      const beforeUnknownB = hitCount('unknownB')
      const beforeFalseB = hitCount('falseB')
      const unknownRuns = []
      for (let i = 0; i < 2; i += 1) {
        unknownRuns.push(await chat(mUnknown, { prompt: `v312 unknown policy allow ${tag} ${i}`, images: [IMAGE_A] }))
      }
      if (UNKNOWN_POLICY === 'DENY') {
        check(
          'v312:routing:unknown-denied-by-policy',
          unknownRuns.every(
            (result) =>
              result.status === 503 &&
              result.text.includes('excluded by capability metadata: 2') &&
              result.text.includes('declared_false=1, unknown=1') &&
              !result.text.includes(PNG_PREFIX)
          ) &&
            hitCount('unknownB') - beforeUnknownB === 0 &&
            hitCount('falseB') - beforeFalseB === 0,
          `results=${unknownRuns.map((r) => `${r.status}:${snippet(r.text, 220)}`).join('|')} unknownDelta=${
            hitCount('unknownB') - beforeUnknownB
          } falseDelta=${hitCount('falseB') - beforeFalseB}`
        )
      } else {
        check(
          'v312:routing:unknown-allowed-by-default',
          unknownRuns.every((result) => okFrom(result, 'unknownB')) &&
            hitCount('unknownB') - beforeUnknownB === 2 &&
            hitCount('falseB') - beforeFalseB === 0,
          `results=${unknownRuns.map((r) => `${r.status}:${contentOf(r)}`).join('|')} unknownDelta=${
            hitCount('unknownB') - beforeUnknownB
          } falseDelta=${hitCount('falseB') - beforeFalseB}`
        )
      }

      // DENY 对照只验证策略本身（18 项）；后续缓存用例依赖新鲜、无近邻干扰的语义缓存，
      // 只在默认 ALLOW 后端执行，避免把语义近邻命中误判成策略差异或图片写缓存。
      if (UNKNOWN_POLICY === 'DENY') return

      // ───────────────────── 3. TOOLS + VISION AND：只命中同时声明的实例 ─────────────────────
      const mAnd = models.andC.name
      const beforeBothC = hitCount('bothC')
      const beforeVisionOnlyC = hitCount('visionOnlyC')
      const beforeToolsOnlyC = hitCount('toolsOnlyC')
      const bothC = await chat(mAnd, { prompt: `v312 weather in this image ${tag}`, images: [IMAGE_A], tools: true })
      check(
        'v312:routing:tools-and-vision-intersection',
        okFrom(bothC, 'bothC') &&
          hitCount('bothC') - beforeBothC === 1 &&
          hitCount('visionOnlyC') - beforeVisionOnlyC === 0 &&
          hitCount('toolsOnlyC') - beforeToolsOnlyC === 0,
        `status=${bothC.status} content=${contentOf(bothC)} deltas=${
          hitCount('bothC') - beforeBothC
        }/${hitCount('visionOnlyC') - beforeVisionOnlyC}/${hitCount('toolsOnlyC') - beforeToolsOnlyC}`
      )

      // ───────────────────── 4. 传输门槛不支持：503 且原图/敏感 query 不进入响应与日志 ─────────────────────
      const mNone = models.noneD.name
      const noneResult = await chat(mNone, {
        prompt: `v312 no capable transport ${tag}`,
        images: [IMAGE_A, signedImageUrl]
      })
      check(
        'v312:routing:vision-transport-missing-503',
        noneResult.status === 503 &&
          noneResult.text.includes('excluded by capability metadata: 1') &&
          noneResult.text.includes('excluded by adapter transport: 1'),
        `status=${noneResult.status} body=${snippet(noneResult.text, 500)}`
      )
      check(
        'v312:transport:unsupported-instances-zero-requests',
        hitCount('transportD') === 0 && hitCount('falseD') === 0,
        `transportD=${hitCount('transportD')} falseD=${hitCount('falseD')}`
      )
      check(
        'v312:privacy:error-response-excludes-image-material',
        !noneResult.text.includes(PNG_PREFIX) && !noneResult.text.includes(urlSecret),
        `status=${noneResult.status} hasPngPrefix=${noneResult.text.includes(PNG_PREFIX)} hasQuerySecret=${noneResult.text.includes(urlSecret)}`
      )

      // ───────────────────── 5. 含图请求绕过语义缓存读/写，精确缓存仍可用 ─────────────────────
      const mCache = models.cacheE.name
      const field = async (name) => {
        const res = await api(page, `/actuator/metrics/${encodeURIComponent(name)}`)
        const value = res.status === 200 ? res.body?.measurements?.find((m) => m.statistic === 'COUNT')?.value : null
        return value === null || value === undefined ? null : Number(value)
      }
      const semanticSize = async () => {
        const status = dataOf(await api(page, '/api/config/cache/semantic'))
        return Number(status?.size)
      }
      let stableSize = NaN
      for (let i = 0; i < 20; i += 1) {
        await sleep(500)
        const current = await semanticSize()
        if (Number.isFinite(current) && current === stableSize) break
        stableSize = current
      }
      const sizeBase = stableSize
      const semanticHitsBefore = await field('jairouter.semantic.cache.hits')

      const readPrompt = `v312 semantic read bypass ${tag}`
      const readVariant = `  ${readPrompt.toUpperCase().replace(/ /g, '   ')}!!! `
      const plainRead = await chat(mCache, { prompt: readPrompt })
      check(
        'v312:semantic:plain-request-populates-entry',
        okFrom(plainRead, 'cacheE') && contentOf(plainRead) === 'from-cacheE-1',
        `status=${plainRead.status} content=${contentOf(plainRead)}`
      )
      let populated = false
      for (let i = 0; i < 40 && !populated; i += 1) {
        await sleep(250)
        populated = (await semanticSize()) >= sizeBase + 1
      }
      const sizeAfterPlainRead = await semanticSize()
      check(
        'v312:semantic:plain-request-write-visible',
        populated,
        `sizeBase=${sizeBase} sizeAfterPlain=${sizeAfterPlainRead}`
      )

      const semanticHit = await chat(mCache, { prompt: readVariant })
      const semanticHitsAfterRead = await field('jairouter.semantic.cache.hits')
      check(
        'v312:semantic:plain-variant-hits-cache',
        okFrom(semanticHit, 'cacheE') &&
          contentOf(semanticHit) === 'from-cacheE-1' &&
          hitCount('cacheE') === 1 &&
          semanticHitsAfterRead !== null &&
          semanticHitsBefore !== null &&
          semanticHitsAfterRead > semanticHitsBefore,
        `status=${semanticHit.status} content=${contentOf(semanticHit)} upstream=${hitCount(
          'cacheE'
        )} hits=${semanticHitsBefore}->${semanticHitsAfterRead} raw=${snippet(semanticHit.text, 180)}`
      )

      const imageReadBypass = await chat(mCache, { prompt: readPrompt, images: [IMAGE_A] })
      check(
        'v312:semantic:image-request-bypasses-read',
        okFrom(imageReadBypass, 'cacheE') &&
          contentOf(imageReadBypass) === 'from-cacheE-2' &&
          hitCount('cacheE') === 2,
        `status=${imageReadBypass.status} content=${contentOf(imageReadBypass)} upstream=${hitCount('cacheE')}`
      )

      // #2119: 写入旁路探针必须与上方读旁路文本有足够大的指纹差异，避免在随机的 tag
      // 下落入默认汉明阈值，被当作 readPrompt 的近似请求直接命中旧响应。
      const writePrompt = `v312 semantic write bypass ${'zebra zulu zinc quartz quasar oxygen orbit nebula glacier canyon fjord '.repeat(3)}${tag}`
      const imageWriteCandidate = await chat(mCache, { prompt: writePrompt, images: [IMAGE_A] })
      await sleep(1500)
      const sizeAfterImageWrite = await semanticSize()
      const plainAfterImage = await chat(mCache, { prompt: writePrompt })
      check(
        'v312:semantic:image-request-does-not-write',
        okFrom(imageWriteCandidate, 'cacheE') &&
          contentOf(imageWriteCandidate) === 'from-cacheE-3' &&
          sizeAfterImageWrite === sizeAfterPlainRead &&
          okFrom(plainAfterImage, 'cacheE') &&
          contentOf(plainAfterImage) === 'from-cacheE-4' &&
          hitCount('cacheE') === 4,
        `imageContent=${contentOf(imageWriteCandidate)} plainContent=${contentOf(
          plainAfterImage
        )} size=${sizeAfterPlainRead}->${sizeAfterImageWrite} upstream=${hitCount('cacheE')}`
      )

      const exactPrompt = `v312 exact image cache ${tag}`
      const exactA1 = await chat(mCache, { prompt: exactPrompt, images: [IMAGE_A], temperature: 0 })
      const exactA2 = await chat(mCache, { prompt: exactPrompt, images: [IMAGE_A], temperature: 0 })
      check(
        'v312:exact:same-image-hits-exact-cache',
        okFrom(exactA1, 'cacheE') &&
          contentOf(exactA1) === 'from-cacheE-5' &&
          exactA2.status === 200 &&
          contentOf(exactA2) === 'from-cacheE-5' &&
          hitCount('cacheE') === 5,
        `first=${exactA1.status}:${contentOf(exactA1)} second=${exactA2.status}:${contentOf(
          exactA2
        )} upstream=${hitCount('cacheE')} secondRaw=${snippet(exactA2.text, 180)}`
      )
      const exactB = await chat(mCache, { prompt: exactPrompt, images: [IMAGE_B], temperature: 0 })
      const exactPlain = await chat(mCache, { prompt: exactPrompt, temperature: 0 })
      const exactAAgain = await chat(mCache, { prompt: exactPrompt, images: [IMAGE_A], temperature: 0 })
      check(
        'v312:exact:different-image-and-plain-do-not-collide',
        okFrom(exactB, 'cacheE') &&
          contentOf(exactB) === 'from-cacheE-6' &&
          okFrom(exactPlain, 'cacheE') &&
          contentOf(exactPlain) === 'from-cacheE-7' &&
          exactAAgain.status === 200 &&
          contentOf(exactAAgain) === 'from-cacheE-5' &&
          hitCount('cacheE') === 7,
        `imageB=${contentOf(exactB)} plain=${contentOf(exactPlain)} imageA=${contentOf(
          exactAAgain
        )} upstream=${hitCount('cacheE')}`
      )

      // ───────────────────── 6. 后端日志不含图片原文/签名 query ─────────────────────
      await sleep(1200)
      const backendLog = fs.existsSync(backendLogPath) ? fs.readFileSync(backendLogPath, 'utf8') : ''
      check('v312:privacy:backend-log-readable', backendLog.length > 0, `path=${backendLogPath} bytes=${backendLog.length}`)
      check(
        'v312:privacy:backend-log-excludes-image-material',
        backendLog.length > 0 && !backendLog.includes(PNG_PREFIX) && !backendLog.includes(urlSecret),
        `logBytes=${backendLog.length} hasPngPrefix=${backendLog.includes(
          PNG_PREFIX
        )} hasQuerySecret=${backendLog.includes(urlSecret)} path=${backendLogPath}`
      )
    } finally {
      await cleanup()
      await page.close().catch(() => {})
    }
  }
}
