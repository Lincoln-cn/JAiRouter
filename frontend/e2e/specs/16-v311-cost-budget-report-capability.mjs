/**
 * v3.11 定向 E2E：成本预算控制台 / 预算状态 / 成本报表 / 能力感知路由（#2089）
 *
 * 背景：
 *  - B4 的 Vitest 都 mock 了 API，没有证明页面真能连上后端把预算/状态/报表走通；
 *  - A2/A3 的 tools 能力路由只有 Mockito 单测，没有证明真实入站请求经网关转发时
 *    被排除实例确实零请求，也没有覆盖「无候选 503」的真实响应形状。
 *
 * 本 spec 跑在真实 dev 后端上：
 *  1) 用管理员 API 写入隔离的定价、token 用量、API Key；再经真实页面验证成本报表、
 *     预算配置 CRUD（含非法输入不落库）、VIEWER 只读门控与预算状态三档配色/金额/百分比；
 *  2) 为 chat 模型启动本地假上游（/v1/models 供健康检查，/v1/chat/completions 计数），
 *     用 capability.tools=true/false/未知 验证过滤与 503；
 *  3) 用 self-only 的 USER 账号验证 20001 条用量时成本报表 truncated 口径与页面提示。
 *
 * 设计约束：
 *  - 全部数据带唯一 tag；token 用量/定价/预算/实例/账号/Key 在 finally 清理（记录本身无删除 API，留库）；
 *  - 不修改生产数据之外的任何全局配置；创建预算一律 API_KEY scope，只读用户用临时账号；
 *  - 所有检查成对反空转：VIEWER 无写按钮 vs ADMIN 有；普通请求能过 vs tools 排除；
 *    截断 USER=true vs ADMIN=false。
 */
import http from 'node:http'
import {
  BASE,
  api,
  apiThrottled,
  clickConfirmInLayer,
  createAuthedContext,
  createAuthedContextAs,
  gotoApp,
  selectOption,
  uniq,
  waitConfirmLayer
} from '../harness.mjs'

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

const pad = (n) => String(n).padStart(2, '0')

/** 后端 LocalDateTime 无时区：用运行机本地时间 YYYY-MM-DDTHH:mm:ss */
function localIso(date) {
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(
    date.getHours()
  )}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function snippet(value, max = 300) {
  const text = typeof value === 'string' ? value : JSON.stringify(value)
  return (text || '').slice(0, max)
}

function bodyOf(res) {
  return res && res.body && typeof res.body === 'object' ? res.body : null
}

function dataOf(res) {
  return bodyOf(res)?.data
}

/** RouterResponse 的 data 可能是裸数组，也可能是 {items} 等包装 */
function listOf(res) {
  const data = dataOf(res)
  if (Array.isArray(data)) return data
  if (Array.isArray(data?.items)) return data.items
  if (Array.isArray(data?.content)) return data.content
  return []
}

function closeEnough(actual, expected, epsilon = 1e-6) {
  const n = Number(actual)
  return Number.isFinite(n) && Math.abs(n - expected) <= epsilon
}

/** 从 "USD 2,300,000" / "80%" 这类展示文本提取数字 */
function numberFromDisplay(text) {
  const cleaned = String(text ?? '').replace(/,/g, '').replace(/[^\d.-]/g, '')
  return cleaned ? Number(cleaned) : NaN
}

function compactText(text) {
  return String(text ?? '').trim().replace(/\s+/g, ' ')
}

async function waitUntil(probe, { timeout = 15000, interval = 250 } = {}) {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    try {
      const value = await probe()
      if (value) return value
    } catch {
      // 页面重渲染期间偶发 detached，继续轮询；超时由调用方判失败
    }
    await sleep(interval)
  }
  return null
}

function httpPath(url) {
  try {
    return new URL(url).pathname
  } catch {
    return ''
  }
}

