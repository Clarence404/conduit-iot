/**
 * 侧栏菜单定义：按身份给出分组与菜单项（路径、名称、图标）。
 * 平台管理员：概览、系统管理（租户管理、数据重放、规则引擎、平台密钥、接入中心）；租户管理员：概览、组织管理、设备接入、系统管理（用户、API 密钥、接入中心）；
 * 代入的平台管理员的系统管理只有「用户」「接入中心」（代入不显示 API 密钥，V0.7-A）；只读用户：概览、组织管理、设备接入、系统管理（API 密钥、接入中心）。
 * 能管理数据推送（租户级 push.manage，含代入的平台管理员）的身份在「系统管理」中另有「数据推送」（V0.7-B）。
 * 「接入中心」对所有身份都显示，总在「系统管理」末尾（V0.7-A 补充）。
 * 有资产查看权限（asset.read）的租户身份在「组织管理」最前另有「资产」工作台（V0.6-A）；有仪表盘查看权限（dashboard.read）的租户身份在「概览」的「首页」之后另有「仪表盘」（V0.6-A），有报表查看权限（report.read）的另有「报表」，紧随「仪表盘」（V0.6-C）。有批量任务查看权限的租户身份另有「设备控制 → 批量任务」，有告警查看权限的另有「告警 → 告警中心 / 规则管理」。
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

/** 菜单分组 */
export interface MenuGroup {
  title: string
  items: MenuItem[]
}

/** 「概览」分组的固定项（每次调用时取词条，不在模块加载时求值，切换语言后立即生效） */
function overviewItems(): MenuItem[] {
  return [{ path: '/home', label: t('menu.home'), icon: House }]
}

/** 「设备接入」分组 */
function deviceAccess(): MenuGroup {
  return {
    title: t('menu.deviceAccess'),
    items: [
      { path: '/products', label: t('menu.products'), icon: Box },
      { path: '/devices', label: t('menu.devices'), icon: Cpu },
    ],
  }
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
  if (p.isPlatformAdmin) {
    return [
      { title: t('menu.overview'), items: overviewItems() },
      {
        title: t('menu.system'),
        items: [
          { path: '/tenants', label: t('menu.tenants'), icon: OfficeBuilding },
          { path: '/telemetry-replay', label: t('menu.telemetryReplay'), icon: RefreshRight },
          { path: '/rules-runtime', label: t('menu.rulesRuntime'), icon: Cpu },
          { path: '/platform-api-keys', label: t('menu.platformApiKeys'), icon: Key },
          { path: '/access', label: t('menu.access'), icon: Guide },
        ],
      },
    ]
  }
  const orgItems: MenuItem[] = [{ path: '/organization', label: t('menu.organization'), icon: Share }]
  if (canReadAsset) {
    orgItems.unshift({ path: '/assets', label: t('menu.assets'), icon: Grid })
  }
  const overview: MenuGroup = { title: t('menu.overview'), items: overviewItems() }
  if (canReadDashboard) overview.items.push({ path: '/dashboards', label: t('menu.dashboards'), icon: DataBoard })
  if (canReadReport) overview.items.push({ path: '/reports', label: t('menu.reports'), icon: Document })
  const groups = [overview, { title: t('menu.orgManagement'), items: orgItems }, deviceAccess()]
  if (canReadBatch) {
    groups.push({ title: t('menu.deviceControl'), items: [{ path: '/batch-jobs', label: t('menu.batchJobs'), icon: Operation }] })
  }
  if (canReadAlarm) {
    groups.push({
      title: t('menu.alarm'),
      items: [
        { path: '/alarms', label: t('menu.alarmCenter'), icon: Bell },
        { path: '/alarm-rules', label: t('menu.alarmRules'), icon: Setting },
      ],
    })
  }
  const systemItems: MenuItem[] = []
  if (p.canManageUsers) systemItems.push({ path: '/users', label: t('menu.users'), icon: User })
  if (canManagePush) systemItems.push({ path: '/push', label: t('menu.push'), icon: Promotion })
  if (canTransferConfig) systemItems.push({ path: '/config-transfer', label: t('menu.configTransfer'), icon: Switch })
  if (!p.isImpersonating) systemItems.push({ path: '/api-keys', label: t('menu.apiKeys'), icon: Key })
  systemItems.push({ path: '/access', label: t('menu.access'), icon: Guide })
  groups.push({ title: t('menu.system'), items: systemItems })
  return groups
}
