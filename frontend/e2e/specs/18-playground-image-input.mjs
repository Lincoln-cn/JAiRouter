/**
 * v3.12.1 定向 E2E：Playground 图片输入（#2112）
 *
 * 在真实 dev 后端 + 本地假上游上，通过浏览器实际操作对话演练场：
 *  - 选择支持视觉的实例，添加两张 PNG 并发送，断言经过 /v1/chat/completions；
 *  - 假上游收到原始 data URL，顺序为图片 1、图片 2、文本，流式回复正常展示；
 *  - 刷新后 localStorage 无 Base64，历史消息只保留脱敏占位；
 *  - 重新生成仍携带原始图片与文本；
 *  - 改选声明不支持视觉的实例发送有图消息，网关返回 503，上游零请求，页面显示错误且不回显图片数据。
 *
 * 本 spec 只使用默认后端，不依赖响应缓存或 unknown-policy 的特定值，因此可由常规稳定子集直接运行。
 */
import http from 'node:http'
import path from 'node:path'
import { BASE, api, createAuthedContext, uniq } from '../harness.mjs'

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

// 两张不同的合法 1x1 PNG：复用已入仓的种子图，尾部附加可区分的字节。
const PNG_SEED_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII='
const withTail = (tail) =>
  Buffer.concat([Buffer.from(PNG_SEED_B64, 'base64'), Buffer.from(tail)])
const PNG_A = withTail('v3121-e2e-image-A')
const PNG_B = withTail('v3121-e2e-image-B')
const PNG_A_DATA_URL = `data:image/png;base64,${PNG_A.toString('base64')}`
const PNG_B_DATA_URL = `data:image/png;base64,${PNG_B.toString('base64')}`

