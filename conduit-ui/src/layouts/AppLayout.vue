<script setup lang="ts">
/**
 * 登录后的整体布局：外壳恰好一屏高（100vh），侧栏固定在左侧、「收起菜单」钉在其底部，顶栏固定，只有右侧内容区（el-main）滚动。
 * 左侧侧栏：Logo、按身份给出的分组菜单（带图标，见 layouts/menu.ts），按路由 meta.menu 高亮；
 * 可折叠（偏好保存，窗口宽度 < 820px 时强制折叠），浅色/深色两种风格（偏好）。
 * 菜单分组可点标题折叠，状态记在外观偏好里；当前页面所在的分组折叠时标题高亮，「告警」分组折叠时徽标移到标题上。
 * 侧栏收成图标时不显示分组标题、所有菜单项都可见（组间以细线分隔）。菜单放不下时在 el-scrollbar 中滚动，滚动条悬停才显示。
 * 顶栏：左侧全局面包屑（路由 meta + 详情页对象名称），右侧外观设置、语言菜单（LanguageMenu）、租户名称、用户头像下拉（显示名称、角色、租户、个人设置、退出登录）。
 * 菜单、面包屑与顶栏文字都在 computed / 模板中按当前语言取词条，切换语言立即生效。
 * 顶栏下方：平台管理员代入租户时的提示条。页面渲染在 router-view；需要先改密码时弹出不可关闭的强制改密码对话框。
 * 会话身份变化（如代入的租户被停用、续期后退回平台管理员）时，按 router/access 的规则离开不匹配的页面。
 * V0.6-B：有 alarm.read 时「告警中心」旁显示「我的待处理」徽标（指派给我且未关闭，见 useMyAlarmCount，可见时每 60 秒刷新，
 * 为 0 不显示，身份变化与本人指派 / 关闭 / 重新打开后立即刷新）；点徽标进入告警中心的「指派给我」（query assignee=me），点菜单其他位置照常进入告警中心。
 */
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ArrowDown, ArrowRight, Brush, Expand, Fold } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { useCurrentPage } from '@/composables/useBreadcrumb'
import { useMediaQuery } from '@/composables/useMediaQuery'
import { useMyAlarmCount } from '@/composables/useMyAlarmCount'
import { canRead, canReadAlarm, canReadBatch, displayNameOf, permissionsOf, roleLabel, hasPermission } from '@/utils/permissions'
import { accessRedirect } from '@/router/access'
import ConduitLogo from '@/components/ConduitLogo.vue'
import AppearancePanel from '@/components/AppearancePanel.vue'
import ImpersonationBar from '@/components/ImpersonationBar.vue'
import ForcePasswordDialog from '@/components/ForcePasswordDialog.vue'
import PersonalSettingsDialog from '@/components/PersonalSettingsDialog.vue'
import LanguageMenu from '@/components/LanguageMenu.vue'
import { menuGroupsFor, type MenuGroup } from './menu'

const { t } = useI18n()
const auth = useAuthStore()
const ui = useUiStore()
const route = useRoute()
const router = useRouter()
const { breadcrumb } = useCurrentPage()
const narrow = useMediaQuery('(max-width: 819px)')
/** 个人设置对话框是否打开 */
const profileVisible = ref(false)

