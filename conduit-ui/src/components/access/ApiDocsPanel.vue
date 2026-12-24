<script setup lang="ts">
/**
 * 接入中心「接口文档」标签（V0.7-A 补充；原独立页 /api-docs 已并入接入中心，旧地址重定向到 /access?tab=docs）。所有登录身份可见。
 * 经共用的 axios 实例取 /api/v1/openapi.json（与「下载 OpenAPI 文档」同一份按开放清单过滤的文档，带当前令牌），
 * 同时按需加载 swagger-ui（独立 chunk），以 spec 渲染，不让 swagger-ui 自己按 URL 拉文档（它带不上内存中的令牌）。
 * 在线试调：requestInterceptor 在请求没有 Authorization 时补当前登录令牌；Authorize 里填了 cdk_… 密钥时不覆盖；没有 Accept-Language 时补当前界面语言。
 * 令牌只在内存中使用：persistAuthorization 关闭，不写 localStorage；showMutatedRequest 关闭，试调后的 curl 片段不含注入的登录令牌；卸载页面时清空渲染节点。试调请求不经 axios，401 不自动刷新，说明文字提示刷新页面。
 * 错误：文档加载失败经 apiKeyErrorMessage 显示原因，swagger-ui 加载失败显示固定文案，均可重试。
 * 平台管理员本人另有「平台接口 / 租户接口」切换（缺省平台接口，对平台密钥 cdp_… 开放的那些）；其他身份只有租户接口，看不到切换。
 * 接口说明暂只有中文版：英文界面在顶部显示提示。
 * swagger-ui 只有浅色样式，渲染区放在固定浅色背景的卡片里（深色主题下同样可读）；隐藏顶部栏（不使用 standalone 布局）与 Servers 下拉。
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Download } from '@element-plus/icons-vue'
import { downloadOpenApi, fetchOpenApi, type OpenApiScope } from '@/api/apiKeys'
import { usePermission } from '@/composables/usePermission'
import { useAuthStore } from '@/stores/auth'
import { currentLocale, t, useLocaleRef } from '@/i18n'
import { apiKeyErrorMessage } from '@/utils/apiKeyErrors'
import { withLoginToken } from '@/utils/swaggerAuth'
import { loadSwaggerUI } from '@/utils/swaggerLoader'

const auth = useAuthStore()
const { isPlatformAdmin } = usePermission()
/** 当前显示哪份文档；只有平台管理员能切换 */
const scope = ref<OpenApiScope>(isPlatformAdmin.value ? 'platform' : 'tenant')
/** 接口文档的接口说明来自后端（中文），英文界面在顶部提示 */
const locale = useLocaleRef()

/** 加载状态：loading 显示骨架屏，error 显示错误与重试，ready 显示渲染区 */
const state = ref<'loading' | 'error' | 'ready'>('loading')
/** 错误时给用户看的文案 */
const errorText = ref('')
/** swagger-ui 的渲染节点；一直存在（v-show），保证渲染时可用 */
const container = ref<HTMLElement | null>(null)
/** 已卸载：之后返回的异步结果一律丢弃 */
let disposed = false
/** 加载代数：重试时递增，旧一轮的迟到结果丢弃 */
let generation = 0

/** 清空渲染节点（重新渲染前与卸载时） */
function clearContainer(): void {
  if (container.value) container.value.innerHTML = ''
}

/**
 * 加载并渲染：并行取文档与加载 swagger-ui，文档失败优先提示（更可能可重试），其次是组件加载失败。
 * 成功后以 spec 调用 SwaggerUI；选项固定（不深链、全部折叠、不展开模型、不默认试调、不持久化令牌）。
 */
