/**
 * v3.13 业务指标分析 E2E（#2162）
 *
 * 跑在真实 dev 后端上，用 admin API 造隔离数据：
 *  - 临时定价（provider/model 均为本次 tag），经 /api/token-usage/record 写入 token 用量；
 *  - 当前窗口两条（admin 100 token / USER 30 token），上一等长窗口一条（admin 50 token）；
 *  - 验证 catalog / summary（含成本与派生成本）/ timeseries（含逐桶对比）/ breakdown 的
 *    管理员全局口径、USER self-only 口径、保留期裁剪、空桶与参数错误；
 *  - 再用 USER 账号打开控制台业务指标页，确认页面能连上后端完成三个查询。
 *
 * 设计约束：
 *  - 模型名、provider、账号均带唯一 tag；记录本身无删除 API，用量行留库，定价与账号在 finally 清理；
 *  - 时间窗口对齐整点并落在过去，保证小时桶数量确定（当前与基线各 2 桶，索引对齐）。
 */
import {
  USER,
  api,
  createAuthedContext,
  createAuthedContextAs,
  gotoApp,
  uniq
} from '../harness.mjs'

const HOUR = 60 * 60 * 1000
const DAY = 24 * HOUR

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

function httpPath(url) {
  try {
    return new URL(url).pathname
  } catch {
    return ''
  }
}