/** 是否折叠：窄屏强制折叠，否则按偏好 */
const collapsed = computed(() => narrow.value || ui.sidebarCollapsed)
/** 高亮的菜单：列表页与详情页通过 meta.menu 归到同一项 */
const activeMenu = computed(() => route.meta.menu ?? '')
/** 当前身份可见的菜单分组 */
const menuGroups = computed(() => menuGroupsFor(permissionsOf(auth.user), canReadBatch(auth.user), canReadAlarm(auth.user), canRead(auth.user, 'asset.read'), canRead(auth.user, 'dashboard.read'), canRead(auth.user, 'report.read'), hasPermission(auth.user, 'push.manage', true), hasPermission(auth.user, 'config.transfer', true)))
/** 分组的菜单项是否收起；侧栏收成图标时没有标题可点，一律显示 */
const isFolded = (group: MenuGroup) => !collapsed.value && ui.foldedGroups.includes(group.key)
/** 折叠的分组里是否有当前页面 */
const hidesActive = (group: MenuGroup) => isFolded(group) && group.items.some((i) => i.path === activeMenu.value)
/** 我的待处理告警数：只在有 alarm.read 时请求；身份（用户、租户、代入）变化时立即重取 */
const { count: mineCount } = useMyAlarmCount(
  computed(() => canReadAlarm(auth.user)),
  computed(() => `${auth.user?.username ?? ''}|${auth.user?.tenantCode ?? ''}|${auth.user?.impersonatedBy ?? ''}`),
)

/** 点徽标：进入告警中心并筛选「指派给我」 */
function openMine() {
  void router.push({ name: 'alarms', query: { assignee: 'me' } })
}

/** 用户菜单与头像显示的名称：显示名称，未设置时用用户名 */
const userName = computed(() => displayNameOf(auth.user))
/** 当前角色的名称（按当前语言） */
const roleText = computed(() => {
  const user = auth.user
  if (!user) return ''
  if (!user.authorizationEnforced) return roleLabel(user.role)
  if (user.tenantPermissions?.includes('tenant.manage')) return t('layout.roles.owner')
  if (user.tenantPermissions?.includes('role.manage')) return t('layout.roles.admin')
  return user.permissions?.some((p) => p.endsWith('.manage')) ? t('layout.roles.scoped') : t('layout.roles.viewer')
})
/** 头像文字：名称首字（大写） */
const avatarText = computed(() => (userName.value || '?').slice(0, 1).toUpperCase())

// 会话身份变化后，当前页面可能已不属于新身份（例如续期时代入被取消）
watch(
  () => auth.user,
  (user) => {
    if (!user) return
    const target = accessRedirect(route, user)
    if (target) {
      void router.replace(target)
    }
  },
)

/** 退出登录：无论登出请求是否成功，都回到登录页。 */
async function logout() {
  try {
    await auth.logout()
  } catch {
    // 登出请求失败也要回到登录页
  } finally {
    await router.replace({ name: 'login' })
  }
}

/** 用户下拉菜单的命令：profile 打开个人设置，logout 退出登录 */
function onCommand(command: string) {
  if (command === 'profile') {
    profileVisible.value = true
  } else if (command === 'logout') {
    void logout()
  }
}
</script>

