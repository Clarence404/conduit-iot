/**
 * 路由元信息：页面名称（浏览器标题）、面包屑、侧栏菜单归属，以及访问范围（租户页面 / 平台页面）与额外要求（管理用户）。
 * 页面名称与面包屑存的是词条键（route.* / breadcrumb.*），不是文字：显示时按当前语言翻译，切换语言立即生效。
 * 真实路由表（router/index.ts）与测试用内存路由（test/viewTestUtils.ts）共用 ROUTE_META，保证两边一致。
 */
import type { RouteLocationRaw, RouteMeta } from 'vue-router'

/** 面包屑的一级；有 to 时可点击跳转。ROUTE_META 中 label 为词条键（breadcrumb.*），由 useCurrentPage 按当前语言翻译 */
export interface BreadcrumbItem {
  label: string
  to?: RouteLocationRaw
}

declare module 'vue-router' {
  interface RouteMeta {
    /** 不需要登录即可访问（登录页） */
    public?: boolean
    /** 页面名称的词条键（route.*），翻译后用于浏览器标签标题「<页面名> · Conduit」 */
    title?: string
    /** 面包屑（详情页的对象名称不在这里，由 useBreadcrumb 追加为最后一级） */
    breadcrumb?: BreadcrumbItem[]
    /** 侧栏中高亮的菜单路径：列表页与详情页归同一个菜单 */
    menu?: string
    /**
     * 访问范围：tenant 为租户页面（未代入的平台管理员会被带到租户管理）；platform 为平台页面（其他身份会被带到首页）；
     * 不设表示所有登录用户（首页、接入中心、404）。规则见 router/access.ts。
     */
    scope?: 'tenant' | 'platform'
    /**
     * 额外要求：manageUsers 只有租户管理员（含代入的平台管理员）可以进入；batchRead 需要批量任务查看权限；alarmRead 需要告警查看权限（alarm.read）；
     * assetRead 需要资产查看权限（asset.read，V0.6-A 资产工作台）；dashboardRead 需要仪表盘查看权限（dashboard.read）；
     * reportRead 需要报表查看权限（report.read，V0.6-C 报表计划）；apiKeys 为 API 密钥页（V0.7-A），所有租户用户可进，代入身份不能进；
     * pushManage 需要租户级 push.manage（V0.7-B 数据推送），代入的平台管理员可进；
     * configTransfer 需要租户级 config.transfer（V0.7-C 配置迁移），代入的平台管理员可进
     */
    requires?: 'manageUsers' | 'batchRead' | 'alarmRead' | 'assetRead' | 'dashboardRead' | 'reportRead' | 'apiKeys' | 'pushManage' | 'configTransfer'
  }
}