async function load(): Promise<void> {
  const current = ++generation
  state.value = 'loading'
  errorText.value = ''
  clearContainer()
  const [doc, ui] = await Promise.allSettled([fetchOpenApi(scope.value), loadSwaggerUI()])
  if (disposed || current !== generation) return
  if (doc.status === 'rejected') {
    errorText.value = apiKeyErrorMessage(doc.reason)
    state.value = 'error'
    return
  }
  if (ui.status === 'rejected' || !container.value) {
    errorText.value = t('access.docsComponentFailed')
    state.value = 'error'
    return
  }
  state.value = 'ready'
  try {
    ui.value({
      spec: doc.value,
      domNode: container.value,
      deepLinking: false,
      docExpansion: 'none',
      defaultModelsExpandDepth: 0,
      tryItOutEnabled: false,
      persistAuthorization: false,
      // curl 片段显示拦截前的请求：注入的登录令牌不出现在可复制的命令里
      showMutatedRequest: false,
      requestInterceptor: withLoginToken(() => auth.token, currentLocale),
    })
  } catch {
    clearContainer()
    errorText.value = t('access.docsComponentFailed')
    state.value = 'error'
  }
}

const downloading = ref(false)

/** 下载 OpenAPI 文档（同 API 密钥页），失败时提示原因 */
async function download(): Promise<void> {
  downloading.value = true
  try {
    await downloadOpenApi(scope.value)
  } catch (e) {
    ElMessage.error(apiKeyErrorMessage(e))
  } finally {
    downloading.value = false
  }
}

onMounted(() => {
  void load()
})

/** 切换文档即重新加载；上一份的迟到结果由加载代数丢弃 */
watch(scope, () => void load())

onBeforeUnmount(() => {
  disposed = true
  clearContainer()
})
</script>

<template>
  <div>
    <el-alert v-if="locale === 'en'" class="doc-notice" data-test="chinese-only" type="info" :closable="false" show-icon :title="$t('language.chineseOnlyNotice')" />
    <div class="toolbar">
      <el-radio-group v-if="isPlatformAdmin" v-model="scope" data-test="docs-scope">
        <el-radio-button value="platform">{{ $t('access.docsPlatform') }}</el-radio-button>
        <el-radio-button value="tenant">{{ $t('access.docsTenant') }}</el-radio-button>
      </el-radio-group>
      <p class="intro" data-test="intro">{{ $t(scope === 'platform' ? 'access.docsPlatformIntro' : 'access.docsIntro') }}</p>
      <el-button data-test="download-openapi" :icon="Download" :loading="downloading" @click="download">{{ $t('apiKey.download') }}</el-button>
    </div>

    <div class="panel-body">
      <el-skeleton v-if="state === 'loading'" :rows="8" animated />
      <el-result v-else-if="state === 'error'" data-test="load-error" icon="error" :title="errorText">
        <template #extra>
          <el-button data-test="retry" type="primary" @click="load">{{ $t('common.retry') }}</el-button>
        </template>
      </el-result>
      <div v-show="state === 'ready'" class="api-docs-card">
        <div ref="container" data-test="swagger" />
      </div>
    </div>
  </div>
</template>

<style scoped>
.doc-notice {
  margin-bottom: var(--cd-space-3);
}
.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--cd-space-3);
  margin-bottom: var(--cd-space-3);
}
.intro {
  flex: 1;
  min-width: 280px;
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--el-text-color-secondary);
}
/*
 * 唯一的固定颜色例外：swagger-ui 只有浅色样式（文字、代码块、方法色块都按白底设计），
 * 深色主题下若跟随 --el-bg-color 会出现深底深字，故渲染区固定白底。
 */
.api-docs-card {
  background: #fff;
  border-radius: var(--el-border-radius-base);
  padding: var(--cd-space-2) 0;
}
/* 隐藏 Servers 下拉（文档的 servers 固定为 /，没有可选项）；保留同一行的 Authorize 按钮。选择器写全路径，否则优先级低于 swagger-ui 自带的 display: flex */
.api-docs-card :deep(.swagger-ui .scheme-container .schemes > .schemes-server-container) {
  display: none;
}
/* swagger-ui 自带的信息区外边距在卡片内偏大 */
.api-docs-card :deep(.swagger-ui .info) {
  margin: var(--cd-space-3) 0;
}
</style>
