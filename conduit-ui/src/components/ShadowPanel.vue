<script setup lang="ts">
/**
 * 设备详情「影子」标签（V0.4-A2 spec 7）：期望值表格、设置 / 编辑 / 清除、重新下发。
 * - 顶部：整台设备状态标签（EMPTY 显示「未设置期望值」；没有读最新值权限时 status 为 null，不显示状态标签）、
 *   待同步原因、「期望版本 · 设备已确认 · 最近下发（第 n 次）」，以及最近一次设备拒绝的提示。
 * - 表格每行一个期望属性：期望值（枚举显示标签、数值带单位）、上报值与时间（reportedVisible 为假时整列隐藏）、状态标签、修改人与时间、操作。
 *   拒绝原因显示在 rejection.property 指定的行，其余被牵连的行显示「同批修改被设备拒绝」。属性已不可写的行只能清除。
 * - 编辑区（内联，不弹窗）：「设置期望值」从可写但未设的属性中选，按类型生成控件（与指令参数表单一致）；保存带的 expectedVersion
 *   是<b>打开编辑区（编辑 / 选定属性）时</b>看到的版本，编辑期间轮询刷新了视图也不变，他人已修改时得到
 *   409 SHADOW_VERSION_CONFLICT，提示「影子已被他人修改」并刷新，不会静默覆盖。修改与重新下发返回的下发结果以消息提示。
 * - 「重新下发」只在至少一行可写且有期望值时显示（否则服务端返回 SHADOW_EMPTY，下发的文档里一个属性都没有）。
 * - 编辑相关按钮只在 canCommand 为真时渲染（只读身份隐藏而非禁用）；产品没有可写属性时显示空状态，有 product.manage 才显示引导按钮。
 * - 每 5 秒轮询（setTimeout 链，同时最多一个请求），页面不可见时跳过；卸载与切换设备后丢弃迟到的响应、清除计时器；
 *   轮询响应的版本低于当前显示的版本时丢弃（保存前发出、保存后才返回的旧响应）。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { shadowApi } from '@/api/shadow'
import { problemCode, problemMessage } from '@/api/errors'
import type {
  ShadowDispatch,
  ShadowPendingReason,
  ShadowPropertyDef,
  ShadowPropertyState,
  ShadowRow,
  ShadowStatus,
  ShadowView,
} from '@/api/types'
import { usePermission } from '@/composables/usePermission'
import { formatDateTime } from '@/utils/format'
import { formatRange } from '@/utils/thingModel'
import RelativeTime from './RelativeTime.vue'

const props = defineProps<{ deviceKey: string; productKey: string; canCommand: boolean }>()

const POLL_INTERVAL_MS = 5000

type TagType = 'success' | 'warning' | 'danger' | 'info'
const STATUS_META: Record<ShadowStatus, { label: string; tagType: TagType }> = {
  SYNCED: { label: '已同步', tagType: 'success' },
  PENDING: { label: '待同步', tagType: 'warning' },
  REJECTED: { label: '设备拒绝', tagType: 'danger' },
  EMPTY: { label: '未设置期望值', tagType: 'info' },
}
const ROW_STATE_META: Record<ShadowPropertyState, { label: string; tagType: TagType }> = {
  SYNCED: { label: '已同步', tagType: 'success' },
  PENDING: { label: '待同步', tagType: 'warning' },
  REJECTED: { label: '设备拒绝', tagType: 'danger' },
  NOT_WRITABLE: { label: '属性已不可写', tagType: 'info' },
}
const REASON_TEXT: Record<ShadowPendingReason, string> = {
  DEVICE_OFFLINE: '设备离线，上线后自动下发',
  AWAITING_ACK: '等待设备确认',
  VALUE_MISMATCH: '上报值与期望不符',
}

const router = useRouter()
const { can } = usePermission()
const canManageProduct = computed(() => can('product.manage', true))

const view = ref<ShadowView | null>(null)
const loaded = ref(false)
const failed = ref(false)
const saving = ref(false)

// 编辑区：editing 为正在编辑 / 设置的属性定义，editValue 为输入值；picking 为「设置期望值」打开了选择器
const editing = ref<ShadowPropertyDef | null>(null)
const picking = ref(false)
const editValue = ref<unknown>(undefined)
/** 打开编辑区时看到的影子版本，保存时作为 expectedVersion */
const editBaseVersion = ref<number | undefined>(undefined)