/** 各路由的元信息，键为路由名称 */
export const ROUTE_META = {
  home: { title: 'route.home', menu: '/home', breadcrumb: [{ label: 'breadcrumb.overview' }, { label: 'breadcrumb.home' }] },
  dashboards: {
    title: 'route.dashboards',
    menu: '/dashboards',
    scope: 'tenant',
    requires: 'dashboardRead',
    breadcrumb: [{ label: 'breadcrumb.overview' }, { label: 'breadcrumb.dashboards' }],
  },
  'dashboard-view': {
    title: 'route.dashboards',
    menu: '/dashboards',
    scope: 'tenant',
    requires: 'dashboardRead',
    breadcrumb: [{ label: 'breadcrumb.overview' }, { label: 'breadcrumb.dashboards', to: { name: 'dashboards' } }],
  },
  'dashboard-screen': {
    title: 'route.dashboardScreen',
    menu: '/dashboards',
    scope: 'tenant',
    requires: 'dashboardRead',
    breadcrumb: [{ label: 'breadcrumb.overview' }, { label: 'breadcrumb.dashboards', to: { name: 'dashboards' } }, { label: 'breadcrumb.screen' }],
  },
  reports: {
    title: 'route.reports',
    menu: '/reports',
    scope: 'tenant',
    requires: 'reportRead',
    breadcrumb: [{ label: 'breadcrumb.overview' }, { label: 'breadcrumb.reports' }],
  },
  'report-detail': {
    title: 'route.reports',
    menu: '/reports',
    scope: 'tenant',
    requires: 'reportRead',
    breadcrumb: [{ label: 'breadcrumb.overview' }, { label: 'breadcrumb.reports', to: { name: 'reports' } }],
  },
  login: { public: true, title: 'route.login' },
  'accept-invitation': { public: true, title: 'route.acceptInvitation' },
  products: {
    title: 'route.products',
    menu: '/products',
    scope: 'tenant',
    breadcrumb: [{ label: 'breadcrumb.deviceManagement' }, { label: 'breadcrumb.products' }],
  },
  'product-detail': {
    title: 'route.productDetail',
    menu: '/products',
    scope: 'tenant',
    breadcrumb: [{ label: 'breadcrumb.deviceManagement' }, { label: 'breadcrumb.products', to: { name: 'products' } }],
  },
  devices: {
    title: 'route.devices',
    menu: '/devices',
    scope: 'tenant',
    breadcrumb: [{ label: 'breadcrumb.deviceManagement' }, { label: 'breadcrumb.devices' }],
  },
  assets: {
    title: 'route.assets',
    menu: '/assets',
    scope: 'tenant',
    requires: 'assetRead',
    breadcrumb: [{ label: 'breadcrumb.orgManagement' }, { label: 'breadcrumb.assets' }],
  },
  organization: {
    title: 'route.organization',
    menu: '/organization',
    scope: 'tenant',
    breadcrumb: [{ label: 'breadcrumb.orgManagement' }, { label: 'breadcrumb.organization' }],
  },
  'device-detail': {
    title: 'route.deviceDetail',
    menu: '/devices',
    scope: 'tenant',
    breadcrumb: [{ label: 'breadcrumb.deviceManagement' }, { label: 'breadcrumb.devices', to: { name: 'devices' } }],
  },
  'batch-jobs': {
    title: 'route.batchJobs',
    menu: '/batch-jobs',
    scope: 'tenant',
    requires: 'batchRead',
    breadcrumb: [{ label: 'breadcrumb.deviceManagement' }, { label: 'breadcrumb.batchJobs' }],
  },
  'batch-job-create': {
    title: 'route.batchJobCreate',
    menu: '/batch-jobs',
    scope: 'tenant',
    requires: 'batchRead',
    breadcrumb: [{ label: 'breadcrumb.deviceManagement' }, { label: 'breadcrumb.batchJobs', to: { name: 'batch-jobs' } }, { label: 'breadcrumb.create' }],
  },
  'batch-job-detail': {
    title: 'route.batchJobDetail',
    menu: '/batch-jobs',
    scope: 'tenant',
    requires: 'batchRead',
    breadcrumb: [{ label: 'breadcrumb.deviceManagement' }, { label: 'breadcrumb.batchJobs', to: { name: 'batch-jobs' } }],
  },
  alarms: {
    title: 'route.alarms',
    menu: '/alarms',
    scope: 'tenant',
    requires: 'alarmRead',
    breadcrumb: [{ label: 'breadcrumb.alarm' }, { label: 'breadcrumb.alarmCenter' }],
  },
  'alarm-detail': {
    title: 'route.alarmDetail',
    menu: '/alarms',
    scope: 'tenant',
    requires: 'alarmRead',
    breadcrumb: [{ label: 'breadcrumb.alarm' }, { label: 'breadcrumb.alarmCenter', to: { name: 'alarms' } }],
  },
  'alarm-rules': {
    title: 'route.alarmRules',
    menu: '/alarm-rules',
    scope: 'tenant',
    requires: 'alarmRead',
    breadcrumb: [{ label: 'breadcrumb.alarm' }, { label: 'breadcrumb.alarmRules' }],
  },
  tenants: {
    title: 'route.tenants',
    menu: '/tenants',
    scope: 'platform',
    breadcrumb: [{ label: 'breadcrumb.system' }, { label: 'breadcrumb.tenants' }],
  },
  'telemetry-replay': {
    title: 'route.telemetryReplay',
    menu: '/telemetry-replay',
    scope: 'platform',
    breadcrumb: [{ label: 'breadcrumb.system' }, { label: 'breadcrumb.telemetryReplay' }],
  },
  'rules-runtime': {
    title: 'route.rulesRuntime',
    menu: '/rules-runtime',
    scope: 'platform',
    breadcrumb: [{ label: 'breadcrumb.system' }, { label: 'breadcrumb.rulesRuntime' }],
  },
  'platform-api-keys': {
    title: 'route.platformApiKeys',
    menu: '/platform-api-keys',
    scope: 'platform',
    breadcrumb: [{ label: 'breadcrumb.integration' }, { label: 'breadcrumb.platformApiKeys' }],
  },
  users: {
    title: 'route.users',
    menu: '/users',
    scope: 'tenant',
    requires: 'manageUsers',
    breadcrumb: [{ label: 'breadcrumb.system' }, { label: 'breadcrumb.users' }],
  },
  push: {
    title: 'route.push',
    menu: '/push',
    scope: 'tenant',
    requires: 'pushManage',
    breadcrumb: [{ label: 'breadcrumb.integration' }, { label: 'breadcrumb.push' }],
  },
  'config-transfer': {
    title: 'route.configTransfer',
    menu: '/config-transfer',
    scope: 'tenant',
    requires: 'configTransfer',
    breadcrumb: [{ label: 'breadcrumb.system' }, { label: 'breadcrumb.configTransfer' }],
  },
  'api-keys': {
    title: 'route.apiKeys',
    menu: '/api-keys',
    scope: 'tenant',
    requires: 'apiKeys',
    breadcrumb: [{ label: 'breadcrumb.integration' }, { label: 'breadcrumb.apiKeys' }],
  },
  access: {
    title: 'route.access',
    menu: '/access',
    breadcrumb: [{ label: 'breadcrumb.integration' }, { label: 'breadcrumb.access' }],
  },
  'not-found': { title: 'route.notFound', breadcrumb: [{ label: 'breadcrumb.notFound' }] },
} satisfies Record<string, RouteMeta>
