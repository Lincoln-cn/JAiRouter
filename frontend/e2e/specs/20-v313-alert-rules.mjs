/**
 * v3.13 自定义告警规则 E2E（#2167）
 *
 * 跑在真实 dev 后端上，用 admin API 驱动规则生命周期：
 *  - 创建 TOKEN_TOTAL LT 30 的 MODEL 范围规则（模型名带唯一 tag 隔离样本），初始停用；
 *  - 启用规则 → 造 15 token 样本 → 等下一轮评估 → 断言状态 FIRING、历史记录 FIRING、
 *    全局历史可查、控制台页面可加载并展示该规则；
 *  - 再追加 45 token 样本（累计 60，不再满足 LT 30）→ 下一轮评估后状态 RESOLVED、
 *    历史记录 RESOLVED（reason=recovered）；
 *  - 停用规则 → 删除规则（历史保留，按规则还能查到历史）；
 *  - 校验负例：ERROR_RATE 阈值越界 400、历史 eventType 非法 400。
 *
 * 设计约束：
 *  - 评估调度间隔为默认 30 秒，最多等待约 80 秒一轮；windowSeconds 取 86400 秒，
 *    避免等待期间样本滑出时间窗；
 *  - token_usage 行没有删除 API，唯一 tag 的模型样本留在库中；规则在 finally 中兜底删除。
 */
import {
  USER,
  api,
  createAuthedContext,
  gotoApp,
  uniq
} from '../harness.mjs'

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const pad = (n) => String(n).padStart(2, '0')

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

function rowsOf(res) {
  const data = dataOf(res)
  if (Array.isArray(data)) return data
  if (Array.isArray(data?.content)) return data.content
  return []
}

function httpPath(url) {
  try {
    return new URL(url).pathname
  } catch {
    return ''
  }
}