/* ---------- 加载与轮询 ---------- */

let generation = 0
let timer: ReturnType<typeof setTimeout> | undefined
let inflight = false

/**
 * 查询影子；返回前已切换设备或卸载（代数变化）则丢弃。silent 为真（轮询）时失败不提示、不改变已显示的内容，
 * 且版本低于当前显示版本的响应被丢弃（请求在保存前发出、保存后才返回）
 */
async function load(silent = false) {
  const gen = generation
  const key = props.deviceKey
  inflight = true
  try {
    const next = await shadowApi.get(key)
    if (gen !== generation) return
    if (silent && view.value && next.version < view.value.version) return
    view.value = next
    failed.value = false
  } catch (e) {
    if (gen !== generation) return
    if (!silent || !view.value) failed.value = true
    if (!silent) ElMessage.error(problemMessage(e))
  } finally {
    if (gen === generation) {
      loaded.value = true
      inflight = false
    }
  }
}

/** 排下一轮轮询：页面不可见或上一个请求未返回时跳过本轮，只重新排队 */
function scheduleNext() {
  const gen = generation
  timer = setTimeout(async () => {
    if (gen !== generation) return
    if (document.visibilityState !== 'hidden' && !inflight && !saving.value) await load(true)
    if (gen === generation) scheduleNext()
  }, POLL_INTERVAL_MS)
}

function stopPolling() {
  generation++
  inflight = false
  if (timer !== undefined) clearTimeout(timer)
  timer = undefined
}

function start() {
  view.value = null
  loaded.value = false
  failed.value = false
  saving.value = false
  closeEditor()
  void load()
  scheduleNext()
}

watch(
  () => props.deviceKey,
  () => {
    stopPolling()
    start()
  },
)
onMounted(start)
onBeforeUnmount(stopPolling)

/* ---------- 显示 ---------- */

const status = computed(() => (view.value?.status ? STATUS_META[view.value.status] : null))
const reasonText = computed(() => (view.value?.status === 'PENDING' && view.value.reason ? REASON_TEXT[view.value.reason] : ''))
const rows = computed(() => view.value?.properties ?? [])
const available = computed(() => view.value?.available ?? [])
/** 至少一行可写且有期望值：重新下发才有内容可发 */
const canResync = computed(() => rows.value.some((r) => r.writable && r.desired !== null && r.desired !== undefined))
/** 产品没有任何可写属性（既没有已设置的，也没有可设置的）：显示空状态 */
const noWritable = computed(() => loaded.value && !failed.value && rows.value.length === 0 && available.value.length === 0)

/** 数值与单位 / 枚举标签 / 布尔 / 文本的显示文案；空值为「—」；定义缺失（属性已删除）时原样显示 */
function valueText(def: Pick<ShadowRow, 'type' | 'unit' | 'enumItems' | 'decimals'>, v: unknown): string {
  if (v === null || v === undefined) return '—'
  if (def.type === 'ENUM') {
    const item = def.enumItems.find((i) => i.value === v)
    return item ? `${item.label}（${item.value}）` : String(v)
  }
  if (def.type === 'BOOL') return v === true ? '是' : v === false ? '否' : String(v)
  if (typeof v === 'number') {
    const n = def.decimals !== null && def.decimals !== undefined ? v.toFixed(def.decimals) : String(v)
    return def.unit ? `${n} ${def.unit}` : n
  }
  return String(v)
}

