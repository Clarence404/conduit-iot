/**
 * 路由表与守卫。除 meta.public 的登录页外，所有页面都要求已登录；仪表盘大屏（/dashboards/:id/screen）不带侧栏与顶栏，放在 AppLayout 之外，其余页面挂在 AppLayout 下；
 * 每个路由带 meta（页面名称、面包屑、菜单归属、访问范围，见 router/meta.ts）；身份与页面不匹配时按 router/access.ts 改去合适的页面；
 * 未匹配的地址在布局内显示 404 页；懒加载页面失败时提示刷新（router/chunkError.ts）。
 * 浏览器标签标题（「页面名或对象名称 · Conduit」）在这里按当前路由与当前语言维护：路由、详情页对象名称或界面语言任一变化都会刷新。
 */

import { watchEffect } from 'vue'
import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { documentTitle, objectName, translateMetaKey } from './pageTitle'
import { useAuthStore } from '@/stores/auth'
import { ROUTE_META } from './meta'
import { accessRedirect } from './access'
import { handleRouterError } from './chunkError'

/** 路由表；导出供测试使用。路由名称与 meta 与 test/viewTestUtils.ts 的内存路由保持一致。 */
export const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: ROUTE_META.login,
  },
  {
    path: '/invitations/accept',
    name: 'accept-invitation',
    component: () => import('@/views/AcceptInvitationView.vue'),
    meta: ROUTE_META['accept-invitation'],
  },
  {
    path: '/dashboards/:id/screen',
    name: 'dashboard-screen',
    component: () => import('@/views/DashboardScreenView.vue'),
    props: true,
    meta: ROUTE_META['dashboard-screen'],
  },
  {
    path: '/',
    component: () => import('@/layouts/AppLayout.vue'),
    redirect: '/home',
    children: [
      {
        path: 'home',
        name: 'home',
        component: () => import('@/views/HomeEntry.vue'),
        meta: ROUTE_META.home,
      },
      {
        path: 'dashboards',
        name: 'dashboards',
        component: () => import('@/views/DashboardListView.vue'),
        meta: ROUTE_META.dashboards,
      },
      {
        path: 'dashboards/:id',
        name: 'dashboard-view',
        component: () => import('@/views/DashboardView.vue'),
        props: true,
        meta: ROUTE_META['dashboard-view'],
      },
      {
        path: 'reports',
        name: 'reports',
        component: () => import('@/views/ReportListView.vue'),
        meta: ROUTE_META.reports,
      },
      {
        path: 'reports/:id',
        name: 'report-detail',
        component: () => import('@/views/ReportDetailView.vue'),
        props: true,
        meta: ROUTE_META['report-detail'],
      },
      {
        path: 'products',
        name: 'products',
        component: () => import('@/views/ProductsView.vue'),
        meta: ROUTE_META.products,
      },
      {
        path: 'products/:productKey',
        name: 'product-detail',
        component: () => import('@/views/ProductDetailView.vue'),
        props: true,
        meta: ROUTE_META['product-detail'],
      },
      {
        path: 'assets',
        name: 'assets',
        component: () => import('@/views/AssetWorkbenchView.vue'),
        meta: ROUTE_META.assets,
      },
      {
        path: 'organization',
        name: 'organization',
        component: () => import('@/views/OrganizationView.vue'),
        meta: ROUTE_META.organization,
      },
      {
        path: 'devices',
        name: 'devices',
        component: () => import('@/views/DevicesView.vue'),
        meta: ROUTE_META.devices,
      },
      {
        path: 'devices/:deviceKey',
        name: 'device-detail',
        component: () => import('@/views/DeviceDetailView.vue'),
        props: true,
        meta: ROUTE_META['device-detail'],
      },
      {
        path: 'batch-jobs',
        name: 'batch-jobs',
        component: () => import('@/views/BatchJobListView.vue'),
        meta: ROUTE_META['batch-jobs'],
      },
      {
        path: 'batch-jobs/new',
        name: 'batch-job-create',
        component: () => import('@/views/BatchJobCreateView.vue'),
        meta: ROUTE_META['batch-job-create'],
      },
      {
        path: 'batch-jobs/:id',
        name: 'batch-job-detail',
        component: () => import('@/views/BatchJobDetailView.vue'),
        props: true,
        meta: ROUTE_META['batch-job-detail'],
      },
      {
        path: 'alarms',
        name: 'alarms',
        component: () => import('@/views/AlarmListView.vue'),
        meta: ROUTE_META.alarms,
      },
      {
        path: 'alarms/:id',
        name: 'alarm-detail',
        component: () => import('@/views/AlarmDetailView.vue'),
        props: true,
        meta: ROUTE_META['alarm-detail'],
      },
      {
        path: 'alarm-rules',
        name: 'alarm-rules',
        component: () => import('@/views/AlarmRuleListView.vue'),
        meta: ROUTE_META['alarm-rules'],
      },
      {
        path: 'tenants',
        name: 'tenants',
        component: () => import('@/views/TenantsView.vue'),
        meta: ROUTE_META.tenants,
      },
      {
        path: 'telemetry-replay',
        name: 'telemetry-replay',
        component: () => import('@/views/TelemetryReplayView.vue'),
        meta: ROUTE_META['telemetry-replay'],
      },
      {
        path: 'rules-runtime',
        name: 'rules-runtime',
        component: () => import('@/views/RulesRuntimeView.vue'),
        meta: ROUTE_META['rules-runtime'],
      },
      {
        path: 'platform-api-keys',
        name: 'platform-api-keys',
        component: () => import('@/views/PlatformApiKeysView.vue'),
        meta: ROUTE_META['platform-api-keys'],
      },
      {
        path: 'users',
        name: 'users',
        component: () => import('@/views/UsersView.vue'),
        meta: ROUTE_META.users,
      },
      {
        path: 'push',
        name: 'push',
        component: () => import('@/views/PushView.vue'),
        meta: ROUTE_META.push,
      },
      {
        path: 'config-transfer',
        name: 'config-transfer',
        component: () => import('@/views/ConfigTransferView.vue'),
        meta: ROUTE_META['config-transfer'],
      },
      {
        path: 'api-keys',
        name: 'api-keys',
        component: () => import('@/views/ApiKeysView.vue'),
        meta: ROUTE_META['api-keys'],
      },
      {
        path: 'access',
        name: 'access',
        component: () => import('@/views/AccessCenterView.vue'),
        meta: ROUTE_META.access,
      },
      // 原「接口文档」独立页已并入接入中心，旧地址（书签、外部链接）跳到其「接口文档」标签
      { path: 'api-docs', redirect: { path: '/access', query: { tab: 'docs' } } },
      {
        path: ':pathMatch(.*)*',
        name: 'not-found',
        component: () => import('@/views/NotFoundView.vue'),
        meta: ROUTE_META['not-found'],
      },
    ],
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
})

/**
 * 登录与身份守卫：公开页直接放行；未登录时先尝试用 refresh Cookie 恢复会话（页面刷新场景），
 * 恢复失败再跳转登录页并带上 redirect；已登录时把身份与页面不匹配的访问改去合适的页面（见 router/access.ts）。
 */
router.beforeEach(async (to) => {
  if (to.meta.public) {
    return true
  }
  const auth = useAuthStore()
  if (!auth.isAuthenticated && !(await auth.restore())) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  return accessRedirect(to, auth.user) ?? true
})

// 懒加载页面的 chunk 取不到（发版后旧页面、网络中断）时提示刷新，见 router/chunkError.ts
router.onError(handleRouterError)

// 浏览器标题：t() 读取当前语言，路由与对象名称都是响应式，三者任一变化都重新计算
watchEffect(() => {
  document.title = documentTitle(translateMetaKey(router.currentRoute.value.meta.title), objectName.value)
})

export default router
