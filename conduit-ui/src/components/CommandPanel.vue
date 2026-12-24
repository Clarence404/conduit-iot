<script setup lang="ts">
/**
 * 设备详情「控制」标签（spec 7.2）：上方发送区，下方指令记录。
 * - 发送区只在 canCommand（device.command）为真时渲染，只读身份只看记录（隐藏，不禁用）。
 *   选服务后按参数定义生成表单：BOOL 单选、ENUM 下拉、INT / DOUBLE 数字框（带上下限、单位）、TEXT 输入框；只提交填了的参数，
 *   必填、范围等由服务端校验并一次列出全部错误。设备离线（online 为假，或接口返回 DEVICE_OFFLINE）时发送按钮禁用并提示「设备离线，无法下发」；
 *   接口返回的离线提示 10 秒后或下次尝试发送时自动解除。数字框按小数位取步长与精度。
 *   产品没有服务时显示空状态，引导到产品物模型的「服务」子标签。
 * - 指令记录用 useTable 服务端分页，可按状态筛选。发送成功后把该条插到列表顶部，
 *   并每 1 秒轮询它一次（setTimeout 链，同一条同时最多一个请求），到终态或超过「服务超时 + 35 秒」（覆盖清扫的 30 秒宽限期）即停；TIMED_OUT 之后仍可能被改写，靠手动查询刷新。
 * - 计时器在卸载（离开控制标签、离开页面）和 deviceKey 变化时全部清除；已在途的请求（含尚未返回的下发）按代数丢弃，
 *   不写回页面、不开始轮询。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { commandApi } from '@/api/commands'
import { serviceApi } from '@/api/services'
import { problemCode, problemMessage } from '@/api/errors'
import type { CommandStatus, CommandView, ServiceParam, ServiceView } from '@/api/types'
import { COMMAND_STATUSES, durationText, isTerminal, jsonText, operatorText, replyText, statusMeta } from '@/utils/commandStatus'
import { formatRange } from '@/utils/thingModel'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { t } from '@/i18n'
import FilterBar from './FilterBar.vue'

const props = defineProps<{ deviceKey: string; productKey: string; online: boolean; canCommand: boolean }>()

/**
 * 轮询间隔与服务超时之外的额外等待：35 秒 = server 清扫 PENDING 的 30 秒宽限期 + 5 秒余量。
 * 发送报告迟迟不到时，PENDING 要过了宽限期才变为「结果未知」，早停会让表格停在「待发送」。
 */
const POLL_INTERVAL_MS = 1000
const POLL_GRACE_SECONDS = 35
/** 接口返回 DEVICE_OFFLINE 后的离线提示保持多久：设备可能已重连，页面上的在线状态又不轮询，过后允许再试 */
const OFFLINE_HINT_MS = 10_000

const router = useRouter()

const services = ref<ServiceView[]>([])
const servicesLoaded = ref(false)
const servicesFailed = ref(false)
const selected = ref('')
const values = ref<Record<string, unknown>>({})
const sending = ref(false)
// 接口返回 DEVICE_OFFLINE：在线状态在页面上还没变时同样提示离线；10 秒后或下次尝试发送时自动解除
const offlineFromApi = ref(false)
let offlineTimer: ReturnType<typeof setTimeout> | undefined
const statusFilter = ref<CommandStatus | ''>('')
/** 状态筛选下拉：标签随界面语言 */
const statusOptions = computed(() => COMMAND_STATUSES.map((value) => ({ value, label: statusMeta(value, null).label })))

const currentService = computed(() => services.value.find((s) => s.identifier === selected.value) ?? null)
const offline = computed(() => !props.online || offlineFromApi.value)

const { items, total, page, size, loading, loaded, failed, load, search, onSizeChange, onPageChange } = useTable<CommandView>(
  (p, s) => commandApi.list(props.deviceKey, p, s, statusFilter.value || undefined),
)

/* ---------- 轮询 ---------- */

// 每条正在轮询的指令的下一次计时器；代数在全部停止时加一，之前发出的请求返回后被丢弃
const timers = new Map<string, ReturnType<typeof setTimeout>>()
let generation = 0

/** 停止全部轮询：清计时器并让在途请求作废 */
function stopPolling() {
  generation++
  for (const t of timers.values()) clearTimeout(t)
  timers.clear()
}

