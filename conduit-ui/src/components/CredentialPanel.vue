<script setup lang="ts">
/**
 * 设备详情「凭据」标签（V0.4-B spec 7，?tab=credential）：
 * - 顶部：当前密钥生效时间、进行中的轮换（状态与剩余有效期）。
 * - 操作（canRotate 即 device.secret.rotate 时才渲染，只读身份隐藏而不是禁用）：
 *   「在线轮换」确认框说明新旧密钥并存、设备需支持协议、不能用于已泄露的密钥；设备离线（或接口返回 DEVICE_OFFLINE）时禁用并提示。
 *   「取消轮换」只在有进行中的轮换时出现。「重置密钥」确认框说明旧密钥立即失效、新密钥须线下写入设备，成功后经 SecretDialog 只展示一次。
 * - 轮换记录：useTable 服务端分页（每页 10 条），状态、原因、设备回执为中文。
 * - 有进行中的轮换时每 5 秒刷新一次（重读设备视图与当前记录页，setTimeout 链、不重叠），轮换结束即停；
 *   每次重读设备后发出 updated，由父组件更新信息卡。卸载或换设备时停止，迟到的响应按代数丢弃。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { credentialApi } from '@/api/credentials'
import { deviceApi } from '@/api/devices'
import { problemCode, problemMessage } from '@/api/errors'
import type { ActiveRotationView, DeviceView, RotationView } from '@/api/types'
import { deviceReplyText, remainingText, rotationErrorText, rotationReasonText, rotationStateMeta } from '@/utils/credential'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { confirmAction } from '@/utils/confirm'
import { t } from '@/i18n'
import SecretDialog from './SecretDialog.vue'

const props = defineProps<{ device: DeviceView; canRotate: boolean }>()
const emit = defineEmits<{ updated: [device: DeviceView] }>()

/** 进行中轮换的刷新间隔 */
const POLL_MS = 5000
/** 接口返回 DEVICE_OFFLINE 后的离线提示保持多久（页面上的在线状态不轮询，过后允许再试） */
const OFFLINE_HINT_MS = 10_000

const active = ref<ActiveRotationView | null>(props.device.activeRotation ?? null)
const secretUpdatedAt = ref<string | null>(props.device.secretUpdatedAt ?? null)
const busy = ref(false)
const offlineFromApi = ref(false)
let offlineTimer: ReturnType<typeof setTimeout> | undefined
const secretVisible = ref(false)
const secret = ref('')

const offline = computed(() => !props.device.online || offlineFromApi.value)
const activeMeta = computed(() => (active.value ? rotationStateMeta(active.value.state) : null))

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<RotationView>((p, s) =>
  credentialApi.list(props.device.deviceKey, p, s),
)

/* ---------- 进行中的轮换：每 5 秒刷新 ---------- */

let timer: ReturnType<typeof setTimeout> | undefined
let generation = 0

/** 停止刷新并让在途请求作废 */
function stopPolling() {
  generation++
  if (timer !== undefined) {
    clearTimeout(timer)
    timer = undefined
  }
}

/** 有进行中的轮换时安排下一轮刷新；已有计划时不重复安排 */
function schedule() {
  if (!active.value || timer !== undefined) return
  const gen = generation
  timer = setTimeout(async () => {
    timer = undefined
    if (gen !== generation) return
    await refresh(gen)
    if (gen === generation) schedule()
  }, POLL_MS)
}

/** 重读设备视图（进行中的轮换、密钥生效时间）与当前记录页；失败等下一轮 */
async function refresh(gen = generation) {
  try {
    const d = await deviceApi.get(props.device.deviceKey)
    if (gen !== generation) return
    active.value = d.activeRotation ?? null
    secretUpdatedAt.value = d.secretUpdatedAt ?? null
    emit('updated', d)
  } catch {
    // 下一轮再试
  }
  if (gen === generation) await load()
}

/* ---------- 操作 ---------- */

/** 记下接口返回的离线：显示提示，10 秒后自动解除 */
function markOffline() {
  clearOffline()
  offlineFromApi.value = true
  offlineTimer = setTimeout(clearOffline, OFFLINE_HINT_MS)
}

function clearOffline() {
  if (offlineTimer !== undefined) clearTimeout(offlineTimer)
  offlineTimer = undefined
  offlineFromApi.value = false
}

/** 发起在线轮换：确认后下发，成功即显示为等待确认并开始刷新；离线 409 显示离线提示 */
async function rotate() {
  if (busy.value || offline.value) return
  try {
    await confirmAction(t('credential.rotateConfirm'), t('credential.rotateTitle'), { type: 'warning', confirmButtonText: t('credential.startRotate') })
  } catch {
    return
  }
  busy.value = true
  try {
    const r = await credentialApi.issue(props.device.deviceKey)
    if (r.state === 'PENDING' || r.state === 'ACKED') active.value = { id: r.id, state: r.state, expiresAt: r.expiresAt ?? '' }
    ElMessage.success(t('credential.issued'))
    await load()
    schedule()
  } catch (e) {
    if (problemCode(e) === 'DEVICE_OFFLINE') markOffline()
    ElMessage.error(rotationErrorText(problemCode(e)) ?? problemMessage(e))
  } finally {
    busy.value = false
  }
}

