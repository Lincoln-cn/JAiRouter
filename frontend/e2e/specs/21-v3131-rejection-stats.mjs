/**
 * v3.13.1 限流拒绝统计 E2E（#2180）
 *
 * 跑在真实 dev 后端上：
 *  - admin 创建 rateLimitPerMinute=1 的 API Key，连续两次 POST /v1/chat/completions，
 *    第二次命中 API_KEY_MINUTE_LIMIT 返回 429（分钟限流判定早于选路，无需实例就绪）；
 *  - 等待异步批量落库后，验证 summary / timeseries / breakdown 的全局口径与过滤；
 *  - 负例：未知过滤键、缺 groupBy、跨度过长、非法 bucket 均 400；
 *  - 临时 USER 账号验证 self-only 范围看不到 admin 的 API Key 事件。
 */
import {
  BASE,
  api,
  apiThrottled,
  createAuthedContext,
  createAuthedContextAs,
  uniq
} from '../harness.mjs'

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const pad = (n) => String(n).padStart(2, '0')
const DAY = 24 * 60 * 60 * 1000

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

export default {
  id: 'v3131-rejection-stats',
  name: 'v3.13.1 限流拒绝统计 API（#2180）',
  suite: 'v313',
  order: 315,

  async run({ browser, check }) {
    const tag = uniq('e2e313r')
    const keyDescription = `${tag}-key`
    const viewerName = uniq('e2e313r-user')
    const viewerPass = 'E2eB313R!Passw0rd'
    const origin = new URL(BASE).origin

    const page = await createAuthedContext(browser)
    let viewerPage = null
    let keyId = null
    let keyValue = null
    let viewerCreated = false

    const checkApi = (label, res, expected) => {
      const allowed = Array.isArray(expected) ? expected : [expected]
      const ok = allowed.includes(res.status)
      check(`v3131:${label}`, ok, `status=${res.status} ${ok ? '' : snippet(res.body)}`.trim())
      return ok
    }

    const cleanup = async () => {
      const errors = []
      if (keyId) {
        try {
          const res = await apiThrottled(page, `/api/auth/api-keys/${encodeURIComponent(keyId)}`, {
            method: 'DELETE'
          })
          if (![200, 204, 404].includes(res.status)) errors.push(`key:${res.status}`)
        } catch (error) {
          errors.push(`key:${error.message}`)
        }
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
      check('v3131:cleanup', errors.length === 0, errors.slice(0, 6).join('; '))
    }

    const postChat = async (apiKey) =>
      page.evaluate(
        async ({ url, key, body }) => {
          const res = await fetch(url, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'X-API-Key': key },
            body: JSON.stringify(body)
          })
          const text = await res.text()
          return { status: res.status, text: text.slice(0, 1200) }
        },
        {
          url: `${origin}/v1/chat/completions`,
          key: apiKey,
          body: {
            model: `${tag}-model`,
            messages: [{ role: 'user', content: 'ping' }],
            stream: false
          }
        }
      )

    try {
      // ───────────────────────────── 1. 创建 rateLimitPerMinute=1 的 API Key ─────────────────────────────
      const keyRes = await apiThrottled(page, '/api/auth/api-keys', {
        method: 'POST',
        body: { description: keyDescription, rateLimitPerMinute: 1 }
      })
      const keyData = dataOf(keyRes) || {}
      keyId = keyData.keyId ?? keyData.id ?? null
      keyValue = keyData.keyValue ?? null
      if (!checkApi('key:create', keyRes, 200) || !keyId || !keyValue) {
        throw new Error('API Key 准备失败，无法继续限流拒绝统计 E2E')
      }

      // ───────────────────────────── 2. 两次对话请求：第二次命中分钟限流 429 ─────────────────────────────
      const first = await postChat(keyValue)
      check(
        'v3131:first-request:not-429',
        first.status !== 429,
        `status=${first.status} ${snippet(first.text)}`
      )
      const second = await postChat(keyValue)
      check(
        'v3131:second-request:429',
        second.status === 429,
        `status=${second.status} ${snippet(second.text)}`
      )
      check(
        'v3131:second-request:error-code',
        second.text.includes('RATE_LIMITED_API_KEY'),
        snippet(second.text)
      )
      const apiKeyFilter = `filter=${encodeURIComponent(`apiKeyId:${keyId}`)}`

      // ───────────────────────────── 3. 等待异步批量写入落库 ─────────────────────────────
      let summaryRes = null
      let summary = {}
      for (let attempt = 0; attempt < 25; attempt++) {
        summaryRes = await api(page, `/api/monitoring/rejection-stats/summary?${apiKeyFilter}`)
        summary = dataOf(summaryRes) || {}
        if (summaryRes.status === 200 && (Number(summary.total) || 0) >= 1) break
        await sleep(1000)
      }
      check(
        'v3131:summary:total',
        summaryRes?.status === 200 && summary.total >= 1,
        `status=${summaryRes?.status} summary=${snippet(summary)}`
      )
      check(
        'v3131:summary:by-reason',
        (summary.byReason?.API_KEY_MINUTE_LIMIT ?? 0) >= 1,
        snippet(summary.byReason)
      )
      const meta = bodyOf(summaryRes)?.meta || {}
      check(
        'v3131:summary:meta',
        !!meta.timezone && !!meta.serverTimezone && !!meta.generatedAt,
        snippet(meta)
      )

      // ───────────────────────────── 4. timeseries 求和 = summary.total ─────────────────────────────
      const tsRes = await api(page, `/api/monitoring/rejection-stats/timeseries?${apiKeyFilter}&bucket=hour`)
      const ts = dataOf(tsRes) || {}
      const points = Array.isArray(ts.points) ? ts.points : []
      const tsTotal = points.reduce((sum, p) => sum + (Number(p.count) || 0), 0)
      check(
        'v3131:timeseries:sum',
        tsRes.status === 200 &&
          points.length > 0 &&
          tsTotal === summary.total &&
          points.every((p) => Number.isFinite(Number(p.count)) && Number(p.count) >= 0),
        `status=${tsRes.status} points=${points.length} sum=${tsTotal} total=${summary.total}`
      )

      // ───────────────────────────── 5. breakdown 按 reason 分组 ─────────────────────────────
      const bdRes = await api(page, `/api/monitoring/rejection-stats/breakdown?groupBy=reason&${apiKeyFilter}`)
      const bd = dataOf(bdRes) || {}
      const bdRow = (bd.rows || []).find((r) => r.key === 'API_KEY_MINUTE_LIMIT')
      check(
        'v3131:breakdown:reason',
        bdRes.status === 200 &&
          !!bdRow &&
          bdRow.count >= 1 &&
          bd.totalElements >= 1 &&
          Array.isArray(bd.rows),
        `status=${bdRes.status} rows=${snippet(bd.rows)}`
      )

      // ───────────────────────────── 6. 参数错误负例 ─────────────────────────────
      const badFilter = await api(
        page,
        `/api/monitoring/rejection-stats/summary?filter=${encodeURIComponent('bogus:x')}`
      )
      check(
        'v3131:negative:bad-filter',
        badFilter.status === 400,
        `status=${badFilter.status} ${snippet(badFilter.body)}`
      )
      const noGroup = await api(page, '/api/monitoring/rejection-stats/breakdown')
      check(
        'v3131:negative:missing-group-by',
        noGroup.status === 400,
        `status=${noGroup.status} ${snippet(noGroup.body)}`
      )
      const tooWideFrom = localIso(new Date(Date.now() - 31 * DAY))
      const tooWide = await api(
        page,
        `/api/monitoring/rejection-stats/summary?from=${encodeURIComponent(tooWideFrom)}`
      )
      check(
        'v3131:negative:span',
        tooWide.status === 400,
        `status=${tooWide.status} ${snippet(tooWide.body)}`
      )
      const badBucket = await api(page, '/api/monitoring/rejection-stats/timeseries?bucket=week')
      check(
        'v3131:negative:bad-bucket',
        badBucket.status === 400,
        `status=${badBucket.status} ${snippet(badBucket.body)}`
      )

      // ───────────────────────────── 7. USER self-only 范围隔离 ─────────────────────────────
      const viewerCreatedRes = await api(page, '/api/security/jwt/accounts', {
        method: 'POST',
        body: { username: viewerName, password: viewerPass, roles: ['USER'], enabled: true }
      })
      if (viewerCreatedRes.status === 200) viewerCreated = true
      if (!checkApi('viewer:account', viewerCreatedRes, 200)) throw new Error('USER 账号创建失败')
      viewerPage = await createAuthedContextAs(browser, viewerName, viewerPass)

      const selfRes = await api(viewerPage, `/api/monitoring/rejection-stats/summary?${apiKeyFilter}`)
      const selfSummary = dataOf(selfRes) || {}
      check(
        'v3131:viewer:summary-self',
        selfRes.status === 200 &&
          selfSummary.total === 0 &&
          (selfSummary.byReason?.API_KEY_MINUTE_LIMIT ?? -1) === 0,
        `status=${selfRes.status} summary=${snippet(selfSummary)}`
      )
      const selfAllRes = await api(viewerPage, '/api/monitoring/rejection-stats/summary')
      const selfAll = dataOf(selfAllRes) || {}
      check(
        'v3131:viewer:summary-self-all',
        selfAllRes.status === 200 && selfAll.total === 0,
        `status=${selfAllRes.status} total=${selfAll.total}`
      )
      const selfBdRes = await api(viewerPage, '/api/monitoring/rejection-stats/breakdown?groupBy=reason')
      const selfBd = dataOf(selfBdRes) || {}
      check(
        'v3131:viewer:breakdown-self-empty',
        selfBdRes.status === 200 && selfBd.totalElements === 0,
        `status=${selfBdRes.status} totalElements=${selfBd.totalElements} rows=${snippet(selfBd.rows)}`
      )
    } finally {
      await cleanup()
      await viewerPage?.close().catch(() => {})
      await page.close().catch(() => {})
    }
  }
}
