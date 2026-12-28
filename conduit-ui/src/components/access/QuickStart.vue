<script setup lang="ts">
/**
 * 接入中心「快速开始」（V0.7-A 补充：接入中心 spec 第 4 节，文案原样）：设备接入五步与系统接入三步，每步一句说明加跳转按钮。
 * 跳到页面的按钮（产品、设备、API 密钥）只在当前身份能进入目标页时显示：路由访问规则 accessRedirect 放行，且产品 / 设备另需
 * product.read / device.read（canRead；平台管理员未代入时没有租户数据）；不能进入时只显示文字。
 * 跳到接入中心其他标签的按钮对所有身份显示，发出 navigate（{ tab, hash? }）由接入中心切换标签。
 */
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { accessRedirect } from '@/router/access'
import { ROUTE_META } from '@/router/meta'
import { canRead } from '@/utils/permissions'
import { headingSlug } from '@/utils/docLinks'
import { t, useLocaleRef } from '@/i18n'
import deviceDocZh from '../../../../docs/guides/zh/device-integration.md?raw'
import deviceDocEn from '../../../../docs/guides/en/device-integration.md?raw'

/** 接入中心的标签 */
type Tab = 'device' | 'api' | 'docs'
/** 跳转目标：页面（路由名）或接入中心标签 */
type Target = { page: 'products' | 'devices' | 'api-keys'; label: string } | { tab: Tab; hash?: string; label: string }

/** 一步：标题、说明（反引号内为代码）与跳转目标 */
interface Step {
  title: string
  text: string
  target: Target
}

const emit = defineEmits<{
  navigate: [target: { tab: Tab; hash?: string }]
}>()

const router = useRouter()
const auth = useAuthStore()

const locale = useLocaleRef()

/** 「设备接入」第 4 节（上报格式）的锚点：按当前语言那份说明的标题生成 */
const uplinkAnchor = computed(() =>
  headingSlug((locale.value === 'en' ? deviceDocEn : deviceDocZh).match(/^## (4\..*)$/m)?.[1] ?? ''),
)

/** 上报 topic 示例（花括号是文字本身，作为插值参数传入词条） */
const UPLINK_TOPIC = 'conduit/{productKey}/{deviceKey}/up/property'

/** 设备接入五步（随界面语言更新） */
const deviceSteps = computed<Step[]>(() => [
  { title: t('access.step.product'), text: t('access.step.productText'), target: { page: 'products', label: t('access.target.products') } },
  { title: t('access.step.device'), text: t('access.step.deviceText'), target: { page: 'devices', label: t('access.target.devices') } },
  { title: t('access.step.connect'), text: t('access.step.connectText'), target: { tab: 'device', label: t('access.target.deviceAccess') } },
  {
    title: t('access.step.report'),
    text: t('access.step.reportText', { topic: UPLINK_TOPIC }),
    target: { tab: 'device', hash: uplinkAnchor.value, label: t('access.target.deviceSection4') },
  },
  { title: t('access.step.view'), text: t('access.step.viewText'), target: { page: 'devices', label: t('access.target.devices') } },
])

/** 系统接入三步（随界面语言更新） */
const systemSteps = computed<Step[]>(() => [
  { title: t('access.step.createKey'), text: t('access.step.createKeyText'), target: { page: 'api-keys', label: t('access.target.apiKeys') } },
  { title: t('access.step.call'), text: t('access.step.callText'), target: { tab: 'api', label: t('access.target.systemAccess') } },
  { title: t('access.step.docs'), text: t('access.step.docsText'), target: { tab: 'docs', label: t('access.target.apiDocs') } },
])

/** 各页面目标当前身份能否进入 */
const canOpen = computed<Record<'products' | 'devices' | 'api-keys', boolean>>(() => {
  const user = auth.user
  return {
    products: accessRedirect({ meta: ROUTE_META.products }, user) === null && canRead(user, 'product.read'),
    devices: accessRedirect({ meta: ROUTE_META.devices }, user) === null && canRead(user, 'device.read'),
    'api-keys': accessRedirect({ meta: ROUTE_META['api-keys'] }, user) === null,
  }
})

/** 把说明拆成普通文字与代码片段（反引号内） */
function segments(text: string): { code: boolean; value: string }[] {
  return text.split('`').map((value, i) => ({ code: i % 2 === 1, value }))
}

/** 执行跳转 */
function go(target: Target): void {
  if ('page' in target) void router.push({ name: target.page })
  else emit('navigate', target.hash ? { tab: target.tab, hash: target.hash } : { tab: target.tab })
}

/** 按钮的 data-test：页面目标 go-<路由名>，标签目标 go-tab */
function testId(target: Target): string {
  return 'page' in target ? `go-${target.page}` : 'go-tab'
}

/** 是否显示按钮 */
function visible(target: Target): boolean {
  return 'page' in target ? canOpen.value[target.page] : true
}
</script>

<template>
  <div class="quick-start">
    <section v-for="group in [
      { title: $t('access.device'), steps: deviceSteps, test: 'device-step' },
      { title: $t('access.system'), steps: systemSteps, test: 'system-step' },
    ]" :key="group.title" class="group">
      <h3 class="group-title">{{ group.title }}</h3>
      <ol class="steps">
        <li v-for="(step, i) in group.steps" :key="step.title" class="step" :data-test="group.test">
          <span class="index">{{ i + 1 }}</span>
          <div class="content">
            <p class="text">
              <strong>{{ step.title }}</strong>{{ $t('access.sep') }}<template v-for="(s, k) in segments(step.text)" :key="k"><code v-if="s.code">{{ s.value }}</code><template v-else>{{ s.value }}</template></template>
            </p>
            <el-button v-if="visible(step.target)" :data-test="testId(step.target)" link type="primary" @click="go(step.target)">
              {{ step.target.label }} →
            </el-button>
            <span v-else class="muted">{{ $t('access.noAccess', { label: step.target.label }) }}</span>
          </div>
        </li>
      </ol>
    </section>
  </div>
</template>

<style scoped>
.quick-start {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(380px, 1fr));
  gap: var(--cd-space-5);
}
.group-title {
  margin: 0 0 var(--cd-space-3);
  font-size: 16px;
}
.steps {
  list-style: none;
  margin: 0;
  padding: 0;
}
.step {
  display: flex;
  gap: var(--cd-space-3);
  padding: var(--cd-space-3) 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.index {
  flex: 0 0 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--el-color-primary-light-8);
  color: var(--el-color-primary);
  font-weight: 600;
  text-align: center;
  line-height: 24px;
}
.content {
  flex: 1;
  min-width: 0;
}
.text {
  margin: 0 0 var(--cd-space-1);
  line-height: 1.7;
  color: var(--el-text-color-primary);
}
.text code {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  font-size: 12.5px;
  padding: 1px 4px;
  border-radius: var(--el-border-radius-small);
  background: var(--el-fill-color-light);
}
.muted {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
