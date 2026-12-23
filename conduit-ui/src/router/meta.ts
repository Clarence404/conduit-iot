/**
 * 路由元信息：页面名称（浏览器标题）、面包屑、侧栏菜单归属，以及访问范围（租户页面 / 平台页面）与额外要求（管理用户）。
 * 真实路由表（router/index.ts）与测试用内存路由（test/viewTestUtils.ts）共用 ROUTE_META，保证两边一致。
 */
import type { RouteLocationRaw, RouteMeta } from 'vue-router'

/** 面包屑的一级；有 to 时可点击跳转 */
export interface BreadcrumbItem {
  label: string
  to?: RouteLocationRaw
}

declare module 'vue-router' {
  interface RouteMeta {
    /** 不需要登录即可访问（登录页） */
    public?: boolean
    /** 页面名称，用于浏览器标签标题「<页面名> · Conduit」 */
    title?: string
    /** 面包屑（详情页的对象名称不在这里，由 useBreadcrumb 追加为最后一级） */
    breadcrumb?: BreadcrumbItem[]
    /** 侧栏中高亮的菜单路径：列表页与详情页归同一个菜单 */
    menu?: string
    /**
     * 访问范围：tenant 为租户页面（未代入的平台管理员会被带到租户管理）；platform 为平台页面（其他身份会被带到首页）；
     * 不设表示所有登录用户（首页、接口文档、404）。规则见 router/access.ts。
     */
    scope?: 'tenant' | 'platform'
    /**
     * 额外要求：manageUsers 只有租户管理员（含代入的平台管理员）可以进入；batchRead 需要批量任务查看权限；alarmRead 需要告警查看权限（alarm.read）；
     * assetRead 需要资产查看权限（asset.read，V0.6-A 资产工作台）；dashboardRead 需要仪表盘查看权限（dashboard.read）；
     * reportRead 需要报表查看权限（report.read，V0.6-C 报表计划）；apiKeys 为 API 密钥页（V0.7-A），所有租户用户可进，代入身份不能进
     */
    requires?: 'manageUsers' | 'batchRead' | 'alarmRead' | 'assetRead' | 'dashboardRead' | 'reportRead' | 'apiKeys'
  }
}