/** 行的状态标签：属性已不可写以 writable 为准（没有读最新值权限时 state 为 null）；其余取 state，没有则不显示 */
function rowMeta(row: ShadowRow) {
  if (!row.writable) return ROW_STATE_META.NOT_WRITABLE
  return row.state ? ROW_STATE_META[row.state] : null
}

/** 状态标签下的说明：待同步的原因，或设备拒绝的原因（指定行显示设备给出的原因，其余行提示同批被拒） */
function rowNote(row: ShadowRow): string {
  if (row.writable && row.state === 'PENDING' && row.reason) return REASON_TEXT[row.reason]
  if (row.writable && row.state === 'REJECTED') {
    const r = view.value?.rejection
    if (r && r.property === row.id) return `${r.message || '设备拒绝'}（错误码 ${r.code}）`
    return '同批修改被设备拒绝'
  }
  return ''
}

/** 数值范围与单位提示，如「0 ~ 100 %」 */
function numberHint(p: ShadowPropertyDef): string {
  const range = p.min !== null || p.max !== null ? formatRange(p.min, p.max) : ''
  return [range, p.unit ?? ''].filter(Boolean).join(' ')
}

/** 数字框的步长与精度（同指令参数表单）：INT 步长 1；DOUBLE 按小数位 n 取 10^-n，没有小数位时步长 0.1 */
function numberInput(p: ShadowPropertyDef): { step: number; precision: number | undefined } {
  if (p.type === 'INT') return { step: 1, precision: 0 }
  if (p.decimals === null || p.decimals === undefined) return { step: 0.1, precision: undefined }
  return { step: Number((10 ** -p.decimals).toFixed(p.decimals)), precision: p.decimals }
}

/* ---------- 编辑 ---------- */

/** 打开「设置期望值」：先从可写但未设置的属性中选择 */
function openSet() {
  picking.value = true
  editing.value = null
  editValue.value = undefined
}

/** 选定要设置的属性：记下此刻的版本作为保存时的 expectedVersion */
function pick(id: string) {
  editing.value = available.value.find((p) => p.id === id) ?? null
  editValue.value = undefined
  editBaseVersion.value = view.value?.version
}

/** 编辑已有期望值：用当前期望值回填，记下此刻的版本作为保存时的 expectedVersion */
function openEdit(row: ShadowRow) {
  if (!row.type) return
  picking.value = false
  editing.value = {
    id: row.id,
    name: row.name ?? row.id,
    type: row.type,
    unit: row.unit,
    min: row.min,
    max: row.max,
    decimals: row.decimals,
    enumItems: row.enumItems,
  }
  editValue.value = row.desired
  editBaseVersion.value = view.value?.version
}

function closeEditor() {
  editing.value = null
  picking.value = false
  editValue.value = undefined
  editBaseVersion.value = undefined
}

const canSave = computed(
  () => editing.value !== null && editValue.value !== undefined && editValue.value !== null && editValue.value !== '',
)

/** 下发结果的提示：SENT 已下发；DEVICE_OFFLINE 离线上线后自动下发；RETRY_PENDING 暂未成功将自动重试；其余（含 SUPERSEDED、UNCHANGED）按已保存 */
function notify(dispatch: ShadowDispatch | null) {
  if (dispatch === 'SENT') ElMessage.success('已下发')
  else if (dispatch === 'DEVICE_OFFLINE') ElMessage.warning('设备离线，上线后自动下发')
  else if (dispatch === 'RETRY_PENDING') ElMessage.warning('下发暂未成功，将自动重试')
  else ElMessage.success('已保存')
}

/**
 * 提交一次修改（保存、清除共用）：带 expectedVersion（保存用打开编辑区时的版本，清除用当前显示的版本）；成功后用返回的影子替换视图并提示下发结果；
 * 409 SHADOW_VERSION_CONFLICT 提示「影子已被他人修改」并刷新；其他错误提示服务端原因。切换设备 / 卸载后迟到的响应被丢弃。
 */
