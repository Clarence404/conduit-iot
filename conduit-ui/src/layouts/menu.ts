/**
 * 侧栏菜单定义：按身份给出分组与菜单项（路径、名称、图标）。
 * 平台管理员：概览、系统管理（租户管理、数据重放、规则运行时、接口文档）；租户管理员：概览、组织管理、设备接入、系统管理（用户、API 密钥、接口文档）；
 * 代入的平台管理员的系统管理只有「用户」「接口文档」（代入不显示 API 密钥，V0.7-A）；只读用户：概览、组织管理、设备接入、系统管理（API 密钥、接口文档）。
 * 「接口文档」对所有身份都显示，总在「系统管理」末尾（V0.7-A 补充）。
 * 有资产查看权限（asset.read）的租户身份在「组织管理」最前另有「资产」工作台（V0.6-A）；有仪表盘查看权限（dashboard.read）的租户身份在「概览」的「首页」之后另有「仪表盘」（V0.6-A），有报表查看权限（report.read）的另有「报表」，紧随「仪表盘」（V0.6-C）。有批量任务查看权限的租户身份另有「设备控制 → 批量任务」，有告警查看权限的另有「告警 → 告警中心 / 规则管理」。
 */
import type { Component } from 'vue'
import { Bell, Box, DataBoard, Document, Setting, Cpu, Grid, House, Key, Operation, OfficeBuilding, RefreshRight, Share, User } from '@element-plus/icons-vue'
import type { Permissions } from '@/utils/permissions'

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

const OVERVIEW: MenuGroup = { title: '概览', items: [{ path: '/home', label: '首页', icon: House }] }

const DEVICE_ACCESS: MenuGroup = {
  title: '设备接入',
  items: [
    { path: '/products', label: '产品', icon: Box },
    { path: '/devices', label: '设备', icon: Cpu },
  ],
}

/**
 * 按权限给出侧栏分组（按显示顺序）。菜单项 path 与路由 meta.menu 对应，用来在详情页高亮所属菜单。
 */
export function menuGroupsFor(
  p: Permissions,
  canReadBatch = false,
  canReadAlarm = false,
  canReadAsset = false,
  canReadDashboard = false,
  canReadReport = false,
): MenuGroup[] {
  if (p.isPlatformAdmin) {
    return [
      OVERVIEW,
      {
        title: '系统管理',
        items: [
          { path: '/tenants', label: '租户管理', icon: OfficeBuilding },
          { path: '/telemetry-replay', label: '数据重放', icon: RefreshRight },
          { path: '/rules-runtime', label: '规则运行时', icon: Cpu },
          { path: '/api-docs', label: '接口文档', icon: Document },
        ],
      },
    ]
  }
  const orgItems: MenuItem[] = [{ path: '/organization', label: '组织', icon: Share }]
  if (canReadAsset) {
    orgItems.unshift({ path: '/assets', label: '资产', icon: Grid })
  }
  const overviewItems: MenuItem[] = [...OVERVIEW.items]
  if (canReadDashboard) overviewItems.push({ path: '/dashboards', label: '仪表盘', icon: DataBoard })
  if (canReadReport) overviewItems.push({ path: '/reports', label: '报表', icon: Document })
  const overview: MenuGroup = { title: OVERVIEW.title, items: overviewItems }
  const groups = [overview, { title: '组织管理', items: orgItems }, DEVICE_ACCESS]
  if (canReadBatch) {
    groups.push({ title: '设备控制', items: [{ path: '/batch-jobs', label: '批量任务', icon: Operation }] })
  }
  if (canReadAlarm) {
    groups.push({
      title: '告警',
      items: [
        { path: '/alarms', label: '告警中心', icon: Bell },
        { path: '/alarm-rules', label: '规则管理', icon: Setting },
      ],
    })
  }
  const systemItems: MenuItem[] = []
  if (p.canManageUsers) systemItems.push({ path: '/users', label: '用户', icon: User })
  if (!p.isImpersonating) systemItems.push({ path: '/api-keys', label: 'API 密钥', icon: Key })
  systemItems.push({ path: '/api-docs', label: '接口文档', icon: Document })
  groups.push({ title: '系统管理', items: systemItems })
  return groups
}