export default {
  id: 'v313-business-metrics',
  name: 'v3.13 业务指标分析 API 与控制台页面（#2162）',
  suite: 'v313',
  order: 313,

  async run({ browser, check }) {
    const tag = uniq('e2e313bm')
    const model = `${tag}-model`
    const now = new Date()
    // to = 当前整点（不晚于 now，因此不会被 now 裁剪）；当前窗口 [to-2h, to)，基线窗口 [to-4h, to-2h)
    const to = new Date(Math.floor(now.getTime() / HOUR) * HOUR)
    const from = new Date(to.getTime() - 2 * HOUR)
    const fromIso = localIso(from)
    const toIso = localIso(to)
    const baseFromIso = localIso(new Date(from.getTime() - 2 * HOUR))
    const priceEffectiveFrom = localIso(new Date(from.getTime() - 4 * HOUR))

    const adminUser = USER
    const viewerName = uniq('e2e313-user')
    const viewerPass = 'E2eB313!Passw0rd'
    const windowQuery = `from=${encodeURIComponent(fromIso)}&to=${encodeURIComponent(toIso)}`
    const modelFilter = `filter=${encodeURIComponent(`model:${model}`)}`

    const page = await createAuthedContext(browser)
    let viewerPage = null
    let priceId = null
    let viewerCreated = false

    const checkApi = (label, res, expected) => {
      const allowed = Array.isArray(expected) ? expected : [expected]
      const ok = allowed.includes(res.status)
      check(`v313:${label}`, ok, `status=${res.status} ${ok ? '' : snippet(res.body)}`.trim())
      return ok
    }

    const cleanup = async () => {
      const errors = []
      try {
        const listed = listOf(await api(page, `/api/config/cost/pricing?provider=${encodeURIComponent(tag)}`))
        for (const price of listed) {
          const id = price.id ?? priceId
          if (!id) continue
          const res = await api(page, `/api/config/cost/pricing/${id}`, { method: 'DELETE' })
          if (![200, 204, 404].includes(res.status)) errors.push(`price:${id}:${res.status}`)
        }
      } catch (error) {
        errors.push(`pricing:${error.message}`)
      }
      if (viewerCreated) {
        try {
          const res = await api(page, `/api/security/jwt/accounts/${encodeURIComponent(viewerName)}`, {
            method: 'DELETE'
          })
          if (![200, 204, 404].includes(res.status)) errors.push(`account:${res.status}`)
        } catch (error) {
          errors.push(`account:${error.message}`)
        }
      }
      check('v313:cleanup:ok', errors.length === 0, errors.slice(0, 6).join('; '))
    }

    try {
      // ───────────────────────────── 1. 隔离数据准备 ─────────────────────────────
      const priceRes = await api(page, '/api/config/cost/pricing', {
        method: 'POST',
        body: {
          provider: tag,
          modelName: model,
          inputPerMillion: 10,
          outputPerMillion: 5,
          currency: 'USD',
          effectiveFrom: priceEffectiveFrom
        }
      })
      priceId = dataOf(priceRes)?.id ?? null
      if (!checkApi('setup:price', priceRes, 200)) throw new Error('定价创建失败，无法继续')

      const seedRecord = async (label, fields) => {
        const res = await api(page, '/api/token-usage/record', {
          method: 'POST',
          body: {
            serviceType: 'chat',
            provider: tag,
            modelName: model,
            isSuccess: true,
            ...fields
          }
        })
        checkApi(`seed:${label}`, res, 200)
        return res
      }

      // 当前窗口：admin 100 token（第 1 桶），USER 记录 30 token（第 2 桶）
      await seedRecord('current-admin', {
        occurredAt: localIso(new Date(from.getTime() + 10 * 60 * 1000)),
        promptTokens: 60,
        completionTokens: 40,
        totalTokens: 100,
        userId: adminUser
      })
      // 基线窗口（上一等长窗口）：admin 50 token（基线第 1 桶）
      await seedRecord('baseline-admin', {
        occurredAt: localIso(new Date(from.getTime() - 2 * HOUR + 10 * 60 * 1000)),
        promptTokens: 30,
        completionTokens: 20,
        totalTokens: 50,
        userId: adminUser
      })
      await seedRecord('current-viewer', {
        occurredAt: localIso(new Date(from.getTime() + 70 * 60 * 1000)),
        promptTokens: 20,
        completionTokens: 10,
        totalTokens: 30,
        userId: viewerName
      })

      const viewerCreatedRes = await api(page, '/api/security/jwt/accounts', {
        method: 'POST',
        body: { username: viewerName, password: viewerPass, roles: ['USER'], enabled: true }
      })
      if (viewerCreatedRes.status === 200) viewerCreated = true
      if (!checkApi('viewer:account', viewerCreatedRes, 200)) throw new Error('USER 账号创建失败')

      // ───────────────────────────── 2. catalog 目录 ─────────────────────────────
      const catalogRes = await api(page, '/api/monitoring/business-metrics/catalog')
      const catalogItems = listOf(catalogRes)
      const catalogKeys = catalogItems.map((item) => item.key)
      check(
        'v313:catalog',
        catalogRes.status === 200 &&
          catalogItems.length === 11 &&
          catalogKeys.includes('total_tokens') &&
          catalogKeys.includes('cost_per_1k_tokens') &&
          catalogItems
            .filter((item) => ['cost_amount', 'cost_per_request', 'cost_per_1k_tokens'].includes(item.key))
            .every((item) => item.requiresCurrency === true) &&
          catalogItems
            .filter((item) => ['cost_per_request', 'cost_per_1k_tokens'].includes(item.key))
            .every((item) => item.derived === true),
        `status=${catalogRes.status} items=${catalogItems.length}`
      )

      // ───────────────────────────── 3. summary：管理员全局口径 ─────────────────────────────
      const summaryPath =
        `/api/monitoring/business-metrics/summary?metrics=total_tokens,prompt_tokens,cost_amount,cost_per_request,cost_per_1k_tokens` +
        `&${windowQuery}&${modelFilter}&currency=USD&compare=prev_period`
      const summaryRes = await api(page, summaryPath)
      const summary = dataOf(summaryRes) || {}
      const m = summary.metrics || {}
      check(
        'v313:summary:total-tokens',
        summaryRes.status === 200 &&
          m.total_tokens?.value === 130 &&
          m.total_tokens?.sampleCount === 2 &&
          m.total_tokens?.unit === 'tokens',
        `status=${summaryRes.status} total=${snippet(m.total_tokens)}`
      )
      check(
        'v313:summary:prompt-tokens',
        m.prompt_tokens?.value === 80 && m.prompt_tokens?.sampleCount === 2,
        snippet(m.prompt_tokens)
      )
      // 成本：当前 60/40 → 0.0008 USD；20/10 → 0.00025 USD；合计 0.00105
      check(
        'v313:summary:cost-amount',
        closeEnough(m.cost_amount?.value, 0.00105) && summary.currency === 'USD' && m.cost_amount?.sampleCount === 2,
        `cost=${snippet(m.cost_amount)} currency=${summary.currency}`
      )
      check(
        'v313:summary:cost-per-request',
        closeEnough(m.cost_per_request?.value, 0.000525),
        snippet(m.cost_per_request)
      )
      check(
        'v313:summary:cost-per-1k-tokens',
        closeEnough(m.cost_per_1k_tokens?.value, 0.00807692, 1e-8),
        snippet(m.cost_per_1k_tokens)
      )
      const compare = summary.comparison || {}
      const cmpTotal = compare.metrics?.total_tokens || {}
      check(
        'v313:summary:compare-baseline',
        compare.compare === 'prev_period' &&
          cmpTotal.baseline?.value === 50 &&
          closeEnough(cmpTotal.changePct, 160.0) &&
          compare.range?.effectiveFrom === baseFromIso &&
          compare.range?.effectiveTo === fromIso,
        `baseline=${snippet(cmpTotal.baseline)} changePct=${cmpTotal.changePct} range=${snippet(compare.range)}`
      )
      check(
        'v313:summary:compare-flags',
        summary.baselineClamped === false && summary.baselineUnavailable === false,
        `clamped=${summary.baselineClamped} unavailable=${summary.baselineUnavailable}`
      )

      // ───────────────────────────── 4. timeseries：逐桶对比与空桶 ─────────────────────────────
      const tsPath =
        `/api/monitoring/business-metrics/timeseries?metrics=total_tokens&${windowQuery}&${modelFilter}` +
        `&bucket=hour&compare=prev_period`
      const tsRes = await api(page, tsPath)
      const ts = dataOf(tsRes) || {}
      const points = ts.series?.total_tokens || []
      check(
        'v313:timeseries:shape',
        tsRes.status === 200 && ts.bucket === 'hour' && points.length === 2,
        `status=${tsRes.status} bucket=${ts.bucket} points=${points.length}`
      )
      check(
        'v313:timeseries:values',
        points[0]?.value === 100 &&
          points[0]?.sampleCount === 1 &&
          points[1]?.value === 30 &&
          points[1]?.sampleCount === 1,
        snippet(points.map((p) => ({ value: p.value, sampleCount: p.sampleCount })))
      )
      check(
        'v313:timeseries:baseline',
        points[0]?.baselineValue === 50 &&
          closeEnough(points[0]?.changePct, 100.0) &&
          points[1]?.baselineValue == null &&
          points[1]?.changePct == null,
        `p0=${snippet({ baselineValue: points[0]?.baselineValue, changePct: points[0]?.changePct })} p1=${snippet({ baselineValue: points[1]?.baselineValue, changePct: points[1]?.changePct })}`
      )

      // 空指标过滤：窗口内没有数据行时仍返回全部桶，值显式 null、样本数 0
      const emptyTsRes = await api(
        page,
        `/api/monitoring/business-metrics/timeseries?metrics=total_tokens&${windowQuery}` +
          `&filter=${encodeURIComponent(`model:${model}-absent`)}&bucket=hour`
      )
      const emptyPoints = dataOf(emptyTsRes)?.series?.total_tokens || []
      check(
        'v313:timeseries:empty-buckets',
        emptyTsRes.status === 200 &&
          emptyPoints.length === 2 &&
          emptyPoints.every((p) => p.value == null && p.sampleCount === 0),
        `status=${emptyTsRes.status} points=${snippet(emptyPoints.map((p) => ({ value: p.value, sampleCount: p.sampleCount })))}`
      )

      // ───────────────────────────── 5. breakdown：管理员全局按 userId 分组 ─────────────────────────────
      const breakdownPath =
        `/api/monitoring/business-metrics/breakdown?metrics=total_tokens&groupBy=userId&${windowQuery}&${modelFilter}`
      const breakdownRes = await api(page, breakdownPath)
      const breakdown = dataOf(breakdownRes) || {}
      const rows = breakdown.rows || []
      check(
        'v313:breakdown:rows',
        breakdownRes.status === 200 &&
          breakdown.totalElements === 2 &&
          rows.length === 2 &&
          rows[0]?.key === adminUser &&
          rows[0]?.values?.total_tokens?.value === 100 &&
          rows[1]?.key === viewerName &&
          rows[1]?.values?.total_tokens?.value === 30,
        `status=${breakdownRes.status} rows=${snippet(rows.map((r) => ({ key: r.key, value: r.values?.total_tokens?.value })))}`
      )

      // ───────────────────────────── 6. USER self-only 范围 ─────────────────────────────
      viewerPage = await createAuthedContextAs(browser, viewerName, viewerPass)
      const selfRes = await api(
        viewerPage,
        `/api/monitoring/business-metrics/summary?metrics=total_tokens&${windowQuery}&${modelFilter}&compare=prev_period`
      )
      const selfData = dataOf(selfRes) || {}
      check(
        'v313:viewer:summary-self',
        selfRes.status === 200 &&
          selfData.metrics?.total_tokens?.value === 30 &&
          selfData.metrics?.total_tokens?.sampleCount === 1,
        `status=${selfRes.status} metrics=${snippet(selfData.metrics)}`
      )
      const selfCmp = selfData.comparison?.metrics?.total_tokens
      check(
        'v313:viewer:compare-null-baseline',
        selfData.comparison?.compare === 'prev_period' &&
          selfCmp?.baseline?.sampleCount === 0 &&
          selfCmp?.baseline?.value == null &&
          selfCmp?.changePct == null &&
          selfData.baselineUnavailable === false,
        `status=${selfRes.status} comparison=${snippet(selfData.comparison)}`
      )
      const selfBreakdownRes = await api(viewerPage, breakdownPath)
      const selfRows = dataOf(selfBreakdownRes)?.rows || []
      check(
        'v313:viewer:breakdown-self',
        selfBreakdownRes.status === 200 &&
          selfRows.length === 1 &&
          selfRows[0]?.key === viewerName &&
          selfRows[0]?.values?.total_tokens?.value === 30,
        `status=${selfBreakdownRes.status} rows=${snippet(selfRows.map((r) => ({ key: r.key, value: r.values?.total_tokens?.value })))}`
      )

      // ───────────────────────────── 7. 控制台页面可连通 ─────────────────────────────
      const summaryWait = viewerPage.waitForResponse(
        (resp) =>
          resp.request().method() === 'GET' &&
          httpPath(resp.url()) === '/api/monitoring/business-metrics/summary' &&
          resp.status() === 200,
        { timeout: 30000 }
      )
      const timeseriesWait = viewerPage.waitForResponse(
        (resp) =>
          resp.request().method() === 'GET' &&
          httpPath(resp.url()) === '/api/monitoring/business-metrics/timeseries' &&
          resp.status() === 200,
        { timeout: 30000 }
      )
      const breakdownWait = viewerPage.waitForResponse(
        (resp) =>
          resp.request().method() === 'GET' &&
          httpPath(resp.url()) === '/api/monitoring/business-metrics/breakdown' &&
          resp.status() === 200,
        { timeout: 30000 }
      )
      await gotoApp(viewerPage, '/monitoring/business-metrics')
      const [summaryResp, timeseriesResp, breakdownResp] = await Promise.all([
        summaryWait,
        timeseriesWait,
        breakdownWait
      ])
      await viewerPage.locator('.page-skeleton').first().waitFor({ state: 'hidden', timeout: 15000 }).catch(() => {})
      const mainText = (await viewerPage.locator('.layout-main').innerText().catch(() => '')).replace(/\s+/g, ' ')
      const hasTitle = mainText.includes('业务指标分析') || mainText.includes('Business Metrics')
      const hasLoadError =
        mainText.includes('业务指标加载失败') || mainText.includes('Failed to load business metrics')
      check(
        'v313:viewer:ui-loads',
        summaryResp.status() === 200 &&
          timeseriesResp.status() === 200 &&
          breakdownResp.status() === 200 &&
          hasTitle &&
          !hasLoadError,
        `summary=${summaryResp.status()} timeseries=${timeseriesResp.status()} breakdown=${breakdownResp.status()} text=${snippet(mainText)}`
      )

      // ───────────────────────────── 8. 裁剪与参数错误 ─────────────────────────────
      const clampFrom = localIso(new Date(now.getTime() - 40 * DAY))
      const clampTo = localIso(new Date(now.getTime() - 1 * DAY))
      const clampRes = await api(
        page,
        `/api/monitoring/business-metrics/summary?metrics=request_count&from=${encodeURIComponent(clampFrom)}&to=${encodeURIComponent(clampTo)}`
      )
      const clampRange = dataOf(clampRes)?.range || {}
      check(
        'v313:clamp:call-history-retention',
        clampRes.status === 200 &&
          clampRange.clamped === true &&
          clampRange.from === clampFrom &&
          clampRange.effectiveFrom !== clampFrom,
        `status=${clampRes.status} range=${snippet(clampRange)}`
      )

      const noCurrency = await api(
        page,
        `/api/monitoring/business-metrics/summary?metrics=cost_amount&${windowQuery}`
      )
      check(
        'v313:negative:cost-requires-currency',
        noCurrency.status === 400,
        `status=${noCurrency.status} ${snippet(noCurrency.body)}`
      )
      const badCompare = await api(
        page,
        `/api/monitoring/business-metrics/summary?metrics=total_tokens&${windowQuery}&compare=month_over_month`
      )
      check(
        'v313:negative:invalid-compare',
        badCompare.status === 400,
        `status=${badCompare.status} ${snippet(badCompare.body)}`
      )
      const tooLongHour = await api(
        page,
        `/api/monitoring/business-metrics/timeseries?metrics=total_tokens&from=${encodeURIComponent(
          localIso(new Date(now.getTime() - 8 * DAY))
        )}&to=${encodeURIComponent(localIso(now))}&bucket=hour`
      )
      check(
        'v313:negative:hour-span',
        tooLongHour.status === 400,
        `status=${tooLongHour.status} ${snippet(tooLongHour.body)}`
      )
    } finally {
      await cleanup()
      await viewerPage?.close().catch(() => {})
      await page.close().catch(() => {})
    }
  }
}