async function submit(desired: Record<string, unknown>, expectedVersion: number | undefined): Promise<boolean> {
  if (saving.value) return false
  const gen = generation
  saving.value = true
  try {
    const next = await shadowApi.patch(props.deviceKey, desired, expectedVersion)
    if (gen !== generation) return false
    view.value = next
    notify(next.dispatch)
    return true
  } catch (e) {
    if (gen !== generation) return false
    if (problemCode(e) === 'SHADOW_VERSION_CONFLICT') {
      ElMessage.warning('影子已被他人修改')
      closeEditor()
      await load()
    } else {
      ElMessage.error(problemMessage(e))
    }
    return false
  } finally {
    if (gen === generation) saving.value = false
  }
}

/** 保存编辑区的值 */
async function save() {
  const def = editing.value
  if (!def || !canSave.value) return
  if (await submit({ [def.id]: editValue.value }, editBaseVersion.value)) closeEditor()
}

/** 清除一个属性的期望值：平台不再管理它，设备保持当前值 */
async function clear(row: ShadowRow) {
  await submit({ [row.id]: null }, view.value?.version)
}

/** 重新下发：期望值内容不变、版本加一 */
async function resync() {
  if (saving.value) return
  const gen = generation
  saving.value = true
  try {
    const next = await shadowApi.resync(props.deviceKey)
    if (gen !== generation) return
    view.value = next
    notify(next.dispatch)
  } catch (e) {
    if (gen !== generation) return
    ElMessage.error(problemMessage(e))
  } finally {
    if (gen === generation) saving.value = false
  }
}

/** 引导到产品物模型的「属性」子标签设置可写属性 */
function gotoModel() {
  void router.push({ name: 'product-detail', params: { productKey: props.productKey }, query: { tab: 'model', model: 'properties' } })
}
</script>

