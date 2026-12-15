import { describe, expect, it } from 'vitest'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * 审计页/黑名单页的源码级回归守卫。
 *
 * #1851 时间控件不能再下发空格格式的 LocalDateTime；
 * #1852 审计页「禁止用户」会写永不被消费的 DEVICE 类型，已移除；
 * #1854 黑名单页过滤框 userId 后端并不支持，已移除。
 */
const frontendRoot = ((): string => {
  const cwd = process.cwd()
  if (existsSync(join(cwd, 'src', 'views'))) {
    return cwd
  }
  return join(cwd, 'frontend')
})()

const auditSource = readFileSync(join(frontendRoot, 'src', 'views', 'security', 'AuditLogManagement.vue'), 'utf8')
const blacklistSource = readFileSync(
  join(frontendRoot, 'src', 'views', 'security', 'BlacklistManagement.vue'),
  'utf8'
)
const dashboardSource = readFileSync(join(frontendRoot, 'src', 'views', 'Dashboard.vue'), 'utf8')

describe('审计页 UI 回归守卫', () => {
  it('#1851 日期控件与快捷时间都下发带 T 的 ISO 本地时间', () => {
    const valueFormatMatches = auditSource.match(/value-format="YYYY-MM-DDTHH:mm:ss"/g) ?? []
    expect(valueFormatMatches.length).toBe(2)
    expect(auditSource).not.toContain('toISOString().slice(0, 19)')
    expect(auditSource).toContain('toLocalAuditDateTime')
  })

  it('#1852 审计页不再提供 USER 黑名单菜单，也不写 DEVICE 类型', () => {
    expect(auditSource).not.toContain('command="USER"')
    expect(auditSource).not.toContain("'DEVICE'")
    expect(auditSource).toContain("blacklistType: 'IP'")
  })

  it('#1853 导出走分页收集 helper，不再传 size=10000', () => {
    expect(auditSource).toContain('collectAuditEvents')
    expect(auditSource).not.toContain('10000')
  })

  it('#1854 黑名单页不再渲染或下发后端不支持的 userId 过滤字段', () => {
    expect(blacklistSource).not.toContain('filterForm.userId')
  })

  it('#1855 治理链区块按失败标记显示错误占位，而不是全 0 健康值', () => {
    expect(dashboardSource).toContain('governanceLoadFailed')
    expect(dashboardSource).toContain('governanceErrors.rules')
    expect(dashboardSource).toContain('governanceErrors.rateLimit')
    expect(dashboardSource).toContain('governanceErrors.circuitBreaker')
    expect(dashboardSource).toContain('governanceErrors.loadBalancing')
    expect(dashboardSource).toContain('dashboard.governanceSectionUnavailable')
  })

  it('#1884 异常摘要区块同样按失败标记显示错误占位，而不是绿色空态', () => {
    expect(dashboardSource).toContain('governanceErrors.exceptions')
    const errorBranch = dashboardSource.indexOf('governanceErrors.exceptions')
    const tableBranch = dashboardSource.indexOf('recentExceptions.length > 0', errorBranch)
    expect(errorBranch).toBeGreaterThan(-1)
    expect(tableBranch).toBeGreaterThan(errorBranch)
  })
})