<template>
  <el-container class="layout">
    <el-aside :width="collapsed ? 'var(--cd-sidebar-collapsed-width)' : 'var(--cd-sidebar-width)'" :class="['sidebar', `cd-sidebar--${ui.sidebarStyle}`]">
      <div class="brand">
        <ConduitLogo :size="28" :tone="ui.sidebarStyle === 'dark' ? 'dark-bg' : 'auto'" />
        <span v-if="!collapsed" class="brand-name">Conduit</span>
      </div>
      <el-scrollbar class="menu-scroll">
        <el-menu :default-active="activeMenu" :collapse="collapsed" :collapse-transition="false" router class="menu">
          <el-menu-item-group v-for="group in menuGroups" :key="group.key">
            <template #title>
              <button
                type="button"
                :class="['group-title', { 'is-active': hidesActive(group) }]"
                :aria-expanded="!isFolded(group)"
                :data-test="`menu-group-${group.key}`"
                @click="ui.toggleGroup(group.key)"
              >
                <span>{{ group.title }}</span>
                <el-badge
                  v-if="group.key === 'alarm' && isFolded(group) && mineCount > 0"
                  class="mine-badge"
                  :value="mineCount"
                  :max="99"
                  :title="t('layout.mineBadge')"
                  data-test="mine-badge"
                  @click.stop="openMine"
                />
                <el-icon class="group-arrow"><ArrowRight v-if="isFolded(group)" /><ArrowDown v-else /></el-icon>
              </button>
            </template>
            <el-menu-item v-for="item in isFolded(group) ? [] : group.items" :key="item.path" :index="item.path">
              <el-icon><component :is="item.icon" /></el-icon>
              <template #title>
                <span>{{ item.label }}</span>
                <el-badge
                  v-if="item.path === '/alarms' && mineCount > 0"
                  class="mine-badge"
                  :value="mineCount"
                  :max="99"
                  :title="t('layout.mineBadge')"
                  data-test="mine-badge"
                  @click.stop.prevent="openMine"
                />
              </template>
            </el-menu-item>
          </el-menu-item-group>
        </el-menu>
      </el-scrollbar>
      <div
        v-if="!narrow"
        class="collapse-toggle"
        role="button"
        tabindex="0"
        :title="collapsed ? t('layout.expand') : t('layout.collapse')"
        :aria-label="collapsed ? t('layout.expand') : t('layout.collapse')"
        @click="ui.toggleSidebar()"
        @keydown.enter="ui.toggleSidebar()"
        @keydown.space.prevent="ui.toggleSidebar()"
      >
        <el-icon><Expand v-if="collapsed" /><Fold v-else /></el-icon>
        <span v-if="!collapsed">{{ t('layout.collapse') }}</span>
      </div>
    </el-aside>

    <el-container class="main">
      <el-header class="header">
        <el-breadcrumb separator="/" class="breadcrumb">
          <el-breadcrumb-item v-for="(item, i) in breadcrumb" :key="i" :to="item.to">{{ item.label }}</el-breadcrumb-item>
        </el-breadcrumb>
        <div class="header-right">
          <el-popover trigger="click" placement="bottom-end" :width="300">
            <template #reference>
              <el-button circle :icon="Brush" :title="t('layout.appearance')" :aria-label="t('layout.appearance')" />
            </template>
            <AppearancePanel />
          </el-popover>
          <LanguageMenu />
          <el-tag v-if="auth.user?.tenantName" type="info" class="tenant">{{ auth.user.tenantName }}</el-tag>
          <el-dropdown trigger="click" @command="onCommand">
            <span class="user" role="button" tabindex="0" :aria-label="t('layout.userMenu')">
              <el-avatar :size="28">{{ avatarText }}</el-avatar>
              <el-icon><ArrowDown /></el-icon>
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item disabled>{{ userName }}</el-dropdown-item>
                <el-dropdown-item disabled>{{ t('layout.roleLine', { role: roleText }) }}</el-dropdown-item>
                <el-dropdown-item v-if="auth.user?.tenantName" disabled>{{ t('layout.tenantLine', { tenant: auth.user.tenantName }) }}</el-dropdown-item>
                <el-dropdown-item divided command="profile">{{ t('layout.profile') }}</el-dropdown-item>
                <el-dropdown-item command="logout">{{ t('layout.logout') }}</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>
      <ImpersonationBar />
      <el-main class="content">
        <router-view />
      </el-main>
    </el-container>
    <ForcePasswordDialog />
    <PersonalSettingsDialog v-model="profileVisible" />
  </el-container>
</template>