function snippet(value, max = 300) {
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
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(
          JSON.stringify({
            object: 'list',
            data: [{ id: `fake-${label}`, object: 'model', created: 1, owned_by: 'fake' }]
          })
        )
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
      const content = `reply-${label}-${sequence}`
      if (body?.stream) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream',
          'Cache-Control': 'no-cache',
          Connection: 'keep-alive'
        })
        const first = {
          id: `chatcmpl-${label}-${sequence}`,
          object: 'chat.completion.chunk',
          created: Math.floor(Date.now() / 1000),
          model: body.model || 'fake',
          choices: [{ index: 0, delta: { role: 'assistant', content }, finish_reason: null }]
        }
        const last = {
          id: `chatcmpl-${label}-${sequence}`,
          object: 'chat.completion.chunk',
          created: Math.floor(Date.now() / 1000),
          model: body.model || 'fake',
          choices: [{ index: 0, delta: {}, finish_reason: 'stop' }]
        }
        res.write(`data: ${JSON.stringify(first)}\n\n`)
        res.write(`data: ${JSON.stringify(last)}\n\n`)
        res.write('data: [DONE]\n\n')
        res.end()
        return
      }

      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(
        JSON.stringify({
          id: `chatcmpl-${label}-${sequence}`,
          object: 'chat.completion',
          created: Math.floor(Date.now() / 1000),
          model: body?.model || 'fake',
          choices: [{ index: 0, message: { role: 'assistant', content }, finish_reason: 'stop' }],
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
  id: 'playground-image-input',
  name: 'v3.12.1 Playground 图片输入真实链路（#2112）',
  suite: 'pgimg',
  order: 313,

  async run({ browser, check }) {
    const tag = uniq('e2e-pgimg')
    const visionName = `${tag}-vision`
    const textOnlyName = `${tag}-text-only`
    const page = await createAuthedContext(browser)
    const state = { instanceIds: [], fakeServers: [] }
    const sink = []
    const fakes = new Map()

    const hits = (label) => sink.filter((hit) => hit.label === label && hit.method === 'POST')

    const cleanup = async () => {
      const errors = []
      const targets = new Set(state.instanceIds.map(String))
      try {
        const listInstances = async () => listOf(await api(page, '/api/config/instance/chat'))
        const isMine = (instance) =>
          targets.has(String(instance.id)) || targets.has(String(instance.instanceId))
        const instances = await listInstances()
        for (const instance of instances) {
          if (isMine(instance)) {
            const res = await api(page, `/api/config/instance/chat/${instance.id}`, { method: 'DELETE' })
            if (![200, 204, 404].includes(res.status)) errors.push(`instance:${instance.id}:${res.status}`)
          }
        }
        const remaining = (await listInstances()).filter(isMine)
        if (remaining.length > 0) errors.push(`remaining:${remaining.map((instance) => instance.id).join(',')}`)
      } catch (error) {
        errors.push(`instance:${error.message}`)
      }
      for (const entry of state.fakeServers) {
        try {
          await stopFakeUpstream(entry)
        } catch (error) {
          errors.push(`server:${entry.label}:${error.message}`)
        }
      }
      await page.close().catch(() => {})
      check('pgimg:cleanup:ok', errors.length === 0, errors.slice(0, 4).join('; '))
    }

    const selectModel = async (name) => {
      await page.locator('.model-select').click()
      const option = page.locator('.el-select-dropdown__item:visible').filter({ hasText: name }).first()
      await option.waitFor({ state: 'visible', timeout: 10000 })
      await option.click()
      await page.waitForTimeout(250)
    }

    const send = async () => {
      const responsePromise = page.waitForResponse(
        (resp) => resp.url().includes('/v1/chat/completions') && resp.request().method() === 'POST',
        { timeout: 30000 }
      )
      await page.locator('.message-input .input-actions .el-button--primary').click()
      return responsePromise
    }

    try {
      // ───────────────────────────── 1. 隔离的视觉/非视觉实例与假上游 ─────────────────────────────
      for (const spec of [
        { label: 'vision', name: visionName, tags: { 'capability.vision': 'true' } },
        { label: 'textOnly', name: textOnlyName, tags: { 'capability.vision': 'false' } }
      ]) {
        const entry = await startFakeUpstream(spec.label, sink)
        state.fakeServers.push(entry)
        fakes.set(spec.label, entry)
        const created = await api(page, '/api/config/instance/chat', {
          method: 'POST',
          body: {
            name: spec.name,
            baseUrl: `http://127.0.0.1:${entry.port}`,
            path: '/v1/chat/completions',
            weight: 1,
            status: 'active',
            adapter: 'normal',
            tags: spec.tags,
            headers: {}
          }
        })
        const id = dataOf(created)?.instanceId ?? dataOf(created)?.id ?? null
        if (id !== null && id !== undefined) state.instanceIds.push(id)
        check(
          `pgimg:setup:instance-${spec.label}`,
          [200, 201].includes(created.status) && id !== null && id !== undefined,
          `status=${created.status} id=${id ?? ''} ${snippet(created.body)}`
        )
      }
      if (state.instanceIds.length !== 2) throw new Error('Playground 图片 E2E 测试实例创建失败')

      let healthy = false
      let lastHealth = ''
      for (let attempt = 0; attempt < 60; attempt += 1) {
        const mine = listOf(await api(page, '/api/config/instance/chat')).filter((instance) =>
          String(instance.name || '').startsWith(tag)
        )
        lastHealth = mine.map((instance) => `${instance.name}:${instance.healthStatus}`).join(' | ')
        if (mine.length === 2 && mine.every((instance) => instance.healthStatus === 'HEALTHY')) {
          healthy = true
          break
        }
        await sleep(2000)
      }
      check('pgimg:setup:instances-healthy', healthy, lastHealth.slice(0, 300))
      if (!healthy) throw new Error('假上游实例未在预期时间内变为 HEALTHY')

      // ───────────────────────────── 2. 浏览器：添加两张图片并发送 ─────────────────────────────
      await page.goto(`${new URL(BASE).origin}/admin/playground/chat`, { waitUntil: 'domcontentloaded' })
      await page.waitForSelector('.model-select', { timeout: 20000 })
      await page.waitForTimeout(800)
      await selectModel(visionName)
      const textarea = page.locator('.message-input textarea')
      await page.waitForFunction(() => {
        const el = document.querySelector('.message-input textarea')
        return !!el && !el.disabled
      })

      const prompt = `请按顺序描述这两张图片 ${tag}`
      await page.locator('input.file-input').setInputFiles([
        { name: 'first.png', mimeType: 'image/png', buffer: PNG_A },
        { name: 'second.png', mimeType: 'image/png', buffer: PNG_B }
      ])
      await page.waitForFunction(
        () => document.querySelectorAll('.attachment-preview').length === 2 && !document.querySelector('.attachment-processing'),
        { timeout: 10000 }
      )
      const previewState = await page.evaluate(() => ({
        count: document.querySelectorAll('.attachment-preview img.attachment-thumb').length,
        srcPrefixes: [...document.querySelectorAll('.attachment-preview img.attachment-thumb')].map((img) => img.getAttribute('src')?.slice(0, 22))
      }))
      check(
        'pgimg:input:two-image-previews',
        previewState.count === 2 &&
          previewState.srcPrefixes.every((prefix) => prefix === 'data:image/png;base64,'),
        JSON.stringify(previewState)
      )
      await textarea.fill(prompt)
      const firstResponse = await send()
      check('pgimg:send:http-200', firstResponse.status() === 200, `status=${firstResponse.status()}`)

      let firstUiReady = false
      let firstAssistantText = ''
      for (let attempt = 0; attempt < 50; attempt += 1) {
        firstAssistantText = await page.locator('.message-assistant').last().innerText().catch(() => '')
        if (firstAssistantText.includes('reply-vision-1')) {
          firstUiReady = true
          break
        }
        await sleep(200)
      }
      const uiState = await page.evaluate(() => {
        const users = [...document.querySelectorAll('.message-user')]
        const lastUser = users[users.length - 1]
        const images = lastUser ? [...lastUser.querySelectorAll('img.message-image')] : []
        return {
          userCount: users.length,
          imageCount: images.length,
          naturalWidths: images.map((img) => img.naturalWidth),
          placeholderCount: lastUser ? lastUser.querySelectorAll('.message-image-placeholder').length : -1,
          text: lastUser?.innerText || ''
        }
      })
      check(
        'pgimg:send:ui-reply-and-user-bubble',
        firstUiReady &&
          uiState.userCount === 1 &&
          uiState.imageCount === 2 &&
          uiState.naturalWidths.every((width) => width > 0) &&
          uiState.placeholderCount === 0 &&
          uiState.text.includes(prompt),
        `reply=${firstAssistantText.slice(0, 100)} user=${JSON.stringify(uiState)}`
      )

      const firstHit = hits('vision')[0]
      const firstUser = firstHit?.body?.messages?.at(-1)
      const firstParts = firstUser?.content
      check(
        'pgimg:send:upstream-receives-wire-images-and-text',
        hits('vision').length === 1 &&
          firstHit.body.stream === true &&
          firstHit.body.model === visionName &&
          Array.isArray(firstParts) &&
          firstParts.length === 3 &&
          firstParts[0]?.type === 'image_url' &&
          firstParts[1]?.type === 'image_url' &&
          firstParts[0]?.image_url?.url === PNG_A_DATA_URL &&
          firstParts[1]?.image_url?.url === PNG_B_DATA_URL &&
          firstParts[2]?.type === 'text' &&
          firstParts[2]?.text === prompt,
        snippet(firstParts)
      )

      // ───────────────────────────── 3. 持久化只保留文本与元数据 ─────────────────────────────
      const stored = await page.evaluate(() => localStorage.getItem('jairouter_chat_sessions') || '')
      check(
        'pgimg:storage:no-base64-and-keeps-metadata',
        stored.includes('first.png') &&
          stored.includes('second.png') &&
          stored.includes(prompt) &&
          !stored.includes('data:image') &&
          !stored.includes('base64,'),
        `length=${stored.length} hasPrompt=${stored.includes(prompt)} exportsBase64=${stored.includes('base64,')}`
      )

      // ───────────────────────────── 4. 重新生成仍携带原图 ─────────────────────────────
      const beforeRegenerate = hits('vision').length
      const assistant = page.locator('.message-assistant').last()
      await assistant.hover()
      await assistant.locator('.message-actions button').last().click({ force: true })
      let regenerated = false
      for (let attempt = 0; attempt < 100; attempt += 1) {
        const lastText = await page.locator('.message-assistant').last().innerText().catch(() => '')
        if (lastText.includes('reply-vision-2')) {
          regenerated = true
          break
        }
        await sleep(200)
      }
      const regenHit = hits('vision')[1]
      const regenParts = regenHit?.body?.messages?.at(-1)?.content
      check(
        'pgimg:regenerate:keeps-image-order-and-text',
        regenerated &&
          hits('vision').length === beforeRegenerate + 1 &&
          Array.isArray(regenParts) &&
          regenParts.length === 3 &&
          regenParts[0]?.image_url?.url === PNG_A_DATA_URL &&
          regenParts[1]?.image_url?.url === PNG_B_DATA_URL &&
          regenParts[2]?.type === 'text' &&
          regenParts[2]?.text === prompt,
        snippet(regenParts)
      )

      // ───────────────────────────── 5. 刷新后不回填 Base64，只显示占位 ─────────────────────────────
      await page.reload({ waitUntil: 'domcontentloaded' })
      await page.waitForSelector('.message-user', { timeout: 15000 })
      await page.waitForTimeout(400)
      const afterReload = await page.evaluate(() => {
        const user = document.querySelector('.message-user')
        return {
          images: user ? user.querySelectorAll('img.message-image').length : -1,
          placeholders: user ? user.querySelectorAll('.message-image-placeholder').length : -1,
          text: user?.innerText || '',
          stored: localStorage.getItem('jairouter_chat_sessions') || ''
        }
      })
      check(
        'pgimg:reload:shows-placeholders-without-restoring-base64',
        afterReload.images === 0 &&
          afterReload.placeholders === 2 &&
          afterReload.text.includes(prompt) &&
          !afterReload.stored.includes('data:image') &&
          !afterReload.stored.includes('base64,'),
        `images=${afterReload.images} placeholders=${afterReload.placeholders} stored=${afterReload.stored.length}`
      )

      // ───────────────────────────── 6. 非视觉实例收到图片 → 503，上游零请求，错误不回显图片 ─────────────────────────────
      await page.locator('.toolbar-right button').first().click()
      await page.waitForTimeout(300)
      await selectModel(textOnlyName)
      await page.waitForFunction(() => {
        const el = document.querySelector('.message-input textarea')
        return !!el && !el.disabled
      })
      await page.locator('input.file-input').setInputFiles([
        { name: 'first.png', mimeType: 'image/png', buffer: PNG_A }
      ])
      await page.waitForFunction(
        () => document.querySelectorAll('.attachment-preview').length === 1 && !document.querySelector('.attachment-processing'),
        { timeout: 10000 }
      )
      await page.locator('.message-input textarea').fill(`无视觉能力实例 ${tag}`)
      const deniedResponse = await send()
      let deniedUi = ''
      for (let attempt = 0; attempt < 50; attempt += 1) {
        deniedUi = await page.locator('.message-assistant').last().innerText().catch(() => '')
        if (deniedUi.includes('❌')) break
        await sleep(200)
      }
      check(
        'pgimg:no-vision:gateway-503-without-leaking-image',
        deniedResponse.status() === 503 &&
          hits('textOnly').length === 0 &&
          deniedUi.includes('❌') &&
          !deniedUi.includes('data:image') &&
          !deniedUi.includes('base64,') &&
          !deniedUi.includes(PNG_A.toString('base64').slice(0, 32)),
        `status=${deniedResponse.status()} textOnlyHits=${hits('textOnly').length} ui=${deniedUi.slice(0, 180)}`
      )
    } catch (error) {
      check('pgimg:aborted', false, error?.message || String(error))
    } finally {
      await cleanup()
    }
  }
}