/**
 * 每秒查询一次该指令并就地刷新表格行，直到终态或超过 deadline（服务超时 + 35 秒）。
 * 查询失败不停止，下一秒再试；切换设备或卸载后（代数变化）不再请求、不再写页面。
 */
function poll(id: string, timeoutSeconds: number) {
  const gen = generation
  const key = props.deviceKey
  const deadline = Date.now() + (timeoutSeconds + POLL_GRACE_SECONDS) * 1000
  const schedule = () => timers.set(id, setTimeout(tick, POLL_INTERVAL_MS))
  const tick = async () => {
    timers.delete(id)
    if (gen !== generation || Date.now() >= deadline) return
    let latest: CommandView | null = null
    try {
      latest = await commandApi.get(key, id)
    } catch {
      // 下一秒再试
    }
    if (gen !== generation) return
    if (latest) {
      replaceRow(latest)
      if (isTerminal(latest.status)) return
    }
    if (Date.now() < deadline) schedule()
  }
  schedule()
}

/** 记下接口返回的离线：显示提示，10 秒后自动解除 */
function markOffline() {
  clearOffline()
  offlineFromApi.value = true
  offlineTimer = setTimeout(clearOffline, OFFLINE_HINT_MS)
}

/** 解除接口返回的离线提示并清掉它的计时器 */
function clearOffline() {
  if (offlineTimer !== undefined) {
    clearTimeout(offlineTimer)
    offlineTimer = undefined
  }
  offlineFromApi.value = false
}

/** 用最新的记录替换表格中同 id 的行；不在当前页时忽略 */
function replaceRow(next: CommandView) {
  const i = items.value.findIndex((c) => c.id === next.id)
  if (i >= 0) items.value.splice(i, 1, next)
}

/* ---------- 服务与表单 ---------- */

/** 加载产品的服务定义，默认选中第一个；产品切换后旧产品的迟到响应被丢弃 */
async function loadServices() {
  const productKey = props.productKey
  servicesFailed.value = false
  try {
    const list = await serviceApi.list(productKey)
    if (productKey !== props.productKey) return
    services.value = list
    if (!list.some((s) => s.identifier === selected.value)) {
      selected.value = list[0]?.identifier ?? ''
    }
  } catch (e) {
    if (productKey !== props.productKey) return
    servicesFailed.value = true
    ElMessage.error(problemMessage(e))
  } finally {
    if (productKey === props.productKey) servicesLoaded.value = true
  }
}

// 换服务时清空参数，避免把上一个服务的同名参数带过去
watch(selected, () => {
  values.value = {}
})

/** 参数标签：名称（标识） */
function paramLabel(p: ServiceParam): string {
  return p.name && p.name !== p.identifier ? t('history.named', { name: p.name, identifier: p.identifier }) : p.identifier
}

/** 数值参数的提示：范围与单位，如「0 ~ 100 %」；都没有时为空串 */
function numberHint(p: ServiceParam): string {
  const range = p.min !== null || p.max !== null ? formatRange(p.min, p.max) : ''
  return [range, p.unit ?? ''].filter(Boolean).join(' ')
}

/**
 * 数字框的步长与精度：INT 步长 1、精度 0；DOUBLE 按小数位 n 取步长 10^-n、精度 n，没有小数位时步长 0.1、不固定精度
 * （步长的小数位多于精度时 Element Plus 会告警）。
 */
function numberInput(p: ServiceParam): { step: number; precision: number | undefined } {
  if (p.dataType === 'INT') return { step: 1, precision: 0 }
  if (p.decimals === null || p.decimals === undefined) return { step: 0.1, precision: undefined }
  return { step: Number((10 ** -p.decimals).toFixed(p.decimals)), precision: p.decimals }
}

/** 只收集填了的参数（未选、清空、空串都不提交），由服务端按定义校验必填与范围 */
function collectParams(service: ServiceView): Record<string, unknown> {
  const out: Record<string, unknown> = {}
  for (const p of service.inputParams) {
    const v = values.value[p.identifier]
    if (v === undefined || v === null || v === '') continue
    out[p.identifier] = v
  }
  return out
}