/** 取消进行中的轮换（旧密钥继续有效）；已结束 409 时刷新 */
async function cancelRotation() {
  const current = active.value
  if (busy.value || !current) return
  busy.value = true
  try {
    await credentialApi.cancel(props.device.deviceKey, current.id)
    active.value = null
    ElMessage.success(t('credential.cancelled'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    busy.value = false
  }
  await refresh()
}

/** 重置密钥：确认后生成新密钥并只展示一次；进行中的在线轮换随之取消 */
async function resetSecret() {
  if (busy.value) return
  try {
    await confirmAction(t('credential.resetConfirm'), t('credential.resetSecret'), { type: 'warning', confirmButtonText: t('credential.reset') })
  } catch {
    return
  }
  busy.value = true
  try {
    const res = await deviceApi.resetSecret(props.device.deviceKey)
    secret.value = res.deviceSecret
    secretVisible.value = true
    active.value = null
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    busy.value = false
  }
  await refresh()
}

/** 父组件换了设备视图（同一台设备的更新或换设备）：同步顶部状态，换设备时重新加载记录 */
watch(
  () => props.device,
  (next, prev) => {
    active.value = next.activeRotation ?? null
    secretUpdatedAt.value = next.secretUpdatedAt ?? null
    if (prev && next.deviceKey !== prev.deviceKey) {
      stopPolling()
      clearOffline()
      void load()
    }
    schedule()
  },
)

onMounted(() => {
  void load()
  schedule()
})
onBeforeUnmount(() => {
  stopPolling()
  clearOffline()
})
</script>

<template>
  <div class="credential">
    <div class="summary">
      <div class="facts">
        <div>{{ $t('credential.secretSince') }}<span data-test="secret-updated">{{ formatDateTime(secretUpdatedAt) }}</span></div>
        <div data-test="active-rotation">
          {{ $t('credential.inProgress') }}
          <template v-if="active && activeMeta">
            <el-tag :type="activeMeta.tagType" size="small" disable-transitions>{{ activeMeta.label }}</el-tag>
            <span class="cd-muted remain">{{ remainingText(active.expiresAt) }}</span>
          </template>
          <span v-else class="cd-muted">{{ $t('credential.none') }}</span>
        </div>
      </div>
      <div v-if="canRotate" class="actions">
        <el-tooltip :disabled="!offline" :content="$t('credential.offlineTip')" placement="top">
          <span>
            <el-button type="primary" :disabled="offline || busy" @click="rotate">{{ $t('credential.rotate') }}</el-button>
          </span>
        </el-tooltip>
        <el-button v-if="active" :disabled="busy" @click="cancelRotation">{{ $t('credential.cancel') }}</el-button>
        <el-button type="warning" plain :disabled="busy" @click="resetSecret">{{ $t('credential.resetSecret') }}</el-button>
      </div>
    </div>
    <p v-if="canRotate && offline" class="offline cd-muted">{{ $t('credential.offlineHint') }}</p>
    <p class="cd-muted note">
      {{ $t('credential.note') }}
    </p>

    <el-skeleton v-if="!loaded" :rows="3" animated />
    <template v-else>
      <el-table v-loading="loading" data-test="rotation-table" :data="items" size="small">
        <el-table-column :label="$t('credential.status')" width="130">
          <template #default="{ row }">
            <el-tag :type="rotationStateMeta(row.state).tagType" size="small" disable-transitions>{{ rotationStateMeta(row.state).label }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="$t('credential.startedBy')" min-width="150">
          <template #default="{ row }">{{ row.createdByName ?? '—' }}</template>
        </el-table-column>
        <el-table-column :label="$t('credential.startedAt')" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column :label="$t('credential.completedAt')" width="170">
          <template #default="{ row }">{{ formatDateTime(row.completedAt) }}</template>
        </el-table-column>
        <el-table-column :label="$t('credential.reasonColumn')" min-width="140">
          <template #default="{ row }">{{ rotationReasonText(row.reason) }}</template>
        </el-table-column>
        <el-table-column :label="$t('credential.deviceReply')" min-width="160">
          <template #default="{ row }">{{ deviceReplyText(row.deviceCode, row.deviceMessage) }}</template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" :description="$t('common.loadFailed')" :image-size="64">
            <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
          </el-empty>
          <el-empty v-else :description="$t('credential.empty')" :image-size="64" />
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

    <!-- 关闭动画结束后丢弃明文，不让新密钥留在组件状态里 -->
    <SecretDialog v-model="secretVisible" :device-key="device.deviceKey" :secret="secret" @closed="secret = ''" />
  </div>
</template>

<style scoped>
.summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
}
.facts {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-1);
}
.remain {
  margin-left: var(--cd-space-2);
}
.actions {
  display: flex;
  gap: var(--cd-space-2);
}
.offline {
  margin: var(--cd-space-2) 0 0;
  color: var(--el-color-warning);
}
.note {
  margin: var(--cd-space-2) 0 var(--cd-space-3);
}
</style>
