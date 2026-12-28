<script setup lang="ts">
/**
 * 接入中心（V0.7-A 补充，`/access`，菜单「开放集成 → 接入中心」，平台管理员、租户用户、代入身份都可进）。
 * 四个标签：快速开始（缺省）/ 设备接入（渲染 docs/guides/zh/device-integration.md）/ 系统接入（渲染 docs/guides/zh/open-api.md，页首「API 密钥」入口）/
 * 接口文档（ApiDocsPanel，swagger-ui）。当前标签由 query tab 推出（非法值回落快速开始，前进 / 后退即切换），点标签以 replace 写回，
 * 快速开始不带 tab。两份文档在构建时以原文导入（?raw），与仓库文档是同一份，英文界面用 docs/guides/en/ 下的英文版；标签内容首次打开时才渲染（接口文档标签此时才加载 swagger-ui）。
 * 快速开始与文档内链接跳到其他标签时可带锚点：先等 query 改完（标签切换），文档在标签可见后才滚动到该标题；
 * 每次跳转带新的 nonce，同一锚点再次跳转也会再滚动。
 * 页内滚动：页面占满内容区高度，页面头与标签栏固定，只有当前标签的内容区（ScrollArea / MarkdownDoc 的正文滚动区）滚动，
 * 锚点滚动也只作用于该滚动区；各滚动区滚过 150 像素后显示「回到顶部」。
 */
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Key } from '@element-plus/icons-vue'
import deviceDocZh from '../../../docs/guides/zh/device-integration.md?raw'
import apiDocZh from '../../../docs/guides/zh/open-api.md?raw'
import deviceDocEn from '../../../docs/guides/en/device-integration.md?raw'
import apiDocEn from '../../../docs/guides/en/open-api.md?raw'
import { useLocaleRef } from '@/i18n'
import { useAuthStore } from '@/stores/auth'
import { accessRedirect } from '@/router/access'
import { ROUTE_META } from '@/router/meta'
import PageHeader from '@/components/PageHeader.vue'
import QuickStart from '@/components/access/QuickStart.vue'
import MarkdownDoc from '@/components/access/MarkdownDoc.vue'
import ApiDocsPanel from '@/components/access/ApiDocsPanel.vue'
import ScrollArea from '@/components/access/ScrollArea.vue'

type Tab = 'quick' | 'device' | 'api' | 'docs'
const TABS: readonly Tab[] = ['quick', 'device', 'api', 'docs']

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

/** 两份说明按界面语言取中文版或英文版，切换语言立即更换 */
const locale = useLocaleRef()
const deviceDoc = computed(() => (locale.value === 'en' ? deviceDocEn : deviceDocZh))
const apiDoc = computed(() => (locale.value === 'en' ? apiDocEn : apiDocZh))

/** 当前标签：由 query 推出；设置时以 replace 写回 query（快速开始去掉 tab），不产生历史记录 */
const activeTab = computed<Tab>({
  get: () => {
    const tab = route.query.tab
    return typeof tab === 'string' && (TABS as readonly string[]).includes(tab) ? (tab as Tab) : 'quick'
  },
  set: (tab) => {
    const query = { ...route.query }
    if (tab === 'quick') delete query.tab
    else query.tab = tab
    void router.replace({ query })
  },
})

/** 各文档标签待滚动到的锚点（跳转时设置，nonce 每次跳转递增） */
const anchors = ref<Partial<Record<Tab, { id: string; nonce: number }>>>({})
let nonce = 0

/**
 * 跳到某个标签，可带锚点（来自快速开始或文档内链接）。先以 replace 改 query 并等导航完成，再登记锚点：
 * 文档组件在自己的标签可见（active）后才滚动，避免对仍隐藏的面板调用 scrollIntoView。
 */
async function navigate(target: { tab: Tab; hash?: string }): Promise<void> {
  const query = { ...route.query }
  if (target.tab === 'quick') delete query.tab
  else query.tab = target.tab
  await router.replace({ query })
  if (target.hash) anchors.value = { ...anchors.value, [target.tab]: { id: target.hash, nonce: ++nonce } }
}

/** 系统接入页首的「API 密钥」入口：当前身份能进入 API 密钥页才显示（平台管理员与代入身份不能） */
const canOpenApiKeys = computed(() => accessRedirect({ meta: ROUTE_META['api-keys'] }, auth.user) === null)
</script>

<template>
  <div class="access-center">
    <PageHeader :title="$t('access.title')" :subtitle="$t('access.subtitle')" />
    <el-card shadow="never" class="access-card">
      <el-tabs v-model="activeTab" class="access-tabs">
        <el-tab-pane :label="$t('access.quick')" name="quick" lazy>
          <ScrollArea>
            <QuickStart @navigate="navigate" />
          </ScrollArea>
        </el-tab-pane>
        <el-tab-pane :label="$t('access.device')" name="device" lazy>
          <MarkdownDoc :source="deviceDoc" :anchor="anchors.device" :active="activeTab === 'device'" @navigate="navigate" />
        </el-tab-pane>
        <el-tab-pane :label="$t('access.system')" name="api" lazy>
          <MarkdownDoc :source="apiDoc" :anchor="anchors.api" :active="activeTab === 'api'" @navigate="navigate">
            <div v-if="canOpenApiKeys" class="api-entry">
              <el-button data-test="open-api-keys" type="primary" :icon="Key" @click="router.push({ name: 'api-keys' })">{{ $t('access.toApiKeys') }}</el-button>
            </div>
          </MarkdownDoc>
        </el-tab-pane>
        <el-tab-pane :label="$t('access.docs')" name="docs" lazy>
          <ScrollArea>
            <ApiDocsPanel />
          </ScrollArea>
        </el-tab-pane>
      </el-tabs>
    </el-card>
  </div>
</template>

<style scoped>
/* 页面占满 el-main 的可用高度：页面头与标签栏固定，标签内容区占满其余高度、自己滚动 */
.access-center {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.access-card {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.access-card :deep(.el-card__body) {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.access-tabs {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.access-tabs :deep(.el-tabs__content) {
  flex: 1;
  min-height: 0;
}
.access-tabs :deep(.el-tab-pane) {
  height: 100%;
}
.api-entry {
  margin-bottom: var(--cd-space-3);
}
</style>