/**
 * 下发当前服务。成功后把记录插到列表顶部（不在第 1 页或有筛选时回到第 1 页、清筛选重新加载）并开始轮询；
 * DEVICE_OFFLINE 显示离线提示；COMMAND_DISPATCH_UNCERTAIN 表示记录已建、结果未知，提示后刷新列表；其他错误提示服务端原因。
 * 等待响应期间面板被卸载或切换了设备（代数变化）时，什么都不做：不插行、不轮询、不提示。
 */
async function send() {
  clearOffline()
  const service = currentService.value
  if (!service || sending.value || offline.value) return
  const key = props.deviceKey
  const gen = generation
  sending.value = true
  try {
    const issued = await commandApi.issue(key, service.identifier, collectParams(service))
    if (gen !== generation) return
    ElMessage.success(t('command.issued'))
    if (page.value === 1 && !statusFilter.value) {
      items.value = [issued, ...items.value.filter((c) => c.id !== issued.id)].slice(0, size.value)
      total.value += 1
    } else {
      statusFilter.value = ''
      await search()
      if (gen !== generation) return
    }
    poll(issued.id, service.timeoutSeconds)
  } catch (e) {
    if (gen !== generation) return
    const code = problemCode(e)
    if (code === 'DEVICE_OFFLINE') {
      markOffline()
    } else if (code === 'COMMAND_DISPATCH_UNCERTAIN') {
      ElMessage.warning(problemMessage(e))
      void load()
    } else {
      ElMessage.error(problemMessage(e))
    }
  } finally {
    if (gen === generation) sending.value = false
  }
}

/** 引导到产品物模型的「服务」子标签 */
function gotoServices() {
  void router.push({ name: 'product-detail', params: { productKey: props.productKey }, query: { tab: 'model', model: 'services' } })
}

function resetFilter() {
  statusFilter.value = ''
  void search()
}

/** 切换设备：停掉旧设备的轮询，清表单状态，按新设备重新加载记录 */
watch(
  () => props.deviceKey,
  () => {
    stopPolling()
    clearOffline()
    sending.value = false
    values.value = {}
    statusFilter.value = ''
    void search()
  },
)
watch(() => props.productKey, () => void loadServices())
// 页面上的在线状态变了，以它为准
watch(
  () => props.online,
  () => clearOffline(),
)

onMounted(() => {
  void loadServices()
  void load()
})
onBeforeUnmount(() => {
  stopPolling()
  clearOffline()
})
</script>