/** 假上游：/v1/models 供健康探针，/v1/chat/completions 计数并回固定内容 */
async function startFakeUpstream(label, sink) {
  const server = http.createServer((req, res) => {
    let raw = ''
    req.on('data', (chunk) => {
      raw += chunk
    })
    req.on('end', () => {
      // Node http 入站请求的 req.url 是相对路径（/v1/...），不能交给 new URL()；
      // 去掉可能的 query 后再匹配。
      const pathname = String(req.url || '').split('?')[0]
      sink.push({ label, method: req.method, path: pathname, raw: raw.slice(0, 300) })
      if (req.method === 'GET' && pathname === '/v1/models') {
        res.writeHead(200, { 'Content-Type': 'application/json' })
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
        return
      }
      if (req.method === 'POST' && pathname === '/v1/chat/completions') {
        let body = {}
        try {
          body = JSON.parse(raw)
        } catch {
          body = {}
        }
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(
          JSON.stringify({
            id: `chatcmpl-${label}-${Date.now()}`,
            object: 'chat.completion',
            created: Math.floor(Date.now() / 1000),
            model: body.model || 'fake',
            choices: [
              {
                index: 0,
                message: { role: 'assistant', content: `from-${label}` },
                finish_reason: 'stop'
              }
            ],
            usage: { prompt_tokens: 12, completion_tokens: 5, total_tokens: 17 }
          })
        )
        return
      }
      res.writeHead(404, { 'Content-Type': 'application/json' })
      res.end('{}')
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
  id: 'v311-cost-budget-report-capability',
  name: 'v3.11 成本预算/成本报表/能力路由（#2089）',
  suite: 'v311',
  order: 311,

  async run({ browser, check }) {
    const tag = uniq('e2e311')
    const now = new Date()
    const windowStart = new Date(now.getTime() - 2000)
    const windowEnd = new Date(now.getTime() + 60 * 60 * 1000)
    const startIso = localIso(windowStart)
    const endIso = localIso(windowEnd)
    const recordAt = localIso(now)
    const reportWindowPath = `/api/token-usage/cost-report?startTime=${encodeURIComponent(
      startIso
    )}&endTime=${encodeURIComponent(endIso)}`
    const modelUsd = `${tag}-usd`
    const modelEur = `${tag}-eur`
    const modelUnpriced = `${tag}-unpriced`

    const page = await createAuthedContext(browser)
    let viewerPage = null
    let userPage = null
    const state = {
      keyIds: [],
      budgetIds: [],
      instanceIds: [],
      accountNames: [],
      providers: [],
      fakeServers: []
    }
    const keys = {}
    const upstreamHits = []

    const checkApi = (label, res, expected) => {
      const allowed = Array.isArray(expected) ? expected : [expected]
      const ok = allowed.includes(res.status)
      check(`v311:${label}`, ok, `status=${res.status} ${ok ? '' : snippet(res.body)}`.trim())
      return ok
    }

    const getBudgets = async () => listOf(await api(page, '/api/config/quota/budgets'))

    const cleanup = async () => {
      const errors = []
      try {
        const budgets = await getBudgets()
        for (const row of budgets) {
          if (state.budgetIds.includes(Number(row.id)) || state.keyIds.includes(row.scopeId)) {
            const res = await api(page, `/api/config/quota/budgets/${row.id}`, { method: 'DELETE' })
            if (![200, 204, 404].includes(res.status)) errors.push(`budget:${row.id}:${res.status}`)
          }
        }
      } catch (error) {
        errors.push(`budgets:${error.message}`)
      }
      for (const provider of state.providers) {
        try {
          const prices = listOf(
            await api(page, `/api/config/cost/pricing?provider=${encodeURIComponent(provider)}`)
          )
          for (const price of prices) {
            if (price.provider !== provider) continue
            const res = await api(page, `/api/config/cost/pricing/${price.id}`, { method: 'DELETE' })
            if (![200, 204, 404].includes(res.status)) errors.push(`price:${price.id}:${res.status}`)
          }
        } catch (error) {
          errors.push(`pricing:${error.message}`)
        }
      }
      try {
        const instances = listOf(await api(page, '/api/config/instance/chat'))
        for (const instance of instances) {
          const id = instance.id ?? instance.instanceId
          const ours = state.instanceIds.includes(id) || String(instance.name || '').startsWith(tag)
          if (!ours || !id) continue
          const res = await api(page, `/api/config/instance/chat/${id}`, { method: 'DELETE' })
          if (![200, 204, 404].includes(res.status)) errors.push(`instance:${id}:${res.status}`)
        }
      } catch (error) {
        errors.push(`instances:${error.message}`)
      }
      for (const username of state.accountNames) {
        try {
          const res = await api(page, `/api/security/jwt/accounts/${encodeURIComponent(username)}`, {
            method: 'DELETE'
          })
          if (![200, 204, 404].includes(res.status)) errors.push(`account:${username}:${res.status}`)
        } catch (error) {
          errors.push(`account:${error.message}`)
        }
      }
      for (const keyId of state.keyIds) {
        try {
          const res = await api(page, `/api/auth/api-keys/${encodeURIComponent(keyId)}`, { method: 'DELETE' })
          if (![200, 204, 404].includes(res.status)) errors.push(`key:${keyId}:${res.status}`)
        } catch (error) {
          errors.push(`key:${error.message}`)
        }
      }
      for (const entry of state.fakeServers.splice(0)) {
        await stopFakeUpstream(entry).catch((error) => errors.push(`server:${entry.label}:${error.message}`))
      }
      check('v311:cleanup:ok', errors.length === 0, errors.slice(0, 6).join('; '))
    }

    try {
      // ───────────────────────────── 1. 准备隔离数据 ─────────────────────────────
      for (const [alias, suffix] of [
        ['uiKey', 'console'],
        ['okKey', 'ok'],
        ['warnKey', 'warn'],
        ['exceedKey', 'exceed']
      ]) {
        const res = await apiThrottled(page, '/api/auth/api-keys', {
          method: 'POST',
          body: { description: `${tag}-${suffix}`, rateLimitPerMinute: 120 }
        })
        const data = dataOf(res) || {}
        const keyId = data.keyId ?? data.id ?? null
        const keyValue = data.keyValue ?? null
        if (keyId) state.keyIds.push(keyId)
        keys[alias] = { keyId, keyValue }
        check(
          `v311:setup:key-${alias}`,
          res.status === 200 && !!keyId && !!keyValue,
          `status=${res.status} keyId=${keyId || ''} hasValue=${!!keyValue} ${res.status === 200 ? '' : snippet(res.body)}`
        )
      }
      if (Object.values(keys).some((item) => !item.keyId || !item.keyValue)) {
        throw new Error('API Key 准备失败，无法继续预算/报表/能力路由验证')
      }

      state.providers.push(tag)
      const prices = [
        {
          alias: 'usd',
          modelName: modelUsd,
          inputPerMillion: 10,
          outputPerMillion: 5,
          currency: 'USD'
        },
        {
          alias: 'eur',
          modelName: modelEur,
          inputPerMillion: 20,
          outputPerMillion: 40,
          currency: 'EUR'
        }
      ]
      for (const price of prices) {
        const res = await api(page, '/api/config/cost/pricing', {
          method: 'POST',
          body: {
            provider: tag,
            modelName: price.modelName,
            inputPerMillion: price.inputPerMillion,
            outputPerMillion: price.outputPerMillion,
            currency: price.currency,
            effectiveFrom: startIso
          }
        })
        checkApi(`setup:price-${price.alias}`, res, 200)
      }
      const priceList = listOf(
        await api(page, `/api/config/cost/pricing?provider=${encodeURIComponent(tag)}`)
      )
      check(
        'v311:setup:prices-listed',
        priceList.some((p) => p.modelName === modelUsd && p.currency === 'USD') &&
          priceList.some((p) => p.modelName === modelEur && p.currency === 'EUR'),
        snippet(priceList.map((p) => ({ id: p.id, modelName: p.modelName, currency: p.currency })))
      )

      // ───────────────────────────── 2. 成本报表（已定价/未定价） ─────────────────────────────
      const initialReport = dataOf(await api(page, reportWindowPath))
      check(
        'v311:report:initially-empty',
        initialReport &&
          Array.isArray(initialReport.byCurrency) &&
          initialReport.byCurrency.length === 0 &&
          initialReport.unpricedRequestCount === 0 &&
          initialReport.unpricedTotalTokens === 0,
        snippet(initialReport)
      )

      const usageRows = [
        {
          alias: 'report-usd',
          modelName: modelUsd,
          promptTokens: 100000,
          completionTokens: 200000,
          totalTokens: 300000
        },
        {
          alias: 'report-eur',
          modelName: modelEur,
          promptTokens: 100000,
          completionTokens: 50000,
          totalTokens: 150000,
          apiKeyId: keys.okKey.keyId
        },
        {
          alias: 'report-unpriced',
          modelName: modelUnpriced,
          promptTokens: 700,
          completionTokens: 30,
          totalTokens: 730,
          apiKeyId: keys.uiKey.keyId
        },
        {
          alias: 'budget-ok-usd',
          modelName: modelUsd,
          promptTokens: 200000,
          completionTokens: 0,
          totalTokens: 200000,
          apiKeyId: keys.okKey.keyId
        },
        {
          alias: 'budget-warn-usd',
          modelName: modelUsd,
          promptTokens: 800000,
          completionTokens: 0,
          totalTokens: 800000,
          apiKeyId: keys.warnKey.keyId
        },
        {
          alias: 'budget-exceed-usd',
          modelName: modelUsd,
          promptTokens: 1000000,
          completionTokens: 0,
          totalTokens: 1000000,
          apiKeyId: keys.exceedKey.keyId
        }
      ]
      for (const usage of usageRows) {
        const { alias, ...fields } = usage
        const res = await api(page, '/api/token-usage/record', {
          method: 'POST',
          body: {
            serviceType: 'chat',
            provider: tag,
            occurredAt: recordAt,
            isSuccess: true,
            ...fields
          }
        })
        checkApi(`seed:usage-${alias}`, res, 200)
      }

      const tightReportRes = await api(page, reportWindowPath)
      checkApi('report:window-response', tightReportRes, 200)
      const tightReport = dataOf(tightReportRes) || {}
      const tightByCurrency = new Map((tightReport.byCurrency || []).map((row) => [row.currency, row]))
      const usdRow = tightByCurrency.get('USD')
      const eurRow = tightByCurrency.get('EUR')
      check('v311:report:tight-currencies-exact', (tightReport.byCurrency || []).length === 2 && !!usdRow && !!eurRow, snippet(tightReport))
      check(
        'v311:report:usd-total',
        usdRow && closeEnough(usdRow.totalCost, 22),
        `USD=${usdRow?.totalCost} expected=22`
      )
      check(
        'v311:report:usd-counts',
        usdRow && usdRow.requestCount === 4 && usdRow.totalTokens === 2300000,
        `USD=${usdRow ? `${usdRow.requestCount}req/${usdRow.totalTokens}tok` : 'missing'}`
      )
      check(
        'v311:report:eur-total',
        eurRow && closeEnough(eurRow.totalCost, 4),
        `EUR=${eurRow?.totalCost} expected=4`
      )
      check(
        'v311:report:eur-counts',
        eurRow && eurRow.requestCount === 1 && eurRow.totalTokens === 150000,
        `EUR=${eurRow ? `${eurRow.requestCount}req/${eurRow.totalTokens}tok` : 'missing'}`
      )
      check(
        'v311:report:unpriced',
        tightReport.unpricedRequestCount === 1 && tightReport.unpricedTotalTokens === 730,
        `unpriced=${tightReport.unpricedRequestCount}req/${tightReport.unpricedTotalTokens}tok`
      )
      check('v311:report:global-view-not-truncated', tightReport.truncated === false, `truncated=${tightReport.truncated}`)

      // 页面展示与接口同源：以 UI 实际收到的 cost-report 为对照
      const reportResponsePromise = page.waitForResponse(
        (resp) => resp.request().method() === 'GET' && httpPath(resp.url()) === '/api/token-usage/cost-report' && resp.status() === 200,
        { timeout: 30000 }
      )
      await gotoApp(page, '/call-history/token-usage')
      const reportResponse = await reportResponsePromise
      const uiReport = (await reportResponse.json())?.data
      await page.locator('.page-skeleton').first().waitFor({ state: 'hidden', timeout: 15000 }).catch(() => {})
      const expectedCurrencies = (uiReport?.byCurrency || []).map((row) => row.currency).sort()
      const loadedCurrencies = await waitUntil(async () => {
        const txts = await page.locator('.cost-currency').allInnerTexts()
        return txts.length === expectedCurrencies.length ? true : false
      }, { timeout: 15000 })
      check(
        'v311:report:ui-currency-rows',
        loadedCurrencies && expectedCurrencies.length === 2 && expectedCurrencies[0] === 'EUR' && expectedCurrencies[1] === 'USD',
        `expected=${expectedCurrencies.join(',')}`
      )
      // 成本卡片的 .el-card 容器没有专属 class；直接以仅出现在四个成本报表列中的
      // .cost-amount 反选所属行，避免误取页面里其它表格。
      const uiCostRows = await page
        .locator('.el-table__body-wrapper tbody tr')
        .filter({ has: page.locator('.cost-amount') })
        .evaluateAll((trs) =>
        trs.map((tr) => {
          const cells = [...tr.querySelectorAll('td')].map((td) => (td.innerText || '').trim())
          return {
            currency: (tr.querySelector('.cost-currency')?.textContent || '').trim(),
            amount: (tr.querySelector('.cost-amount')?.textContent || '').trim(),
            cells
          }
        })
      )
      const uiCurrencySet = uiCostRows.map((row) => row.currency).sort()
      check(
        'v311:report:ui-currencies-exact',
        uiCostRows.length === expectedCurrencies.length && JSON.stringify(uiCurrencySet) === JSON.stringify(expectedCurrencies),
        `ui=${uiCurrencySet.join(',')} api=${expectedCurrencies.join(',')}`
      )
      for (const expected of uiReport?.byCurrency || []) {
        const uiRow = uiCostRows.find((row) => row.currency === expected.currency)
        check(
          `v311:report:ui-${expected.currency}-amount`,
          !!uiRow && closeEnough(numberFromDisplay(uiRow.amount), Number(expected.totalCost)),
          `ui=${uiRow?.amount} api=${expected.totalCost}`
        )
        const cellNums = uiRow ? uiRow.cells.slice(2).map(numberFromDisplay) : []
        check(
          `v311:report:ui-${expected.currency}-counts`,
          !!uiRow && cellNums.length >= 2 && cellNums[0] === expected.requestCount && cellNums[1] === expected.totalTokens,
          `uiCells=${uiRow?.cells.join('|')} api=${expected.requestCount}req/${expected.totalTokens}tok`
        )
      }
      const unpricedHint = page.locator('[data-testid="cost-unpriced-hint"]')
      const unpricedHintVisible = await unpricedHint.isVisible().catch(() => false)
      const unpricedHintText = compactText(await unpricedHint.innerText().catch(() => ''))
      check(
        'v311:report:ui-unpriced-hint',
        !!uiReport &&
          uiReport.unpricedRequestCount > 0 &&
          unpricedHintVisible &&
          unpricedHintText.includes(Number(uiReport.unpricedRequestCount).toLocaleString('en-US')) &&
          unpricedHintText.includes(Number(uiReport.unpricedTotalTokens).toLocaleString('en-US')),
        `visible=${unpricedHintVisible} text=${unpricedHintText} api=${uiReport?.unpricedRequestCount}/${uiReport?.unpricedTotalTokens}`
      )
      check(
        'v311:report:ui-no-truncated-hint-for-admin',
        (await page.locator('[data-testid="cost-truncated-hint"]').count()) === 0,
        `api.truncated=${uiReport?.truncated}`
      )

      // ───────────────────────────── 3. 预算状态（三档 + 无用量 + 多币种） ─────────────────────────────
      const budgetDefs = [
        {
          alias: 'okUsd',
          keyAlias: 'okKey',
          currency: 'USD',
          limitAmount: '10',
          spent: 2,
          remaining: 8,
          ratio: 0.2,
          percent: 20,
          level: 'OK',
          levelClass: 'level--ok'
        },
        {
          alias: 'okEur',
          keyAlias: 'okKey',
          currency: 'EUR',
          limitAmount: '10',
          spent: 4,
          remaining: 6,
          ratio: 0.4,
          percent: 40,
          level: 'OK',
          levelClass: 'level--ok'
        },
        {
          alias: 'warnUsd',
          keyAlias: 'warnKey',
          currency: 'USD',
          limitAmount: '10',
          spent: 8,
          remaining: 2,
          ratio: 0.8,
          percent: 80,
          level: 'WARNING',
          levelClass: 'level--warning'
        },
        {
          alias: 'exceedUsd',
          keyAlias: 'exceedKey',
          currency: 'USD',
          limitAmount: '10',
          spent: 10,
          remaining: 0,
          ratio: 1.0,
          percent: 100,
          level: 'EXCEEDED',
          levelClass: 'level--exceeded'
        },
        {
          alias: 'zeroEur',
          keyAlias: 'warnKey',
          currency: 'EUR',
          limitAmount: '3',
          spent: 0,
          remaining: 3,
          ratio: 0,
          percent: 0,
          level: 'OK',
          levelClass: 'level--ok'
        }
      ]

      for (const def of budgetDefs) {
        const res = await api(page, '/api/config/quota/budgets', {
          method: 'POST',
          body: {
            scopeType: 'API_KEY',
            scopeId: keys[def.keyAlias].keyId,
            period: 'DAILY',
            currency: def.currency,
            limitAmount: def.limitAmount,
            enabled: true
          }
        })
        const created = dataOf(res) || {}
        if (created.id !== undefined && created.id !== null) state.budgetIds.push(Number(created.id))
        def.id = created.id
        check(
          `v311:budget:create-${def.alias}`,
          res.status === 201 &&
            created.id !== undefined &&
            created.id !== null &&
            created.scopeType === 'API_KEY' &&
            created.scopeId === keys[def.keyAlias].keyId &&
            created.period === 'DAILY' &&
            created.currency === def.currency &&
            created.enabled === true &&
            closeEnough(created.limitAmount, Number(def.limitAmount)),
          `status=${res.status} ${snippet(created)}`
        )
      }
      if (budgetDefs.some((def) => def.id === undefined || def.id === null)) {
        throw new Error('预算创建失败，无法继续预算状态验证')
      }

      const statusRes = await api(page, '/api/monitoring/quota/budgets')
      checkApi('budget-status:list-response', statusRes, 200)
      const statuses = listOf(statusRes)
      const statusById = new Map(statuses.map((row) => [Number(row.budgetId), row]))
      for (const def of budgetDefs) {
        const row = statusById.get(Number(def.id))
        const keyId = keys[def.keyAlias].keyId
        const ok =
          !!row &&
          row.scopeType === 'API_KEY' &&
          row.scopeId === keyId &&
          row.period === 'DAILY' &&
          row.currency === def.currency &&
          row.enabled === true &&
          row.level === def.level &&
          closeEnough(row.spentAmount, def.spent) &&
          closeEnough(row.limitAmount, Number(def.limitAmount)) &&
          closeEnough(row.remainingAmount, def.remaining) &&
          closeEnough(row.utilizationRatio, def.ratio)
        check(
          `v311:budget-status:api-${def.alias}`,
          ok,
          row
            ? `${row.level} spent=${row.spentAmount} limit=${row.limitAmount} remaining=${row.remainingAmount} ratio=${row.utilizationRatio}`
            : 'missing'
        )
      }
      const singleStatus = await api(page, `/api/monitoring/quota/budgets/${budgetDefs[2].id}`)
      check(
        'v311:budget-status:single-api',
        singleStatus.status === 200 &&
          Number(dataOf(singleStatus)?.budgetId) === Number(budgetDefs[2].id) &&
          dataOf(singleStatus)?.level === 'WARNING',
        `status=${singleStatus.status} ${snippet(dataOf(singleStatus))}`
      )

      const statusUiResponse = page.waitForResponse(
        (resp) => resp.request().method() === 'GET' && httpPath(resp.url()) === '/api/monitoring/quota/budgets' && resp.status() === 200,
        { timeout: 30000 }
      )
      await gotoApp(page, '/monitoring/quota')
      await statusUiResponse
      await page.locator('.page-skeleton').first().waitFor({ state: 'hidden', timeout: 15000 }).catch(() => {})
      await page.locator('[data-testid="cost-budget-status"]').waitFor({ state: 'visible', timeout: 15000 })

      for (const def of budgetDefs) {
        const item = page.locator(`[data-testid="budget-status-item-${def.id}"]`).first()
        const visible = await item
          .waitFor({ state: 'visible', timeout: 15000 })
          .then(() => true)
          .catch(() => false)
        check(`v311:budget-status:ui-${def.alias}-visible`, visible, `budgetId=${def.id}`)
        if (!visible) continue
        const info = await item.evaluate((el) => {
          const clean = (value) => String(value ?? '').trim().replace(/\s+/g, ' ')
          const txt = (selector) => clean(el.querySelector(selector)?.textContent)
          return {
            dataLevel: el.getAttribute('data-level') || '',
            className: typeof el.className === 'string' ? el.className : '',
            text: clean(el.innerText),
            spent: txt('[data-testid="budget-spent"]'),
            limit: txt('[data-testid="budget-limit"]'),
            remaining: txt('[data-testid="budget-remaining"]'),
            utilization: txt('[data-testid="budget-utilization"]'),
            tagLevel: el.querySelector('.budget-level-tag')?.getAttribute('data-level') || '',
            tagText: txt('.budget-level-tag'),
            windowRange: txt('.budget-window-range'),
            evaluated: txt('.budget-evaluated')
          }
        })
        check(
          `v311:budget-status:ui-${def.alias}-level`,
          info.dataLevel === def.level &&
            info.className.includes(def.levelClass) &&
            info.tagLevel === def.level &&
            info.tagText.includes(def.level),
          `data-level=${info.dataLevel} class=${info.className} tag=${info.tagText}`
        )
        const amountsOk =
          info.spent.startsWith(`${def.currency} `) &&
          info.limit.startsWith(`${def.currency} `) &&
          info.remaining.startsWith(`${def.currency} `) &&
          closeEnough(numberFromDisplay(info.spent), def.spent) &&
          closeEnough(numberFromDisplay(info.limit), Number(def.limitAmount)) &&
          closeEnough(numberFromDisplay(info.remaining), def.remaining)
        check(
          `v311:budget-status:ui-${def.alias}-amounts`,
          amountsOk,
          `spent=${info.spent}; limit=${info.limit}; remaining=${info.remaining}`
        )
        check(
          `v311:budget-status:ui-${def.alias}-percent`,
          info.utilization.endsWith('%') && closeEnough(numberFromDisplay(info.utilization), def.percent),
          `utilization=${info.utilization} expected=${def.percent}%`
        )
        check(
          `v311:budget-status:ui-${def.alias}-meta`,
          info.text.includes(keys[def.keyAlias].keyId) &&
            info.text.includes(def.currency) &&
            info.windowRange.includes('~') &&
            info.evaluated.length > 0,
          `window=${info.windowRange} evaluated=${info.evaluated}`
        )
      }

      // ───────────────────────────── 4. 成本预算控制台 UI CRUD + 只读门控 ─────────────────────────────
      let budgetPosts = 0
      const countBudgetPost = (request) => {
        if (request.method() === 'POST' && httpPath(request.url()) === '/api/config/quota/budgets') budgetPosts += 1
      }
      page.on('request', countBudgetPost)

      const configUiResponse = page.waitForResponse(
        (resp) => resp.request().method() === 'GET' && httpPath(resp.url()) === '/api/config/quota/budgets' && resp.status() === 200,
        { timeout: 30000 }
      )
      await gotoApp(page, '/config/quota')
      await configUiResponse
      await page.locator('.page-skeleton').first().waitFor({ state: 'hidden', timeout: 15000 }).catch(() => {})
      const createButton = page.locator('[data-testid="budget-create"]')
      await createButton.waitFor({ state: 'visible', timeout: 15000 })
      check(
        'v311:budget-ui:admin-write-controls-visible',
        (await createButton.isVisible()) &&
          (await page.locator('[data-testid="budget-edit"]').first().isVisible().catch(() => false)),
        'ADMIN 可看到新建/行内编辑等写入口'
      )

      const getBudgetForm = () => page.locator('.el-drawer:visible').filter({ has: page.locator('[data-testid="budget-form"]') }).first()
      const drawerFieldInput = (drawer, testId) =>
        drawer.locator(`input[data-testid="${testId}"], [data-testid="${testId}"] input`).first()
      const saveButton = () => page.locator('[data-testid="budget-save"]:visible').first()

      // 4.1 空限额：前端应拦截且不发 POST
      await createButton.click()
      const mainDrawer = getBudgetForm()
      await mainDrawer.waitFor({ state: 'visible', timeout: 8000 })
      await page.waitForTimeout(300)
      const postsBeforeInvalid = budgetPosts
      await saveButton().click()
      const errorLocator = page.locator('[data-testid="budget-form-error"]:visible').first()
      const invalidErrorShown = await errorLocator
        .waitFor({ state: 'visible', timeout: 5000 })
        .then(() => true)
        .catch(() => false)
      const invalidErrorText = compactText(await errorLocator.innerText().catch(() => ''))
      await sleep(500)
      check(
        'v311:budget-ui:invalid-limit-blocked-client-side',
        // 页面语言跟随浏览器（本地 zh-CN / CI en-US），两套文案都接受；关键是错误可见且没有发出 POST。
        invalidErrorShown &&
          /(?:限额必须大于 0|Limit must be greater than 0)/.test(invalidErrorText) &&
          budgetPosts === postsBeforeInvalid,
        `error=${invalidErrorText} postsDelta=${budgetPosts - postsBeforeInvalid}`
      )
      check(
        'v311:budget-ui:default-form-hides-api-key-id',
        (await mainDrawer.locator('[data-testid="budget-scope-id"]:visible').count()) === 0,
        '默认 GLOBAL 不显示 API Key ID 输入框'
      )

      // 4.2 新建 API_KEY / MONTHLY / JPY / 5
      const scopeChosen = await selectOption(page, mainDrawer.locator('[data-testid="budget-scope-type"]'), /API Key/)
      const periodChosen = await selectOption(page, mainDrawer.locator('[data-testid="budget-period"]'), /按月|Monthly/)
      const currencyChosen = await selectOption(page, mainDrawer.locator('[data-testid="budget-currency"]'), /JPY/)
      check('v311:budget-ui:create-select-options', scopeChosen && periodChosen && currencyChosen, `scope=${scopeChosen} period=${periodChosen} currency=${currencyChosen}`)
      if (!scopeChosen || !periodChosen || !currencyChosen) throw new Error('预算表单下拉选不到目标选项')
      const scopeInput = drawerFieldInput(mainDrawer, 'budget-scope-id')
      await scopeInput.waitFor({ state: 'visible', timeout: 5000 })
      await scopeInput.fill(keys.uiKey.keyId)
      const limitInput = drawerFieldInput(mainDrawer, 'budget-limit')
      await limitInput.fill('5')
      const errorCleared = await waitUntil(async () => (await page.locator('[data-testid="budget-form-error"]:visible').count()) === 0, { timeout: 5000 })
      check('v311:budget-ui:form-error-cleared-after-edit', !!errorCleared, '')
      await saveButton().click()
      const createClosed = await page
        .locator('[data-testid="budget-form"]')
        .waitFor({ state: 'hidden', timeout: 15000 })
        .then(() => true)
        .catch(() => false)
      const createErrorText = compactText(await page.locator('[data-testid="budget-form-error"]:visible').first().innerText().catch(() => ''))
      check('v311:budget-ui:create-drawer-closed', createClosed, `error=${createErrorText} postsDelta=${budgetPosts - postsBeforeInvalid}`)
      if (!createClosed) throw new Error(`预算 UI 新建未成功：${createErrorText}`)

      const createdBudget = await waitUntil(async () => {
        const rows = await getBudgets()
        return rows.find(
          (row) =>
            row.scopeType === 'API_KEY' &&
            row.scopeId === keys.uiKey.keyId &&
            row.period === 'MONTHLY' &&
            row.currency === 'JPY'
        ) || null
      }, { timeout: 15000 })
      if (createdBudget?.id !== undefined && createdBudget?.id !== null) state.budgetIds.push(Number(createdBudget.id))
      check(
        'v311:budget-ui:created-budget-persisted',
        !!createdBudget &&
          closeEnough(createdBudget.limitAmount, 5) &&
          createdBudget.enabled === true &&
          budgetPosts === postsBeforeInvalid + 1,
        createdBudget ? snippet({ id: createdBudget.id, limit: createdBudget.limitAmount, enabled: createdBudget.enabled }) : 'missing'
      )
      if (!createdBudget) throw new Error('新建后 API 查询不到成本预算')
      const uiBudgetId = createdBudget.id

      const uiBudgetRow = () =>
        page.locator('.el-table__body-wrapper tbody tr').filter({ hasText: keys.uiKey.keyId }).filter({ hasText: 'JPY' }).first()
      const rowAppeared = await waitUntil(async () => (await uiBudgetRow().count()) > 0, { timeout: 10000 })
      check('v311:budget-ui:created-row-visible', !!rowAppeared, `scopeId=${keys.uiKey.keyId}`)

      // 4.3 编辑回填 5 → 7.5
      await uiBudgetRow().locator('[data-testid="budget-edit"]').click()
      const editDrawer = getBudgetForm()
      await editDrawer.waitFor({ state: 'visible', timeout: 8000 })
      const editLimitInput = drawerFieldInput(editDrawer, 'budget-limit')
      const prefill = await editLimitInput.inputValue()
      check('v311:budget-ui:edit-prefill', Number(prefill) === 5, `limitValue=${prefill}`)
      await editLimitInput.fill('7.5')
      await saveButton().click()
      const editClosed = await page
        .locator('[data-testid="budget-form"]')
        .waitFor({ state: 'hidden', timeout: 15000 })
        .then(() => true)
        .catch(() => false)
      const editError = compactText(await page.locator('[data-testid="budget-form-error"]:visible').first().innerText().catch(() => ''))
      check('v311:budget-ui:edit-drawer-closed', editClosed, `error=${editError}`)
      if (!editClosed) throw new Error(`预算 UI 编辑未成功：${editError}`)
      const updatedBudget = await waitUntil(async () => {
        const row = (await getBudgets()).find((item) => Number(item.id) === Number(uiBudgetId))
        return row && closeEnough(row.limitAmount, 7.5) ? row : null
      }, { timeout: 15000 })
      check('v311:budget-ui:edit-persisted', !!updatedBudget, updatedBudget ? `limit=${updatedBudget.limitAmount}` : 'limit not updated')
      const rowShowsUpdated = await waitUntil(async () => {
        const text = compactText(await uiBudgetRow().innerText().catch(() => ''))
        return text.includes('7.5') ? text : null
      }, { timeout: 10000 })
      check('v311:budget-ui:edit-reflected-in-table', !!rowShowsUpdated, rowShowsUpdated ? 'row shows 7.5' : 'row does not show 7.5')

      // 4.4 停用 / 启用
      await uiBudgetRow().locator('[data-testid="budget-toggle"]').click()
      const disabledRow = await waitUntil(async () => {
        const row = (await getBudgets()).find((item) => Number(item.id) === Number(uiBudgetId))
        return row && row.enabled === false ? row : null
      }, { timeout: 15000 })
      check('v311:budget-ui:toggle-disable-persisted', !!disabledRow, disabledRow ? 'enabled=false' : 'enabled still true')
      if (!disabledRow) throw new Error('预算 UI 停用未持久化')
      await waitUntil(async () => {
        const text = compactText(await uiBudgetRow().innerText().catch(() => ''))
        return /已停用|Disabled/.test(text)
      }, { timeout: 10000 })
      await uiBudgetRow().locator('[data-testid="budget-toggle"]').click()
      const reenabledRow = await waitUntil(async () => {
        const row = (await getBudgets()).find((item) => Number(item.id) === Number(uiBudgetId))
        return row && row.enabled === true ? row : null
      }, { timeout: 15000 })
      check('v311:budget-ui:toggle-enable-persisted', !!reenabledRow, reenabledRow ? 'enabled=true' : 'enabled still false')
      if (!reenabledRow) throw new Error('预算 UI 重新启用未持久化')

      // 4.5 VIEWER 只读：同一份数据可读，但所有写按钮不可见，直接写 API 仍 403
      const viewerName = uniq('e2e311-viewer')
      const viewerPass = 'E2eB311!Passw0rd'
      const viewerCreated = await api(page, '/api/security/jwt/accounts', {
        method: 'POST',
        body: { username: viewerName, password: viewerPass, roles: ['VIEWER'], enabled: true }
      })
      if (viewerCreated.status === 200) state.accountNames.push(viewerName)
      checkApi('budget-ui:create-viewer-account', viewerCreated, 200)
      if (viewerCreated.status !== 200) throw new Error('VIEWER 账号创建失败')
      viewerPage = await createAuthedContextAs(browser, viewerName, viewerPass)
      const viewerListResponse = viewerPage.waitForResponse(
        (resp) => resp.request().method() === 'GET' && httpPath(resp.url()) === '/api/config/quota/budgets' && resp.status() === 200,
        { timeout: 30000 }
      )
      await gotoApp(viewerPage, '/config/quota')
      await viewerListResponse
      await viewerPage.locator('.page-skeleton').first().waitFor({ state: 'hidden', timeout: 15000 }).catch(() => {})
      const viewerRowVisible = await waitUntil(async () => {
        const bodyText = await viewerPage.locator('.layout-main').innerText().catch(() => '')
        return bodyText.includes(keys.uiKey.keyId) && bodyText.includes('JPY')
      }, { timeout: 15000 })
      check('v311:budget-ui:viewer-sees-same-budget-row', !!viewerRowVisible, `keyId=${keys.uiKey.keyId}`)
      const viewerWriteCounts = {}
      for (const id of ['budget-create', 'budget-edit', 'budget-toggle', 'budget-delete']) {
        viewerWriteCounts[id] = await viewerPage.locator(`[data-testid="${id}"]`).count()
      }
      check(
        'v311:budget-ui:viewer-has-no-write-controls',
        Object.values(viewerWriteCounts).every((n) => n === 0),
        JSON.stringify(viewerWriteCounts)
      )
      const adminControlsStillVisible = (await createButton.isVisible()) && (await page.locator('[data-testid="budget-edit"]').first().isVisible().catch(() => false))
      check(
        'v311:budget-ui:admin-controls-still-visible',
        adminControlsStillVisible,
        '与 VIEWER 的同一组选择器成对反空转'
      )
      const viewerGet = await api(viewerPage, '/api/config/quota/budgets')
      check(
        'v311:budget-ui:viewer-api-read',
        viewerGet.status === 200 && listOf(viewerGet).some((row) => Number(row.id) === Number(uiBudgetId)),
        `status=${viewerGet.status}`
      )
      const budgetCountBeforeViewerWrite = (await getBudgets()).length
      const viewerWrite = await api(viewerPage, '/api/config/quota/budgets', {
        method: 'POST',
        body: { scopeType: 'GLOBAL', scopeId: '*', period: 'DAILY', currency: 'USD', limitAmount: '1', enabled: true }
      })
      const budgetCountAfterViewerWrite = (await getBudgets()).length
      check(
        'v311:budget-ui:viewer-api-write-forbidden',
        viewerWrite.status === 403 && budgetCountAfterViewerWrite === budgetCountBeforeViewerWrite,
        `status=${viewerWrite.status} count=${budgetCountBeforeViewerWrite}->${budgetCountAfterViewerWrite}`
      )
      await viewerPage.close()
      viewerPage = null

      // 4.6 删除（ConfirmAction popconfirm）
      await uiBudgetRow().locator('[data-testid="budget-delete"]').click()
      const confirmLayer = await waitConfirmLayer(page, 6000)
      check('v311:budget-ui:delete-confirm-layer', confirmLayer.kind === 'popconfirm', `kind=${confirmLayer.kind}`)
      if (confirmLayer.kind) await clickConfirmInLayer(page, confirmLayer, /删除|Delete/)
      const deletedFromApi = await waitUntil(async () => {
        const rows = await getBudgets()
        return !rows.some((row) => Number(row.id) === Number(uiBudgetId))
      }, { timeout: 15000 })
      check('v311:budget-ui:delete-persisted', !!deletedFromApi, `budgetId=${uiBudgetId}`)
      const rowGone = await waitUntil(async () => {
        const text = await page.locator('.layout-main').innerText().catch(() => '')
        return !text.includes(keys.uiKey.keyId)
      }, { timeout: 10000 })
      check('v311:budget-ui:delete-row-removed', !!rowGone, `keyId=${keys.uiKey.keyId}`)
      page.off('request', countBudgetPost)

      // ───────────────────────────── 5. 能力感知路由（真实网关 + 本地假上游） ─────────────────────────────
      const capModels = {
        capA: {
          name: `${tag}-cap-a`,
          instances: [
            { label: 'okA', weight: 1, tags: { 'capability.tools': 'true' } },
            { label: 'noA', weight: 5, tags: { 'capability.tools': 'false' } }
          ]
        },
        capB: {
          name: `${tag}-cap-b`,
          instances: [
            { label: 'unknownB', weight: 1, tags: {} },
            { label: 'noB2', weight: 5, tags: { 'capability.tools': 'false' } }
          ]
        },
        capC: {
          name: `${tag}-cap-c`,
          instances: [{ label: 'denyC', weight: 1, tags: { 'capability.tools': 'false' } }]
        }
      }
      const fakeByLabel = new Map()
      for (const model of Object.values(capModels)) {
        for (const instance of model.instances) {
          const entry = await startFakeUpstream(instance.label, upstreamHits)
          state.fakeServers.push(entry)
          fakeByLabel.set(instance.label, entry)
        }
      }

      let allInstancesCreated = true
      for (const [modelKey, model] of Object.entries(capModels)) {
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
                adapter: 'normal',
                tags: instance.tags,
                headers: {}
              }
            })
            if ([200, 201].includes(last.status)) {
              createdId = dataOf(last)?.instanceId ?? dataOf(last)?.id ?? null
              break
            }
            // dev 环境连续创建实例时偶发配置版本唯一键冲突（500 保存配置版本失败）；给版本号递增留出间隔后重试
            if (last.status === 500 && /保存配置版本失败/.test(JSON.stringify(last.body || ''))) {
              await sleep(400 * (attempt + 1))
              continue
            }
            break
          }
          if (createdId !== null && createdId !== undefined) state.instanceIds.push(createdId)
          check(
            `v311:capability:create-instance-${modelKey}-${instance.label}`,
            [200, 201].includes(last?.status) && !!createdId,
            `status=${last?.status} instanceId=${createdId ?? ''} ${snippet(last?.body)}`
          )
          if (![200, 201].includes(last?.status) || !createdId) allInstancesCreated = false
        }
      }
      if (!allInstancesCreated) throw new Error('能力路由测试实例创建失败，无法继续')

      const expectedInstances = Object.values(capModels).reduce((sum, model) => sum + model.instances.length, 0)
      let healthy = false
      let lastHealth = ''
      for (let attempt = 0; attempt < 60; attempt += 1) {
        const listRes = await api(page, '/api/config/instance/chat')
        const all = listOf(listRes)
        const mine = all.filter((instance) => String(instance.name || '').startsWith(tag))
        lastHealth = mine.map((instance) => `${instance.baseUrl}:${instance.healthStatus}`).join(' | ')
        if (
          mine.length === expectedInstances &&
          mine.every((instance) => instance.healthStatus === 'HEALTHY')
        ) {
          healthy = true
          break
        }
        await sleep(2000)
      }
      check('v311:capability:instances-healthy', healthy, lastHealth.slice(0, 400))
      if (!healthy) throw new Error('假上游实例未在预期时间内变为 HEALTHY')

      const chat = async (model, withTools) => {
        const requestBody = {
          model,
          messages: [{ role: 'user', content: 'hi' }],
          stream: false,
          ...(withTools
            ? {
                tools: [
                  {
                    type: 'function',
                    function: {
                      name: 'weather',
                      description: 'get weather',
                      parameters: { type: 'object', properties: { city: { type: 'string' } } }
                    }
                  }
                ]
              }
            : {})
        }
        const res = await fetch(`${new URL(BASE).origin}/v1/chat/completions`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-API-Key': keys.uiKey.keyValue },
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
      const chatHits = (label) =>
        upstreamHits.filter((hit) => hit.label === label && hit.method === 'POST' && hit.path === '/v1/chat/completions').length

      // A：声明支持的实例与声明不支持的实例并存 → 普通请求可命中任一个，tools 只命中支持者
      const capA = capModels.capA.name
      const plainA = await chat(capA, false)
      check(
        'v311:capability:plain-request-unaffected-by-capability',
        plainA.status === 200 && /^from-(okA|noA)$/.test(contentOf(plainA)),
        `status=${plainA.status} content=${contentOf(plainA)}`
      )
      const beforeOkA = chatHits('okA')
      const beforeNoA = chatHits('noA')
      const toolsA = []
      for (let i = 0; i < 3; i += 1) toolsA.push(await chat(capA, true))
      check(
        'v311:capability:tools-all-route-to-supporting-instance',
        toolsA.every((result) => result.status === 200 && contentOf(result) === 'from-okA'),
        toolsA.map((result) => `${result.status}:${contentOf(result)}`).join(' | ')
      )
      check(
        'v311:capability:excluded-instance-zero-chat-requests',
        chatHits('okA') === beforeOkA + 3 && chatHits('noA') === beforeNoA,
        `okA ${beforeOkA}->${chatHits('okA')} noA ${beforeNoA}->${chatHits('noA')}`
      )

      // B：未知能力（tags 无 capability.tools）默认 ALLOW，不被过滤误杀
      const capB = capModels.capB.name
      const toolsB = []
      for (let i = 0; i < 3; i += 1) toolsB.push(await chat(capB, true))
      check(
        'v311:capability:unknown-default-allowed',
        toolsB.every((result) => result.status === 200 && contentOf(result) === 'from-unknownB'),
        toolsB.map((result) => `${result.status}:${contentOf(result)}`).join(' | ')
      )
      check(
        'v311:capability:unknown-model-excluded-instance-zero-requests',
        chatHits('unknownB') === 3 && chatHits('noB2') === 0,
        `unknownB=${chatHits('unknownB')} noB2=${chatHits('noB2')}`
      )

      // C：唯一实例显式不支持 → 普通请求照常；tools 无候选 503 且被排除实例零请求
      const capC = capModels.capC.name
      const plainC = await chat(capC, false)
      check(
        'v311:capability:plain-request-with-only-false-instance-ok',
        plainC.status === 200 && contentOf(plainC) === 'from-denyC',
        `status=${plainC.status} content=${contentOf(plainC)}`
      )
      const denyBefore = chatHits('denyC')
      const toolsC = await chat(capC, true)
      const denyAfter = chatHits('denyC')
      const toolsCMessage = toolsC.json?.error?.message ?? toolsC.json?.message ?? toolsC.text
      check(
        'v311:capability:no-candidate-503-contract',
        toolsC.status === 503 &&
          toolsCMessage.includes('No available instances supporting required capabilities [tools]') &&
          toolsCMessage.includes('excluded by capability metadata: 1'),
        `status=${toolsC.status} body=${snippet(toolsC.text)}`
      )
      check(
        'v311:capability:no-candidate-excluded-instance-zero-requests',
        denyBefore === 1 && denyAfter === 1,
        `denyC chat calls ${denyBefore}->${denyAfter}`
      )

      // ───────────────────────────── 6. self-only 20,000 行上限与 truncated 口径 ─────────────────────────────
      const truncName = uniq('e2e311-trunc')
      const truncCreated = await api(page, '/api/security/jwt/accounts', {
        method: 'POST',
        body: { username: truncName, password: viewerPass, roles: ['USER'], enabled: true }
      })
      if (truncCreated.status === 200) state.accountNames.push(truncName)
      checkApi('truncation:create-user-account', truncCreated, 200)
      if (truncCreated.status !== 200) throw new Error('USER 截断对照账号创建失败')

      const totalTruncRows = 20001
      const batchSize = 500
      const oldTime = localIso(new Date(now.getTime() - 120 * 1000))
      const recentTime = localIso(new Date(now.getTime() - 5 * 1000))
      const truncModel = 'e2e-trunc-unpriced'
      let truncSeedOk = true
      let truncSeedError = ''
      const seedStarted = Date.now()
      for (let start = 0; start < totalTruncRows; start += batchSize) {
        const size = Math.min(batchSize, totalTruncRows - start)
        const batch = Array.from({ length: size }, (_, offset) => {
          const row = start + offset
          return {
            serviceType: 'chat',
            modelName: truncModel,
            provider: truncModel,
            promptTokens: 0,
            completionTokens: 0,
            totalTokens: row === 0 ? 999 : 1,
            isSuccess: true,
            userId: truncName,
            occurredAt: row === 0 ? oldTime : recentTime
          }
        })
        const res = await api(page, '/api/token-usage/record/batch', { method: 'POST', body: batch })
        if (res.status !== 200) {
          truncSeedOk = false
          truncSeedError = `batch@${start} status=${res.status} ${snippet(res.body)}`
          break
        }
      }
      check(
        'v311:truncation:seed-20001-rows',
        truncSeedOk,
        truncSeedOk ? `rows=${totalTruncRows} batches=${Math.ceil(totalTruncRows / batchSize)} ms=${Date.now() - seedStarted}` : truncSeedError
      )
      if (!truncSeedOk) throw new Error(`截断数据写入失败：${truncSeedError}`)

      // 管理员全局视角不过 20000 行上限（与 USER 对照）
      const adminAfterTrunc = dataOf(await api(page, '/api/token-usage/cost-report'))
      check(
        'v311:truncation:admin-global-report-not-truncated',
        adminAfterTrunc?.truncated === false && adminAfterTrunc?.unpricedRequestCount >= 20001,
        `admin truncated=${adminAfterTrunc?.truncated} unpriced=${adminAfterTrunc?.unpricedRequestCount}`
      )

      userPage = await createAuthedContextAs(browser, truncName, viewerPass)
      const userReportRes = await api(userPage, '/api/token-usage/cost-report')
      const userReport = dataOf(userReportRes)
      check(
        'v311:truncation:self-only-report-truncated',
        userReportRes.status === 200 &&
          userReport?.truncated === true &&
          userReport?.unpricedRequestCount === 20000 &&
          userReport?.unpricedTotalTokens === 20000 &&
          Array.isArray(userReport?.byCurrency) &&
          userReport.byCurrency.length === 0,
        `status=${userReportRes.status} data=${snippet(userReport)}`
      )

      const userUiReportResponse = userPage.waitForResponse(
        (resp) => resp.request().method() === 'GET' && httpPath(resp.url()) === '/api/token-usage/cost-report' && resp.status() === 200,
        { timeout: 30000 }
      )
      await gotoApp(userPage, '/call-history/token-usage')
      const userUiReport = (await (await userUiReportResponse).json())?.data
      await userPage.locator('.page-skeleton').first().waitFor({ state: 'hidden', timeout: 15000 }).catch(() => {})
      const truncatedHint = userPage.locator('[data-testid="cost-truncated-hint"]')
      const truncatedHintShown = await truncatedHint.waitFor({ state: 'visible', timeout: 15000 }).then(() => true).catch(() => false)
      check(
        'v311:truncation:self-only-ui-show-truncated-hint',
        truncatedHintShown && userUiReport?.truncated === true,
        `visible=${truncatedHintShown} uiApiTruncated=${userUiReport?.truncated}`
      )
      const userUnpricedVisible = await userPage.locator('[data-testid="cost-unpriced-hint"]').isVisible().catch(() => false)
      const userUnpricedText = compactText(await userPage.locator('[data-testid="cost-unpriced-hint"]').innerText().catch(() => ''))
      check(
        'v311:truncation:self-only-ui-unpriced-aggregate',
        userUnpricedVisible && userUnpricedText.includes('20,000') && userUnpricedText.includes('20,000'),
        `visible=${userUnpricedVisible} text=${userUnpricedText}`
      )
      check(
        'v311:truncation:self-only-ui-empty-cost-state',
        (await userPage.locator('.cost-amount').count()) === 0,
        `costRows=${await userPage.locator('.cost-amount').count()}`
      )
      await userPage.close()
      userPage = null
    } finally {
      await cleanup()
      await viewerPage?.close().catch(() => {})
      await userPage?.close().catch(() => {})
      await page.close().catch(() => {})
    }
  }
}
