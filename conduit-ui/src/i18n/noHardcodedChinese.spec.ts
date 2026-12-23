/**
 * 中文守护测试（国际化 A spec 2.1 第 8 条）：src 下非测试的 .vue / .ts 去掉注释后不得出现中文，界面文字一律放进词条。
 * 豁免：测试文件（*.spec.ts、*TestData.ts、src/test/**）、中文词条 src/locales/zh-CN.ts、语言自称 src/i18n/languages.ts。
 * 迁移期间尚未改造的文件列在 PENDING，逐批移出；清单内的文件必须仍含中文（防止迁移完忘了移出）。
 * 另禁止直接调用 ElMessageBox.confirm（含 ElMessageBox['confirm']、解构出的 confirm、全局 $confirm），统一用 utils/confirm.ts 的
 * confirmAction（按当前语言补齐按钮文字等统一选项）；尚未迁移的调用方同样在 PENDING 内。
 * 「中文」按中日韩统一表意文字加全角标点与全角字符计（与 locales.spec 的英文检查同一范围）。
 */
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative, resolve, sep } from 'node:path'
import ts from 'typescript'
import { describe, expect, it } from 'vitest'

const ROOT = resolve(__dirname, '../..')
const SRC = join(ROOT, 'src')
const CJK = /[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/

/** 直接调用 ElMessageBox.confirm 的各种写法 */
const DIRECT_CONFIRM =
  /ElMessageBox\s*(?:\.\s*confirm\b|\[\s*['"`]confirm['"`]\s*\])|\{[^}]*\bconfirm\b[^}]*\}\s*=\s*ElMessageBox\b|\$confirm\b/

/** 永久豁免的非测试文件 */
const EXEMPT = new Set(['src/locales/zh-CN.ts', 'src/i18n/languages.ts'])

/** 允许直接调用 ElMessageBox.confirm 的文件（统一封装本身，Task 10 创建） */
const CONFIRM_ALLOWED = new Set(['src/utils/confirm.ts'])

/** 待迁移文件（仍含写死的中文），各后续任务迁移后移出，最后一批完成时清空 */
const PENDING = new Set<string>([
  'src/api/exports.ts',
  'src/api/reports.ts',
  'src/components/AppearancePanel.vue',
  'src/components/AuthorizationDialog.vue',
  'src/components/BatchProgress.vue',
  'src/components/CommandPanel.vue',
  'src/components/ConnectionDialog.vue',
  'src/components/ConstraintFields.vue',
  'src/components/CredentialPanel.vue',
  'src/components/DeviceFirmwarePanel.vue',
  'src/components/DeviceImportDialog.vue',
  'src/components/DeviceInfoCard.vue',
  'src/components/FilterBar.vue',
  'src/components/FirmwarePackagesPanel.vue',
  'src/components/FirmwareUploadDialog.vue',
  'src/components/ForcePasswordDialog.vue',
  'src/components/HistoryPanel.vue',
  'src/components/ImpersonationBar.vue',
  'src/components/InvitationManagementDialog.vue',
  'src/components/LatestValuesPanel.vue',
  'src/components/MetricCard.vue',
  'src/components/OnlineDot.vue',
  'src/components/ParamField.vue',
  'src/components/PersonalSettingsDialog.vue',
  'src/components/ProjectMembersDialog.vue',
  'src/components/PropertyDialog.vue',
  'src/components/ResetPasswordDialog.vue',
  'src/components/RetireDeviceDialog.vue',
  'src/components/RoleManagementDialog.vue',
  'src/components/SecretDialog.vue',
  'src/components/ServiceDialog.vue',
  'src/components/ServiceListPanel.vue',
  'src/components/ShadowPanel.vue',
  'src/components/TenantCreateDialog.vue',
  'src/components/TenantUsersDrawer.vue',
  'src/components/ThingModelImportDialog.vue',
  'src/components/UserFormDialog.vue',
  'src/components/access/ApiDocsPanel.vue',
  'src/components/access/MarkdownDoc.vue',
  'src/components/access/QuickStart.vue',
  'src/components/alarm/AckDialog.vue',
  'src/components/alarm/AlarmAssignDialog.vue',
  'src/components/alarm/AlarmCommentBox.vue',
  'src/components/alarm/AlarmHandleDialog.vue',
  'src/components/alarm/AlarmRuleDialog.vue',
  'src/components/alarm/AlarmSeverityTag.vue',
  'src/components/alarm/AlarmStateTag.vue',
  'src/components/apikey/ApiCallsDrawer.vue',
  'src/components/apikey/ApiKeyCreateDialog.vue',
  'src/components/assets/AssetTreePanel.vue',
  'src/components/assets/AssignDevicesDialog.vue',
  'src/components/assets/NodeDevicesTable.vue',
  'src/components/assets/NodeOverview.vue',
  'src/components/dashboard/DevicePicker.vue',
  'src/components/dashboard/GridEditor.vue',
  'src/components/dashboard/PropertyPicker.vue',
  'src/components/dashboard/WidgetCard.vue',
  'src/components/dashboard/WidgetConfigDrawer.vue',
  'src/components/dashboard/widgets/AlarmListWidget.vue',
  'src/components/dashboard/widgets/BarWidget.vue',
  'src/components/dashboard/widgets/DeviceStatusWidget.vue',
  'src/components/dashboard/widgets/DeviceTableWidget.vue',
  'src/components/dashboard/widgets/LineWidget.vue',
  'src/components/device/BindSubDevicesDialog.vue',
  'src/components/device/DeviceAlarmsPanel.vue',
  'src/components/device/HistoryExportDialog.vue',
  'src/components/device/SubDevicesPanel.vue',
  'src/components/org/OrgTreeSelect.vue',
  'src/components/product/ProductRulesPanel.vue',
  'src/components/report/ReportScheduleDialog.vue',
  'src/composables/useBatchJobActions.ts',
  'src/composables/useExport.ts',
  'src/layouts/AppLayout.vue',
  'src/layouts/menu.ts',
  'src/router/meta.ts',
  'src/utils/accountRules.ts',
  'src/utils/alarm.ts',
  'src/utils/alarmRules.ts',
  'src/utils/apiKeyErrors.ts',
  'src/utils/batchJob.ts',
  'src/utils/commandStatus.ts',
  'src/utils/credential.ts',
  'src/utils/dashboardLayout.ts',
  'src/utils/dashboardValue.ts',
  'src/utils/deviceFilters.ts',
  'src/utils/gateway.ts',
  'src/utils/historyChart.ts',
  'src/utils/historyProperties.ts',
  'src/utils/historyRange.ts',
  'src/utils/keysCsv.ts',
  'src/utils/metricCards.ts',
  'src/utils/orgScope.ts',
  'src/utils/ota.ts',
  'src/utils/overview.ts',
  'src/utils/permissions.ts',
  'src/utils/pointValue.ts',
  'src/utils/relativeTime.ts',
  'src/utils/report.ts',
  'src/utils/thingModel.ts',
  'src/views/AcceptInvitationView.vue',
  'src/views/AccessCenterView.vue',
  'src/views/AlarmDetailView.vue',
  'src/views/AlarmListView.vue',
  'src/views/AlarmRuleListView.vue',
  'src/views/ApiKeysView.vue',
  'src/views/AssetWorkbenchView.vue',
  'src/views/BatchJobCreateView.vue',
  'src/views/BatchJobDetailView.vue',
  'src/views/BatchJobListView.vue',
  'src/views/DashboardListView.vue',
  'src/views/DashboardScreenView.vue',
  'src/views/DashboardView.vue',
  'src/views/DeviceDetailView.vue',
  'src/views/DevicesView.vue',
  'src/views/HomeView.vue',
  'src/views/LoginView.vue',
  'src/views/NotFoundView.vue',
  'src/views/OrganizationView.vue',
  'src/views/PlatformHomeView.vue',
  'src/views/ProductDetailView.vue',
  'src/views/ProductsView.vue',
  'src/views/ReportDetailView.vue',
  'src/views/ReportListView.vue',
  'src/views/RulesRuntimeView.vue',
  'src/views/TelemetryReplayView.vue',
  'src/views/TenantsView.vue',
  'src/views/UsersView.vue',
])

/** 递归列出 src 下要检查的文件（相对 conduit-ui 的正斜杠路径） */
function sourceFiles(dir: string): string[] {
  const out: string[] = []
  for (const name of readdirSync(dir)) {
    const full = join(dir, name)
    if (statSync(full).isDirectory()) {
      out.push(...sourceFiles(full))
      continue
    }
    const rel = relative(ROOT, full).split(sep).join('/')
    if (!/\.(ts|vue)$/.test(name) || name.endsWith('.spec.ts') || name.endsWith('.d.ts') || /TestData\.ts$/.test(name)) continue
    if (rel.startsWith('src/test/') || EXEMPT.has(rel)) continue
    out.push(rel)
  }
  return out.sort()
}

/** 上一个有意义的 token 结束了一个表达式时，后面的 / 是除号，否则是正则字面量 */
function endsExpression(kind: ts.SyntaxKind | null): boolean {
  if (kind === null) return false
  const k = ts.SyntaxKind
  return (
    kind === k.Identifier ||
    kind === k.NumericLiteral ||
    kind === k.StringLiteral ||
    kind === k.CloseParenToken ||
    kind === k.CloseBracketToken ||
    kind === k.CloseBraceToken ||
    kind === k.NoSubstitutionTemplateLiteral ||
    kind === k.TemplateTail ||
    kind === k.ThisKeyword ||
    kind === k.TrueKeyword ||
    kind === k.FalseKeyword ||
    kind === k.NullKeyword ||
    kind === k.PlusPlusToken ||
    kind === k.MinusMinusToken
  )
}

/** 用 TypeScript 词法扫描器去掉注释 token（正确跳过字符串、模板字符串与正则字面量中的 // 与 /*） */
function stripScriptComments(code: string): string {
  const scanner = ts.createScanner(ts.ScriptTarget.Latest, false, ts.LanguageVariant.Standard, code)
  const parts: string[] = []
  const stack: ('brace' | 'template')[] = []
  let prev: ts.SyntaxKind | null = null
  for (let kind = scanner.scan(); kind !== ts.SyntaxKind.EndOfFileToken; kind = scanner.scan()) {
    if (kind === ts.SyntaxKind.SingleLineCommentTrivia || kind === ts.SyntaxKind.MultiLineCommentTrivia) continue
    if ((kind === ts.SyntaxKind.SlashToken || kind === ts.SyntaxKind.SlashEqualsToken) && !endsExpression(prev)) {
      kind = scanner.reScanSlashToken()
    } else if (kind === ts.SyntaxKind.TemplateHead) {
      stack.push('template')
    } else if (kind === ts.SyntaxKind.OpenBraceToken) {
      stack.push('brace')
    } else if (kind === ts.SyntaxKind.CloseBraceToken) {
      if (stack.pop() === 'template') {
        kind = scanner.reScanTemplateToken(false)
        if (kind === ts.SyntaxKind.TemplateMiddle) stack.push('template')
      }
    }
    if (
      kind !== ts.SyntaxKind.WhitespaceTrivia &&
      kind !== ts.SyntaxKind.NewLineTrivia &&
      kind !== ts.SyntaxKind.ConflictMarkerTrivia
    ) {
      prev = kind
    }
    parts.push(scanner.getTokenText())
  }
  return parts.join('')
}

/** 去掉注释后的源码：.ts 整体按脚本处理；.vue 的 <script> 按脚本、<style> 去块注释、其余（模板）去 HTML 注释 */
function stripComments(file: string, text: string): string {
  if (file.endsWith('.ts')) return stripScriptComments(text)
  let rest = text
  const kept: string[] = []
  rest = rest.replace(/(<script\b[^>]*>)([\s\S]*?)(<\/script>)/g, (_m, open: string, body: string, close: string) => {
    kept.push(stripScriptComments(body))
    return `${open}${close}`
  })
  rest = rest.replace(/(<style\b[^>]*>)([\s\S]*?)(<\/style>)/g, (_m, open: string, body: string, close: string) => {
    kept.push(body.replace(/\/\*[\s\S]*?\*\//g, ''))
    return `${open}${close}`
  })
  kept.push(rest.replace(/<!--[\s\S]*?-->/g, ''))
  return kept.join('\n')
}

const files = sourceFiles(SRC)
const stripped = new Map(files.map((f) => [f, stripComments(f, readFileSync(join(ROOT, f), 'utf8'))]))

describe('no hard-coded Chinese', () => {
  it('stripComments keeps strings and drops comments', () => {
    const code = "// 注释\nconst a = '中' /* 注释 */ + `x${1}// 不是注释` + /'/.source\nconst b = 1 / 2 // 注释"
    const out = stripComments('x.ts', code)
    expect(out).toContain("'中'")
    expect(out).toContain('// 不是注释')
    expect(out).not.toContain('注释 */')
    expect(out).not.toMatch(/^\/\/ 注释/)
    expect(stripComments('x.vue', '<template><!-- 中 --><b>x</b></template><style>/* 中 */</style>')).not.toMatch(CJK)
  })

  it('stripComments drops a trailing comment after a division, including after true/false/null', () => {
    expect(stripComments('x.ts', 'const b = 1 / 2 // 注释')).not.toMatch(CJK)
    expect(stripComments('x.ts', 'const b = (x) / 2 // 注释')).not.toMatch(CJK)
    expect(stripComments('x.ts', 'const c = true / 2 // 注释')).not.toMatch(CJK)
    expect(stripComments('x.ts', 'const d = null / 2 // 注释')).not.toMatch(CJK)
    expect(stripComments('x.ts', "const e = false / 2 // 注释\nconst f = '中'")).toMatch(CJK)
  })

  it('stripComments drops comments inside a .vue <script> block and keeps its strings', () => {
    const vue = "<script setup lang=\"ts\">\n// 注释\n/** 注释 */\nconst a = 1 /* 注释 */\n</script>\n<template><b>x</b></template>"
    expect(stripComments('x.vue', vue)).not.toMatch(CJK)
    expect(stripComments('x.vue', "<script setup lang=\"ts\">\nconst a = '中' // 注释\n</script>")).toMatch(CJK)
  })

  it('treats fullwidth punctuation as Chinese', () => {
    expect(CJK.test('a，b')).toBe(true)
    expect(CJK.test('a、b')).toBe(true)
    expect(CJK.test('（a）')).toBe(true)
  })

  it('recognizes every form of a direct ElMessageBox.confirm call', () => {
    expect(DIRECT_CONFIRM.test('ElMessageBox.confirm(a)')).toBe(true)
    expect(DIRECT_CONFIRM.test('ElMessageBox . confirm(a)')).toBe(true)
    expect(DIRECT_CONFIRM.test("ElMessageBox['confirm'](a)")).toBe(true)
    expect(DIRECT_CONFIRM.test('const { confirm } = ElMessageBox')).toBe(true)
    expect(DIRECT_CONFIRM.test('const { alert, confirm: ask } = ElMessageBox')).toBe(true)
    expect(DIRECT_CONFIRM.test('this.$confirm(a)')).toBe(true)
    expect(DIRECT_CONFIRM.test('ElMessageBox.alert(a)')).toBe(false)
    expect(DIRECT_CONFIRM.test('confirmAction(a)')).toBe(false)
  })

  it('non-pending files contain no Chinese outside comments', () => {
    const offenders = files.filter((f) => !PENDING.has(f) && CJK.test(stripped.get(f)!))
    expect(offenders).toEqual([])
  })

  it('pendingHasNoStaleEntries', () => {
    const stale = [...PENDING].filter((f) => !stripped.has(f) || !CJK.test(stripped.get(f)!))
    expect(stale).toEqual([])
  })

  it('non-pending files do not call ElMessageBox.confirm directly', () => {
    const offenders = files.filter((f) => !PENDING.has(f) && !CONFIRM_ALLOWED.has(f) && DIRECT_CONFIRM.test(stripped.get(f)!))
    expect(offenders).toEqual([])
  })
})