<template>
  <div class="command-panel">
    <section v-if="canCommand" class="send-area">
      <el-skeleton v-if="!servicesLoaded" :rows="2" animated />
      <el-empty v-else-if="servicesFailed" :description="$t('command.loadServicesFailed')" :image-size="64">
        <el-button type="primary" @click="loadServices">{{ $t('common.retry') }}</el-button>
      </el-empty>
      <el-empty v-else-if="services.length === 0" :description="$t('command.noServices')" :image-size="64">
        <el-button data-test="goto-services" type="primary" @click="gotoServices">{{ $t('command.gotoServices') }}</el-button>
      </el-empty>
      <el-form v-else data-test="command-send" label-width="140px" class="send-form" @submit.prevent="send">
        <el-form-item :label="$t('command.service')" required>
          <el-select v-model="selected" class="service-select">
            <el-option
              v-for="s in services"
              :key="s.identifier"
              :label="$t('history.named', { name: s.name, identifier: s.identifier })"
              :value="s.identifier"
            />
          </el-select>
          <span v-if="currentService" class="cd-muted hint">{{ $t('command.timeout', { n: currentService.timeoutSeconds }) }}</span>
        </el-form-item>
        <p v-if="currentService?.description" class="cd-muted description">{{ currentService.description }}</p>
        <template v-if="currentService">
          <el-form-item
            v-for="p in currentService.inputParams"
            :key="`${currentService.identifier}.${p.identifier}`"
            :label="paramLabel(p)"
            :required="p.required"
            :data-test="`param-${p.identifier}`"
          >
            <el-radio-group v-if="p.dataType === 'BOOL'" v-model="values[p.identifier]">
              <el-radio :value="true">{{ $t('param.boolTrue') }}</el-radio>
              <el-radio :value="false">{{ $t('param.boolFalse') }}</el-radio>
            </el-radio-group>
            <el-select v-else-if="p.dataType === 'ENUM'" v-model="values[p.identifier]" clearable :placeholder="$t('param.choose')" class="param-input">
              <el-option v-for="item in p.enumItems ?? []" :key="item.value" :label="$t('history.named', { name: item.label, identifier: item.value })" :value="item.value" />
            </el-select>
            <template v-else-if="p.dataType === 'INT' || p.dataType === 'DOUBLE'">
              <el-input-number
                :model-value="values[p.identifier] as number | undefined"
                @update:model-value="(v: number | undefined) => (values[p.identifier] = v)"
                :min="p.min ?? undefined"
                :max="p.max ?? undefined"
                :precision="numberInput(p).precision"
                :step="numberInput(p).step"
                controls-position="right"
                class="param-input"
              />
              <span v-if="numberHint(p)" class="cd-muted hint">{{ numberHint(p) }}</span>
            </template>
            <el-input
              v-else
              :model-value="values[p.identifier] as string | undefined"
              class="param-input"
              @update:model-value="(v: string) => (values[p.identifier] = v)"
            />
          </el-form-item>
          <p v-if="currentService.inputParams.length === 0" class="cd-muted description">{{ $t('command.noParams') }}</p>
        </template>
        <el-form-item>
          <el-button
            data-test="command-submit"
            type="primary"
            native-type="submit"
            :loading="sending"
            :disabled="offline || !currentService"
          >
            {{ $t('command.send') }}
          </el-button>
          <span v-if="offline" class="offline-hint">{{ $t('command.offline') }}</span>
        </el-form-item>
      </el-form>
    </section>

    <section class="records">
      <h3 class="records-title">{{ $t('command.records') }}</h3>
      <FilterBar @search="search" @reset="resetFilter">
        <el-form-item :label="$t('command.statusLabel')">
          <el-select v-model="statusFilter" clearable :placeholder="$t('common.all')" class="status-select">
            <el-option v-for="o in statusOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
      </FilterBar>
      <el-skeleton v-if="!loaded" :rows="4" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id">
          <el-table-column :label="$t('command.time')" width="170">
            <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column :label="$t('command.service')" min-width="160">
            <template #default="{ row }">
              <div>{{ row.serviceName ?? $t('command.serviceDeleted') }}</div>
              <div class="cd-muted mono">{{ row.service }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('command.params')" min-width="160" show-overflow-tooltip>
            <template #default="{ row }"><span class="mono">{{ jsonText(row.params) }}</span></template>
          </el-table-column>
          <el-table-column :label="$t('command.statusLabel')" width="190">
            <template #default="{ row }">
              <el-tag :type="statusMeta(row.status, row.failureReason).tagType" size="small" disable-transitions>
                {{ statusMeta(row.status, row.failureReason).label }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('command.duration')" width="100">
            <template #default="{ row }">{{ durationText(row) }}</template>
          </el-table-column>
          <el-table-column :label="$t('command.reply')" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">{{ replyText(row) }}</template>
          </el-table-column>
          <el-table-column :label="$t('command.operator')" width="150" show-overflow-tooltip>
            <template #default="{ row }">{{ operatorText(row) }}</template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else :description="statusFilter ? $t('command.emptyFiltered') : $t('command.empty')" />
          </template>
        </el-table>
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="size"
          class="cd-pager"
          layout="total, sizes, prev, pager, next"
          :page-sizes="PAGE_SIZES"
          :total="total"
          @current-change="onPageChange"
          @size-change="onSizeChange"
        />
      </template>
    </section>
  </div>
</template>

<style scoped>
.command-panel {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-4);
}
.send-area {
  padding-bottom: var(--cd-space-4);
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.send-form {
  max-width: 720px;
}
.service-select {
  width: 280px;
}
.param-input {
  width: 220px;
}
.status-select {
  width: 140px;
}
.hint {
  margin-left: var(--cd-space-3);
  font-size: 12px;
}
.description {
  margin: 0 0 var(--cd-space-3) 140px;
  font-size: 12px;
}
.offline-hint {
  margin-left: var(--cd-space-3);
  color: var(--el-color-warning);
}
.records-title {
  margin: 0 0 var(--cd-space-3);
  font-size: 15px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.mono {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  font-size: 12px;
}
</style>
