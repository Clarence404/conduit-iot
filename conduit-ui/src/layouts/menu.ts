/**
 * 侧栏菜单定义：按身份给出分组与菜单项（路径、名称、图标）；空的分组不出现。
 * 租户用户：概览（首页、仪表盘、报表）、组织管理（资产、组织）、设备管理（产品、设备、批量任务）、告警（告警中心、规则管理）、
 * 开放集成（数据推送、API 密钥、接入中心）、系统管理（用户、配置迁移），各项按权限显示；代入的平台管理员不显示 API 密钥。
 * 平台管理员：概览、开放集成（平台密钥、接入中心）、系统管理（租户管理、数据重放、规则引擎）。
 * 「接入中心」对所有身份都显示，总在「开放集成」末尾。分组可在侧栏折叠，折叠状态按 key 记住（见 stores/ui 的 foldedGroups）。
 */
import type { Component } from 'vue'
import { Bell, Box, DataBoard, Document, Guide, Setting, Cpu, Grid, House, Key, Operation, OfficeBuilding, Promotion, RefreshRight, Share, Switch, User } from '@element-plus/icons-vue'
import type { Permissions } from '@/utils/permissions'
import { t } from '@/i18n'

/** 菜单项；path 同时是 el-menu 的 index 与跳转地址 */
export interface MenuItem {
  path: string
  label: string
  icon: Component
}

/** 菜单分组；key 与界面语言无关，用来记住折叠状态，改名会丢掉用户的选择 */
export interface MenuGroup {
  key: 'overview' | 'organization' | 'device' | 'alarm' | 'integration' | 'system'
  title: string
  items: MenuItem[]
}

/** 「概览」分组的固定项（每次调用时取词条，不在模块加载时求值，切换语言后立即生效） */
function overviewItems(): MenuItem[] {
  return [{ path: '/home', label: t('menu.home'), icon: House }]
}

/**
 * 按权限给出侧栏分组（按显示顺序）。菜单项 path 与路由 meta.menu 对应，用来在详情页高亮所属菜单。
 * 分组标题与菜单名按调用时的界面语言取词条（布局在 computed 中调用，切换语言即重新计算）。
 */
export function menuGroupsFor(
  p: Permissions,
  canReadBatch = false,
  canReadAlarm = false,
  canReadAsset = false,
  canReadDashboard = false,
  canReadReport = false,
  canManagePush = false,
  canTransferConfig = false,
): MenuGroup[] {
  const access: MenuItem = { path: '/access', label: t('menu.access'), icon: Guide }
  if (p.isPlatformAdmin) {
    return [
      { key: 'overview', title: t('menu.overview'), items: overviewItems() },
      {
        key: 'integration',
        title: t('menu.integration'),
        items: [{ path: '/platform-api-keys', label: t('menu.platformApiKeys'), icon: Key }, access],
      },
      {
        key: 'system',
        title: t('menu.system'),
        items: [
          { path: '/tenants', label: t('menu.tenants'), icon: OfficeBuilding },
          { path: '/telemetry-replay', label: t('menu.telemetryReplay'), icon: RefreshRight },
          { path: '/rules-runtime', label: t('menu.rulesRuntime'), icon: Cpu },
        ],
      },
    ]
  }
  const overview = overviewItems()
  if (canReadDashboard) overview.push({ path: '/dashboards', label: t('menu.dashboards'), icon: DataBoard })
  if (canReadReport) overview.push({ path: '/reports', label: t('menu.reports'), icon: Document })
  const organization: MenuItem[] = [{ path: '/organization', label: t('menu.organization'), icon: Share }]
  if (canReadAsset) organization.unshift({ path: '/assets', label: t('menu.assets'), icon: Grid })
  const device: MenuItem[] = [
    { path: '/products', label: t('menu.products'), icon: Box },
    { path: '/devices', label: t('menu.devices'), icon: Cpu },
  ]
  if (canReadBatch) device.push({ path: '/batch-jobs', label: t('menu.batchJobs'), icon: Operation })
  const alarm: MenuItem[] = canReadAlarm
    ? [
        { path: '/alarms', label: t('menu.alarmCenter'), icon: Bell },
        { path: '/alarm-rules', label: t('menu.alarmRules'), icon: Setting },
      ]
    : []
  const integration: MenuItem[] = []
  if (canManagePush) integration.push({ path: '/push', label: t('menu.push'), icon: Promotion })
  if (!p.isImpersonating) integration.push({ path: '/api-keys', label: t('menu.apiKeys'), icon: Key })
  integration.push(access)
  const system: MenuItem[] = []
  if (p.canManageUsers) system.push({ path: '/users', label: t('menu.users'), icon: User })
  if (canTransferConfig) system.push({ path: '/config-transfer', label: t('menu.configTransfer'), icon: Switch })
  const groups: MenuGroup[] = [
    { key: 'overview', title: t('menu.overview'), items: overview },
    { key: 'organization', title: t('menu.orgManagement'), items: organization },
    { key: 'device', title: t('menu.deviceManagement'), items: device },
    { key: 'alarm', title: t('menu.alarm'), items: alarm },
    { key: 'integration', title: t('menu.integration'), items: integration },
    { key: 'system', title: t('menu.system'), items: system },
  ]
  return groups.filter((g) => g.items.length > 0)
}