/** 各路由的元信息，键为路由名称 */
export const ROUTE_META = {
  home: { title: '首页', menu: '/home', breadcrumb: [{ label: '概览' }, { label: '首页' }] },
  dashboards: {
    title: '仪表盘',
    menu: '/dashboards',
    scope: 'tenant',
    requires: 'dashboardRead',
    breadcrumb: [{ label: '概览' }, { label: '仪表盘' }],
  },
  'dashboard-view': {
    title: '仪表盘',
    menu: '/dashboards',
    scope: 'tenant',
    requires: 'dashboardRead',
    breadcrumb: [{ label: '概览' }, { label: '仪表盘', to: { name: 'dashboards' } }],
  },
  'dashboard-screen': {
    title: '大屏',
    menu: '/dashboards',
    scope: 'tenant',
    requires: 'dashboardRead',
    breadcrumb: [{ label: '概览' }, { label: '仪表盘', to: { name: 'dashboards' } }, { label: '大屏' }],
  },
  reports: {
    title: '报表',
    menu: '/reports',
    scope: 'tenant',
    requires: 'reportRead',
    breadcrumb: [{ label: '概览' }, { label: '报表' }],
  },
  'report-detail': {
    title: '报表',
    menu: '/reports',
    scope: 'tenant',
    requires: 'reportRead',
    breadcrumb: [{ label: '概览' }, { label: '报表', to: { name: 'reports' } }],
  },
  login: { public: true, title: '登录' },
  'accept-invitation': { public: true, title: '接受邀请' },
  products: {
    title: '产品',
    menu: '/products',
    scope: 'tenant',
    breadcrumb: [{ label: '设备接入' }, { label: '产品' }],
  },
  'product-detail': {
    title: '产品详情',
    menu: '/products',
    scope: 'tenant',
    breadcrumb: [{ label: '设备接入' }, { label: '产品', to: { name: 'products' } }],
  },
  devices: {
    title: '设备',
    menu: '/devices',
    scope: 'tenant',
    breadcrumb: [{ label: '设备接入' }, { label: '设备' }],
  },
  assets: {
    title: '资产',
    menu: '/assets',
    scope: 'tenant',
    requires: 'assetRead',
    breadcrumb: [{ label: '组织管理' }, { label: '资产' }],
  },
  organization: {
    title: '组织',
    menu: '/organization',
    scope: 'tenant',
    breadcrumb: [{ label: '组织管理' }, { label: '组织' }],
  },
  'device-detail': {
    title: '设备详情',
    menu: '/devices',
    scope: 'tenant',
    breadcrumb: [{ label: '设备接入' }, { label: '设备', to: { name: 'devices' } }],
  },
  'batch-jobs': {
    title: '批量任务',
    menu: '/batch-jobs',
    scope: 'tenant',
    requires: 'batchRead',
    breadcrumb: [{ label: '设备控制' }, { label: '批量任务' }],
  },
  'batch-job-create': {
    title: '新建批量任务',
    menu: '/batch-jobs',
    scope: 'tenant',
    requires: 'batchRead',
    breadcrumb: [{ label: '设备控制' }, { label: '批量任务', to: { name: 'batch-jobs' } }, { label: '新建' }],
  },
  'batch-job-detail': {
    title: '批量任务详情',
    menu: '/batch-jobs',
    scope: 'tenant',
    requires: 'batchRead',
    breadcrumb: [{ label: '设备控制' }, { label: '批量任务', to: { name: 'batch-jobs' } }],
  },
  alarms: {
    title: '告警中心',
    menu: '/alarms',
    scope: 'tenant',
    requires: 'alarmRead',
    breadcrumb: [{ label: '告警' }, { label: '告警中心' }],
  },
  'alarm-detail': {
    title: '告警详情',
    menu: '/alarms',
    scope: 'tenant',
    requires: 'alarmRead',
    breadcrumb: [{ label: '告警' }, { label: '告警中心', to: { name: 'alarms' } }],
  },
  'alarm-rules': {
    title: '规则管理',
    menu: '/alarm-rules',
    scope: 'tenant',
    requires: 'alarmRead',
    breadcrumb: [{ label: '告警' }, { label: '规则管理' }],
  },
  tenants: {
    title: '租户管理',
    menu: '/tenants',
    scope: 'platform',
    breadcrumb: [{ label: '系统管理' }, { label: '租户管理' }],
  },
  'telemetry-replay': {
    title: '数据重放',
    menu: '/telemetry-replay',
    scope: 'platform',
    breadcrumb: [{ label: '系统管理' }, { label: '数据重放' }],
  },
  'rules-runtime': {
    title: '规则运行时',
    menu: '/rules-runtime',
    scope: 'platform',
    breadcrumb: [{ label: '系统管理' }, { label: '规则运行时' }],
  },
  users: {
    title: '用户',
    menu: '/users',
    scope: 'tenant',
    requires: 'manageUsers',
    breadcrumb: [{ label: '系统管理' }, { label: '用户' }],
  },
  'api-keys': {
    title: 'API 密钥',
    menu: '/api-keys',
    scope: 'tenant',
    requires: 'apiKeys',
    breadcrumb: [{ label: '概览' }, { label: 'API 密钥' }],
  },
  'api-docs': {
    title: '接口文档',
    menu: '/api-docs',
    breadcrumb: [{ label: '系统管理' }, { label: '接口文档' }],
  },
  'not-found': { title: '页面不存在', breadcrumb: [{ label: '页面不存在' }] },
} satisfies Record<string, RouteMeta>
