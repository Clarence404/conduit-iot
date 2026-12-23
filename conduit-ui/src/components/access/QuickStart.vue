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

/** 「设备接入」第 4 节（上报格式）的锚点，与文档标题「4. 上报格式」对应 */
const UPLINK_ANCHOR = '4-上报格式'

const DEVICE_STEPS: Step[] = [
  { title: '建产品', text: '在「产品」中新建产品，定义物模型属性（测点、类型、单位）。', target: { page: 'products', label: '产品' } },
  { title: '建设备', text: '在产品下新建设备或「批量导入」，记下设备 Key 与设备密钥（密钥只显示一次）。', target: { page: 'devices', label: '设备' } },
  {
    title: '连接平台',
    text: '设备用 MQTT 连接平台，clientId 与 username 为设备 Key，password 为设备密钥；设备详情的「连接参数」列出地址、端口与 topic。',
    target: { tab: 'device', label: '设备接入' },
  },
  {
    title: '上报数据',
    text: '按物模型向 `conduit/{productKey}/{deviceKey}/up/property` 发布 JSON。',
    target: { tab: 'device', hash: UPLINK_ANCHOR, label: '设备接入 · 第 4 节' },
  },
  { title: '查看数据', text: '设备详情可看在线状态、最新值与历史曲线。', target: { page: 'devices', label: '设备' } },
]

const SYSTEM_STEPS: Step[] = [
  {
    title: '创建密钥',
    text: '在「API 密钥」中为自己（或专用集成账号）创建密钥，完整密钥只显示一次。',
    target: { page: 'api-keys', label: 'API 密钥' },
  },
  { title: '调用接口', text: '请求头带 `Authorization: Bearer cdk_…`，调用开放接口。', target: { tab: 'api', label: '系统接入' } },
  {
    title: '查阅文档',
    text: '在「接口文档」浏览全部开放接口并在线试调，或下载 OpenAPI 文档导入 Postman / Apifox。',
    target: { tab: 'docs', label: '接口文档' },
  },
]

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
      { title: '设备接入', steps: DEVICE_STEPS, test: 'device-step' },
      { title: '系统接入', steps: SYSTEM_STEPS, test: 'system-step' },
    ]" :key="group.title" class="group">
      <h3 class="group-title">{{ group.title }}</h3>
      <ol class="steps">
        <li v-for="(step, i) in group.steps" :key="step.title" class="step" :data-test="group.test">
          <span class="index">{{ i + 1 }}</span>
          <div class="content">
            <p class="text">
              <strong>{{ step.title }}</strong>：<template v-for="(s, k) in segments(step.text)" :key="k"><code v-if="s.code">{{ s.value }}</code><template v-else>{{ s.value }}</template></template>
            </p>
            <el-button v-if="visible(step.target)" :data-test="testId(step.target)" link type="primary" @click="go(step.target)">
              {{ step.target.label }} →
            </el-button>
            <span v-else class="muted">（{{ step.target.label }}：当前身份无权进入）</span>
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