<template>
  <div class="shadow-panel">
    <el-skeleton v-if="!loaded" :rows="4" animated />
    <el-empty v-else-if="failed && !view" description="加载失败，点击重试">
      <el-button type="primary" @click="() => load()">重试</el-button>
    </el-empty>
    <el-empty v-else-if="noWritable" description="该产品没有可写属性，设置可写属性后即可为设备设置期望值">
      <el-button v-if="canManageProduct" data-test="goto-model" type="primary" @click="gotoModel">去设置可写属性</el-button>
    </el-empty>
    <template v-else-if="view">
      <section class="summary">
        <el-tag v-if="status" data-test="status-tag" :type="status.tagType" disable-transitions>{{ status.label }}</el-tag>
        <span v-if="reasonText" data-test="status-reason" class="cd-muted">{{ reasonText }}</span>
        <span data-test="versions" class="cd-muted">
          期望版本 {{ view.version }} · 设备已确认 {{ view.ackedVersion }}
          <template v-if="view.lastSentAt">
            · 最近下发 <RelativeTime :value="view.lastSentAt" />（第 {{ view.sendAttempts }} 次）
          </template>
        </span>
        <span class="spacer" />
        <el-button v-if="canCommand" data-test="open-set" :disabled="available.length === 0" @click="openSet">设置期望值</el-button>
        <el-button v-if="canCommand && canResync" data-test="resync" :loading="saving" @click="resync">重新下发</el-button>
      </section>

      <el-alert
        v-if="view.rejection"
        data-test="rejection"
        type="error"
        show-icon
        :closable="false"
        :title="`设备拒绝了版本 ${view.rejection.version}：${view.rejection.message || '未说明原因'}（错误码 ${view.rejection.code}，${formatDateTime(view.rejection.at)}）`"
      />

      <section v-if="canCommand && (picking || editing)" data-test="editor" class="editor">
        <el-select
          v-if="picking && !editing"
          data-test="pick-select"
          placeholder="选择要设置的属性"
          class="pick"
          @update:model-value="pick"
        >
          <el-option v-for="p in available" :key="p.id" :label="`${p.name}（${p.id}）`" :value="p.id" />
        </el-select>
        <template v-if="editing">
          <span class="editor-label">{{ editing.name }}（{{ editing.id }}）</span>
          <el-radio-group v-if="editing.type === 'BOOL'" v-model="editValue as boolean | undefined">
            <el-radio :value="true">是（true）</el-radio>
            <el-radio :value="false">否（false）</el-radio>
          </el-radio-group>
          <el-select v-else-if="editing.type === 'ENUM'" v-model="editValue as number | undefined" placeholder="请选择" class="value-input">
            <el-option v-for="item in editing.enumItems" :key="item.value" :label="`${item.label}（${item.value}）`" :value="item.value" />
          </el-select>
          <template v-else-if="editing.type === 'INT' || editing.type === 'DOUBLE'">
            <el-input-number
              data-test="value-number"
              :model-value="editValue as number | undefined"
              :min="editing.min ?? undefined"
              :max="editing.max ?? undefined"
              :precision="numberInput(editing).precision"
              :step="numberInput(editing).step"
              controls-position="right"
              class="value-input"
              @update:model-value="(v: number | undefined) => (editValue = v)"
            />
            <span v-if="numberHint(editing)" class="cd-muted">{{ numberHint(editing) }}</span>
          </template>
          <el-input v-else :model-value="editValue as string | undefined" class="value-input" @update:model-value="(v: string) => (editValue = v)" />
          <el-button data-test="save" type="primary" :loading="saving" :disabled="!canSave" @click="save">保存</el-button>
        </template>
        <el-button data-test="cancel" @click="closeEditor">取消</el-button>
      </section>

      <el-table :data="rows" row-key="id">
        <el-table-column label="属性" min-width="170">
          <template #default="{ row }">
            <div>{{ row.name ?? '（属性已删除）' }}</div>
            <div class="cd-muted mono">{{ row.id }}</div>
          </template>
        </el-table-column>
        <el-table-column label="期望值" min-width="120">
          <template #default="{ row }"><span data-test="desired">{{ valueText(row, row.desired) }}</span></template>
        </el-table-column>
        <el-table-column v-if="view.reportedVisible" label="上报值" min-width="150">
          <template #default="{ row }">
            <span data-test="reported">{{ valueText(row, row.reported) }}</span>
            <div v-if="row.reportedTs" class="cd-muted"><RelativeTime :value="row.reportedTs" /></div>
          </template>
        </el-table-column>
        <el-table-column label="状态" min-width="200">
          <template #default="{ row }">
            <el-tag v-if="rowMeta(row)" data-test="row-state" :type="rowMeta(row)!.tagType" size="small" disable-transitions>
              {{ rowMeta(row)!.label }}
            </el-tag>
            <div v-if="rowNote(row)" data-test="row-note" class="cd-muted note">{{ rowNote(row) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="修改" min-width="150">
          <template #default="{ row }">
            <div>{{ row.updatedBy ?? '—' }}</div>
            <div class="cd-muted"><RelativeTime :value="row.updatedAt" /></div>
          </template>
        </el-table-column>
        <el-table-column v-if="canCommand" label="操作" width="120">
          <template #default="{ row }">
            <el-button v-if="row.writable" data-test="row-edit" link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button data-test="row-clear" link type="danger" :disabled="saving" @click="clear(row)">清除</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty description="尚未设置期望值" :image-size="64" />
        </template>
      </el-table>
    </template>
  </div>
</template>

<style scoped>
.shadow-panel {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-4);
}
.summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-3);
}
.spacer {
  flex: 1;
}
.editor {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-3);
  padding: var(--cd-space-3);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  background: var(--el-fill-color-light);
}
.editor-label {
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.pick {
  width: 280px;
}
.value-input {
  width: 220px;
}
.note {
  margin-top: 2px;
  font-size: 12px;
}
.mono {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  font-size: 12px;
}
</style>