<style scoped>
.layout {
  height: 100vh;
  height: 100dvh;
  overflow: hidden;
}
.sidebar {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--cd-sidebar-bg);
  border-right: 1px solid var(--cd-sidebar-border);
  transition: width 0.2s;
}
.cd-sidebar--dark {
  --cd-sidebar-bg: var(--cd-sidebar-dark-bg);
  --cd-sidebar-text: var(--cd-sidebar-dark-text);
  --cd-sidebar-muted: var(--cd-sidebar-dark-muted);
  --cd-sidebar-hover: var(--cd-sidebar-dark-hover);
  --cd-sidebar-active-bg: var(--cd-sidebar-dark-active-bg);
  --cd-sidebar-active-text: var(--cd-sidebar-dark-active-text);
  --cd-sidebar-border: var(--cd-sidebar-dark-border);
}
.cd-sidebar--light {
  --cd-sidebar-bg: var(--cd-sidebar-light-bg);
  --cd-sidebar-text: var(--cd-sidebar-light-text);
  --cd-sidebar-muted: var(--cd-sidebar-light-muted);
  --cd-sidebar-hover: var(--cd-sidebar-light-hover);
  --cd-sidebar-active-bg: var(--cd-sidebar-light-active-bg);
  --cd-sidebar-active-text: var(--cd-sidebar-light-active-text);
  --cd-sidebar-border: var(--cd-sidebar-light-border);
}
.brand {
  height: var(--cd-header-height);
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  padding: 0 var(--cd-space-5);
  color: var(--cd-sidebar-text);
  font-size: 18px;
  font-weight: 600;
}
.menu-scroll {
  flex: 1;
  min-height: 0;
  --el-scrollbar-bg-color: var(--cd-sidebar-muted);
  --el-scrollbar-hover-bg-color: var(--cd-sidebar-muted);
}
.menu {
  border-right: none;
  --el-menu-bg-color: var(--cd-sidebar-bg);
  --el-menu-text-color: var(--cd-sidebar-text);
  --el-menu-hover-bg-color: var(--cd-sidebar-hover);
  --el-menu-active-color: var(--cd-sidebar-active-text);
  --el-menu-item-height: 40px;
}
.menu :deep(.el-menu-item.is-active) {
  background: var(--cd-sidebar-active-bg);
  color: var(--cd-sidebar-active-text);
}
.menu :deep(.el-menu-item-group__title) {
  padding: 0;
}
.menu.el-menu--collapse :deep(.el-menu-item-group__title) {
  display: none;
}
.menu.el-menu--collapse :deep(.el-menu-item-group + .el-menu-item-group) {
  border-top: 1px solid var(--cd-sidebar-hover);
}
.group-title {
  display: flex;
  align-items: center;
  width: 100%;
  /* 左缩进由 el-menu-item-group 的内联样式给出，与菜单项图标对齐 */
  padding: var(--cd-space-2) var(--cd-space-4) var(--cd-space-2) 0;
  border: 0;
  background: none;
  color: var(--cd-sidebar-muted);
  font: inherit;
  font-size: 12px;
  line-height: 18px;
  cursor: pointer;
}
.group-title:hover,
.group-title:focus-visible {
  color: var(--cd-sidebar-text);
}
.group-title.is-active {
  color: var(--el-color-primary);
}
.group-arrow {
  margin-left: auto;
}
.mine-badge {
  margin-left: var(--cd-space-2);
  line-height: 1;
  cursor: pointer;
}
.mine-badge :deep(.el-badge__content) {
  position: static;
  transform: none;
}
.collapse-toggle {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  padding: var(--cd-space-3) var(--cd-space-5);
  color: var(--cd-sidebar-muted);
  border-top: 1px solid var(--cd-sidebar-border);
  cursor: pointer;
}
.collapse-toggle:hover {
  color: var(--cd-sidebar-text);
  background: var(--cd-sidebar-hover);
}
.main {
  min-width: 0;
  min-height: 0;
}
.header {
  height: var(--cd-header-height);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
  background: var(--cd-panel-bg);
  border-bottom: 1px solid var(--el-border-color-light);
}
.breadcrumb {
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
}
.header-right {
  display: flex;
  align-items: center;
  gap: var(--cd-space-3);
  flex-shrink: 0;
}
.user {
  display: flex;
  align-items: center;
  gap: var(--cd-space-1);
  color: var(--el-text-color-regular);
  cursor: pointer;
}
.content {
  min-width: 0;
  min-height: 0;
  padding: var(--cd-space-4);
  overflow: auto;
  background: var(--cd-page-bg);
}
@media (max-width: 819px) {
  .tenant {
    display: none;
  }
  .content {
    padding: var(--cd-space-3);
  }
}
</style>