export default {
  id: 'v313-alert-rules',
  name: 'v3.13 自定义告警规则创建/启用/评估/历史/停用（#2167）',
  suite: 'v313',
  order: 314,

  async run({ browser, check }) {
    const tag = uniq('e2e313rule')
    const ruleName = `E2E 告警规则 ${tag}`
    const model = `${tag}-model`
    const page = await createAuthedContext(browser)
    let ruleId = null
    let cleanupDone = false

    const checkApi = (label, res, expected) => {
      const allowed = Array.isArray(expected) ? expected : [expected]
      const ok = allowed.includes(res.status)
      check(`v313:rule:${label}`, ok, `status=${res.status} ${ok ? '' : snippet(res.body)}`.trim())
      return ok
    }

    const detail = async () => dataOf(await api(page, `/api/monitoring/alert-rules/${ruleId}`)) || {}

    const waitForDetail = async (predicate, timeoutMs = 85000) => {
      const deadline = Date.now() + timeoutMs
      let last = null
      while (Date.now() < deadline) {
        last = await detail()
        if (predicate(last)) return { ok: true, detail: last }
        await sleep(2000)
      }
      return { ok: false, detail: last }
    }

    const seedTokens = async (label, totalTokens) => {
      const promptTokens = Math.floor(totalTokens * 0.6)
      const res = await api(page, '/api/token-usage/record', {
        method: 'POST',
        body: {
          serviceType: 'chat',
          provider: tag,
          modelName: model,
          occurredAt: localIso(new Date(Date.now() - 10000)),
          isSuccess: true,
          promptTokens,
          completionTokens: totalTokens - promptTokens,
          totalTokens,
          userId: USER
        }
      })
      return { res, ok: checkApi(`seed:${label}`, res, 200) }
    }

    const historyOf = async (eventType) => {
      const qs = eventType
        ? `?eventType=${encodeURIComponent(eventType)}&page=0&size=20`
        : '?page=0&size=20'
      const res = await api(page, `/api/monitoring/alert-rules/${ruleId}/history${qs}`)
      return { res, rows: rowsOf(res) }
    }

    const cleanup = async () => {
      if (cleanupDone) return
      cleanupDone = true
      const errors = []
      if (ruleId != null) {
        try {
          const res = await api(page, `/api/monitoring/alert-rules/${ruleId}`, { method: 'DELETE' })
          if (![200, 404].includes(res.status)) errors.push(`rule:${res.status}`)
        } catch (error) {
          errors.push(`rule:${error.message}`)
        }
      }
      check('v313:rule:cleanup:ok', errors.length === 0, errors.slice(0, 6).join('; '))
    }

    try {
      // ───────────────────────── 1. 初始样本与指标目录 ─────────────────────────
      const seed1 = await seedTokens('initial', 15)
      if (!seed1.ok) throw new Error('初始 token 样本写入失败')

      const catalogRes = await api(page, '/api/monitoring/alert-rules/metrics')
      const catalog = rowsOf(catalogRes)
      const catalogKeys = catalog.map((item) => item.key)
      check(
        'v313:rule:metrics-catalog',
        catalogRes.status === 200 &&
          catalog.length === 5 &&
          ['REQUEST_COUNT', 'ERROR_RATE', 'LATENCY_AVG_MS', 'TOKEN_TOTAL', 'COST_AMOUNT'].every((key) =>
            catalogKeys.includes(key)
          ) &&
          catalog.filter((item) => item.key === 'COST_AMOUNT').every((item) => item.requiresCurrency === true),
        `status=${catalogRes.status} keys=${snippet(catalogKeys)}`
      )

      // ───────────────────────── 2. 创建与启用规则 ─────────────────────────
      const createRes = await api(page, '/api/monitoring/alert-rules', {
        method: 'POST',
        body: {
          name: ruleName,
          description: 'E2E 自定义告警规则生命周期校验',
          metric: 'TOKEN_TOTAL',
          operator: 'LT',
          threshold: 30,
          windowSeconds: 86400,
          forSeconds: 0,
          severity: 'WARNING',
          scopeType: 'MODEL',
          scopeValue: model,
          cooldownSeconds: 0
        }
      })
      ruleId = dataOf(createRes)?.id ?? null
      const created = dataOf(createRes) || {}
      check(
        'v313:rule:create',
        createRes.status === 201 &&
          ruleId != null &&
          created.enabled === false &&
          created.metric === 'TOKEN_TOTAL' &&
          created.operator === 'LT' &&
          created.scopeType === 'MODEL' &&
          created.scopeValue === model,
        `status=${createRes.status} body=${snippet(dataOf(createRes))}`
      )
      if (ruleId == null) throw new Error('告警规则创建失败，无法继续')

      const filteredRes = await api(
        page,
        `/api/monitoring/alert-rules?keyword=${encodeURIComponent(tag)}&page=0&size=20`
      )
      const filtered = rowsOf(filteredRes)
      check(
        'v313:rule:list-filter',
        filteredRes.status === 200 &&
          filtered.length === 1 &&
          filtered[0].id === ruleId &&
          filtered[0].name === ruleName,
        `status=${filteredRes.status} rows=${snippet(filtered.map((r) => ({ id: r.id, name: r.name })))}`
      )

      const enableRes = await api(page, `/api/monitoring/alert-rules/${ruleId}/enable`, { method: 'POST' })
      checkApi('enable', enableRes, 200)
      check(
        'v313:rule:enable-flag',
        dataOf(enableRes)?.enabled === true,
        `enabled=${dataOf(enableRes)?.enabled}`
      )

      // ───────────────────────── 3. 等评估进入 FIRING ─────────────────────────
      const firingWait = await waitForDetail((d) => d.state === 'FIRING' && d.enabled === true)
      check(
        'v313:rule:state-firing',
        firingWait.ok && Number(firingWait.detail?.lastValue) === 15,
        `state=${firingWait.detail?.state} lastValue=${firingWait.detail?.lastValue}`
      )

      const firingHistory = await historyOf('FIRING')
      const firingRow = firingHistory.rows.find((row) => row.ruleId === ruleId && row.eventType === 'FIRING')
      check(
        'v313:rule:history-firing',
        firingHistory.res.status === 200 &&
          Boolean(firingRow) &&
          Number(firingRow.metricValue) === 15 &&
          firingRow.reason == null &&
          firingRow.metric === 'TOKEN_TOTAL' &&
          firingRow.operator === 'LT' &&
          Number(firingRow.threshold) === 30 &&
          firingRow.severity === 'WARNING' &&
          firingRow.scopeType === 'MODEL' &&
          firingRow.scopeValue === model,
        `status=${firingHistory.res.status} row=${snippet(firingRow)}`
      )

      const globalHistoryRes = await api(page, '/api/monitoring/alert-rules/history?page=0&size=50')
      const globalRows = rowsOf(globalHistoryRes)
      check(
        'v313:rule:global-history',
        globalHistoryRes.status === 200 &&
          globalRows.some((row) => row.ruleId === ruleId && row.eventType === 'FIRING'),
        `status=${globalHistoryRes.status} total=${dataOf(globalHistoryRes)?.totalElements}`
      )

      // ───────────────────────── 4. 控制台页面加载 ─────────────────────────
      const listWait = page.waitForResponse(
        (resp) =>
          resp.request().method() === 'GET' &&
          httpPath(resp.url()) === '/api/monitoring/alert-rules' &&
          resp.status() === 200,
        { timeout: 30000 }
      )
      const catalogWait = page.waitForResponse(
        (resp) =>
          resp.request().method() === 'GET' &&
          httpPath(resp.url()) === '/api/monitoring/alert-rules/metrics' &&
          resp.status() === 200,
        { timeout: 30000 }
      )
      await gotoApp(page, '/monitoring/alert-rules')
      const [listResp, catalogResp] = await Promise.all([listWait, catalogWait])
      await page.locator('.page-skeleton').first().waitFor({ state: 'hidden', timeout: 15000 }).catch(() => {})
      const mainText = (await page.locator('.layout-main').innerText().catch(() => '')).replace(/\s+/g, ' ')
      const hasTitle = mainText.includes('告警规则') || mainText.includes('Alert Rules')
      const hasRule = mainText.includes(ruleName)
      const hasLoadError =
        mainText.includes('告警规则加载失败') || mainText.includes('Failed to load alert rules')
      check(
        'v313:rule:ui-loads',
        listResp.status() === 200 && catalogResp.status() === 200 && hasTitle && hasRule && !hasLoadError,
        `list=${listResp.status()} catalog=${catalogResp.status()} text=${snippet(mainText)}`
      )

      // ───────────────────────── 5. 追加样本恢复 → RESOLVED ─────────────────────────
      const seed2 = await seedTokens('recovery', 45)
      if (!seed2.ok) throw new Error('恢复 token 样本写入失败')

      const resolvedWait = await waitForDetail((d) => d.state === 'RESOLVED')
      check(
        'v313:rule:state-resolved',
        resolvedWait.ok && Number(resolvedWait.detail?.lastValue) === 60,
        `state=${resolvedWait.detail?.state} lastValue=${resolvedWait.detail?.lastValue}`
      )

      const resolvedHistory = await historyOf('RESOLVED')
      const resolvedRow = resolvedHistory.rows.find(
        (row) => row.ruleId === ruleId && row.eventType === 'RESOLVED'
      )
      check(
        'v313:rule:history-resolved',
        resolvedHistory.res.status === 200 &&
          Boolean(resolvedRow) &&
          Number(resolvedRow.metricValue) === 60 &&
          resolvedRow.reason === 'recovered',
        `status=${resolvedHistory.res.status} row=${snippet(resolvedRow)}`
      )

      // ───────────────────────── 6. 停用与删除（历史保留） ─────────────────────────
      const disableRes = await api(page, `/api/monitoring/alert-rules/${ruleId}/disable`, { method: 'POST' })
      checkApi('disable', disableRes, 200)
      const disabledDetail = await detail()
      check(
        'v313:rule:disabled',
        disabledDetail.enabled === false && disabledDetail.state === 'RESOLVED',
        `enabled=${disabledDetail.enabled} state=${disabledDetail.state}`
      )

      const deleteRes = await api(page, `/api/monitoring/alert-rules/${ruleId}`, { method: 'DELETE' })
      checkApi('delete', deleteRes, 200)
      const afterDelete = await api(page, `/api/monitoring/alert-rules/${ruleId}`)
      checkApi('deleted-not-found', afterDelete, 404)

      const keptHistory = await historyOf(null)
      check(
        'v313:rule:history-kept-after-delete',
        keptHistory.res.status === 200 &&
          keptHistory.rows.some((row) => row.eventType === 'FIRING') &&
          keptHistory.rows.some((row) => row.eventType === 'RESOLVED'),
        `status=${keptHistory.res.status} rows=${keptHistory.rows.length}`
      )

      // ───────────────────────── 7. 负例 ─────────────────────────
      const badThreshold = await api(page, '/api/monitoring/alert-rules', {
        method: 'POST',
        body: {
          name: `E2E 非法阈值 ${tag}`,
          metric: 'ERROR_RATE',
          operator: 'GT',
          threshold: 101,
          severity: 'WARNING',
          scopeType: 'GLOBAL'
        }
      })
      checkApi('negative:error-rate-threshold', badThreshold, 400)

      const badEventType = await api(
        page,
        '/api/monitoring/alert-rules/history?eventType=FAILED&page=0&size=20'
      )
      checkApi('negative:history-event-type', badEventType, 400)
    } finally {
      await cleanup()
      await page.close().catch(() => {})
    }
  }
}
