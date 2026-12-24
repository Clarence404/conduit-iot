<script setup lang="ts">
/**
 * 设备详情「固件」标签（V0.4-C spec 7，?tab=firmware）：
 * - 顶部：当前固件版本（未上报为「—」）与版本变更时间；进行中的升级（目标版本、步骤中文：等待设备响应 / 下载中 / 校验中 / 安装中，
 *   百分比进度条、剩余有效期）。
 * - 操作（canCommand 即 device.command 且设备未退役时才渲染，只读身份隐藏而不是禁用）：
 *   「升级固件」打开对话框选固件包（与当前版本相同的包不可选并注明「已是此版本」）与有效期；设备离线（或接口返回 DEVICE_OFFLINE）时禁用并提示。
 *   「取消升级」只在有进行中的升级时出现，确认框写明令牌失效、不撤回设备上已开始的安装。
 * - 升级记录：useTable 服务端分页（每页 10 条），状态中文（已通知 / 升级中 / 成功 / 失败 / 结果未知 / 已取消）、版本变化、原因与设备回执。
 * - 有进行中的升级时每 3 秒刷新（重读设备视图与当前记录页，setTimeout 链、不重叠），升级结束即停；每次重读设备后发出 updated，
 *   由父组件更新信息卡。卸载或换设备时停止，迟到的响应按代数丢弃。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { firmwareApi, otaUpgradeApi } from '@/api/ota'
import { deviceApi } from '@/api/devices'
import { problemCode, problemMessage } from '@/api/errors'
import type { ActiveUpgradeView, DeviceView, FirmwarePackageView, UpgradeView } from '@/api/types'
import { deviceReplyText, remainingText } from '@/utils/credential'
import { formatDateTime } from '@/utils/format'
import {
  formatBytes,
  otaErrorText,
  UPGRADE_TIMEOUT_DEFAULT,
  UPGRADE_TIMEOUT_MAX,
  UPGRADE_TIMEOUT_MIN,
  upgradeReasonText,
  upgradeStateLabel,
  upgradeStateMeta,
} from '@/utils/ota'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { confirmAction } from '@/utils/confirm'
import { t } from '@/i18n'

const props = defineProps<{ device: DeviceView; canCommand: boolean }>()
const emit = defineEmits<{ updated: [device: DeviceView] }>()

/** 进行中升级的刷新间隔 */
const POLL_MS = 3000
/** 接口返回 DEVICE_OFFLINE 后的离线提示保持多久（页面上的在线状态不轮询，过后允许再试） */
const OFFLINE_HINT_MS = 10_000
/** 升级对话框里列出的固件包数（接口单页上限） */
const PACKAGE_PAGE = 100

const active = ref<ActiveUpgradeView | null>(props.device.activeUpgrade ?? null)
const version = ref<string | null>(props.device.firmwareVersion ?? null)
const changedAt = ref<string | null>(props.device.firmwareChangedAt ?? null)
const busy = ref(false)
const offlineFromApi = ref(false)
let offlineTimer: ReturnType<typeof setTimeout> | undefined

/** 退役设备即使有权限也不显示操作（父组件已按退役传 false，这里再兜底） */
const showActions = computed(() => props.canCommand && props.device.status !== 'RETIRED')
const offline = computed(() => !props.device.online || offlineFromApi.value)

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<UpgradeView>((p, s) =>
  otaUpgradeApi.list(props.device.deviceKey, p, s),
)

/* ---------- 进行中的升级：每 3 秒刷新 ---------- */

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

/** 有进行中的升级时安排下一轮刷新；已有计划时不重复安排 */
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

/** 用设备视图更新顶部状态 */
function applyDevice(d: DeviceView) {
  active.value = d.activeUpgrade ?? null
  version.value = d.firmwareVersion ?? null
  changedAt.value = d.firmwareChangedAt ?? null
}

/** 重读设备视图（进行中的升级、当前版本）与当前记录页；失败等下一轮 */
async function refresh(gen = generation) {
  try {
    const d = await deviceApi.get(props.device.deviceKey)
    if (gen !== generation) return
    applyDevice(d)
    emit('updated', d)
  } catch {
    // 下一轮再试
  }
  if (gen === generation) await load()
}

/* ---------- 离线提示 ---------- */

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

/* ---------- 升级对话框 ---------- */

const dialogVisible = ref(false)
const packages = ref<FirmwarePackageView[]>([])
const packagesLoading = ref(false)
const packageId = ref<number | null>(null)
const timeoutMinutes = ref(UPGRADE_TIMEOUT_DEFAULT)

/** 与设备当前版本相同的包不可选（平台对已是该版本的设备返回 409 ALREADY_AT_VERSION） */
function sameVersion(p: FirmwarePackageView): boolean {
  return version.value !== null && p.version === version.value
}

/** 打开升级对话框并加载本产品的固件包 */
async function openUpgrade() {
  if (busy.value || offline.value) return
  packageId.value = null
  timeoutMinutes.value = UPGRADE_TIMEOUT_DEFAULT
  dialogVisible.value = true
  packagesLoading.value = true
  try {
    packages.value = (await firmwareApi.list(props.device.productKey, 1, PACKAGE_PAGE)).items
  } catch (e) {
    packages.value = []
    ElMessage.error(problemMessage(e))
  } finally {
    packagesLoading.value = false
  }
}

/** 发起升级：成功即显示为等待设备响应并开始刷新；离线 409 显示离线提示，其他错误码显示中文 */
async function issue() {
  if (busy.value || packageId.value === null) return
  busy.value = true
  try {
    const u = await otaUpgradeApi.issue(props.device.deviceKey, { packageId: packageId.value, timeoutMinutes: timeoutMinutes.value })
    active.value = {
      id: u.id,
      targetVersion: u.targetVersion,
      state: 'NOTIFIED',
      step: u.step,
      percent: u.percent,
      expiresAt: u.expiresAt ?? '',
    }
    dialogVisible.value = false
    ElMessage.success(t('deviceFirmware.notified'))
    await load()
    schedule()
  } catch (e) {
    const code = problemCode(e)
    if (code === 'DEVICE_OFFLINE') {
      markOffline()
      dialogVisible.value = false
    }
    ElMessage.error(otaErrorText(code) ?? problemMessage(e))
  } finally {
    busy.value = false
  }
}

/** 取消进行中的升级；已结束 409 时刷新 */
async function cancelUpgrade() {
  const current = active.value
  if (busy.value || !current) return
  try {
    await confirmAction(t('deviceFirmware.cancelConfirm'), t('deviceFirmware.cancel'), {
      type: 'warning',
      confirmButtonText: t('deviceFirmware.cancel'),
      cancelButtonText: t('deviceFirmware.back'),
    })
  } catch {
    return
  }
  busy.value = true
  try {
    await otaUpgradeApi.cancel(props.device.deviceKey, current.id)
    active.value = null
    ElMessage.success(t('deviceFirmware.cancelled'))
  } catch (e) {
    ElMessage.error(otaErrorText(problemCode(e)) ?? problemMessage(e))
  } finally {
    busy.value = false
  }
  await refresh()
}

/** 父组件换了设备视图（同一台设备的更新或换设备）：同步顶部状态，换设备时重新加载记录 */
watch(
  () => props.device,
  (next, prev) => {
    applyDevice(next)
    if (prev && next.deviceKey !== prev.deviceKey) {
      stopPolling()
      clearOffline()
      dialogVisible.value = false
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
  <div class="firmware">
    <div class="summary">
      <div class="facts">
        <div>{{ $t('deviceFirmware.currentVersion') }}<strong data-test="firmware-version">{{ version ?? '—' }}</strong></div>
        <div class="cd-muted">{{ $t('deviceFirmware.changedAt', { time: formatDateTime(changedAt) }) }}</div>
        <div data-test="active-upgrade" class="active">
          {{ $t('deviceFirmware.inProgress') }}
          <template v-if="active">
            <span>{{ $t('deviceFirmware.upgradingTo') }} <strong>{{ active.targetVersion }}</strong></span>
            <el-tag type="primary" size="small" disable-transitions>{{ upgradeStateLabel(active.state, active.step) }}</el-tag>
            <span class="cd-muted">{{ remainingText(active.expiresAt) }}</span>
            <el-progress
              v-if="active.state === 'IN_PROGRESS'"
              data-test="upgrade-progress"
              class="progress"
              :percentage="active.percent ?? 0"
              :stroke-width="10"
            />
          </template>
          <span v-else class="cd-muted">{{ $t('deviceFirmware.none') }}</span>
        </div>
      </div>
      <div v-if="showActions" class="actions">
        <el-tooltip :disabled="!offline" :content="$t('deviceFirmware.offlineTip')" placement="top">
          <span>
            <el-button type="primary" :disabled="offline || busy" @click="openUpgrade">{{ $t('deviceFirmware.upgrade') }}</el-button>
          </span>
        </el-tooltip>
        <el-button v-if="active" :disabled="busy" @click="cancelUpgrade">{{ $t('deviceFirmware.cancel') }}</el-button>
      </div>
    </div>
    <p v-if="showActions && offline" class="offline cd-muted">{{ $t('deviceFirmware.offlineHint') }}</p>
    <p class="cd-muted note">
      {{ $t('deviceFirmware.note') }}
    </p>

    <el-skeleton v-if="!loaded" :rows="3" animated />
    <template v-else>
      <el-table v-loading="loading" data-test="upgrade-table" :data="items" size="small">
        <el-table-column :label="$t('deviceFirmware.status')" width="100">
          <template #default="{ row }">
            <el-tag :type="upgradeStateMeta(row.state).tagType" size="small" disable-transitions>{{ upgradeStateMeta(row.state).label }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="$t('deviceFirmware.version')" min-width="140">
          <template #default="{ row }">{{ row.fromVersion ?? '—' }} → {{ row.targetVersion }}</template>
        </el-table-column>
        <el-table-column :label="$t('deviceFirmware.startedBy')" min-width="140">
          <template #default="{ row }">{{ row.createdByName ?? '—' }}</template>
        </el-table-column>
        <el-table-column :label="$t('deviceFirmware.startedAt')" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column :label="$t('deviceFirmware.finishedAt')" width="170">
          <template #default="{ row }">{{ formatDateTime(row.finishedAt) }}</template>
        </el-table-column>
        <el-table-column :label="$t('deviceFirmware.reasonColumn')" min-width="150">
          <template #default="{ row }">{{ upgradeReasonText(row.reason, row.lateResult) }}</template>
        </el-table-column>
        <el-table-column :label="$t('deviceFirmware.deviceReply')" min-width="150">
          <template #default="{ row }">{{ deviceReplyText(row.deviceCode, row.deviceMessage) }}</template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" :description="$t('common.loadFailed')" :image-size="64">
            <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
          </el-empty>
          <el-empty v-else :description="$t('deviceFirmware.empty')" :image-size="64" />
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

    <el-dialog v-model="dialogVisible" :title="$t('deviceFirmware.upgrade')" width="min(560px, 94vw)" :close-on-click-modal="false">
      <div v-loading="packagesLoading" class="packages">
        <el-empty v-if="!packagesLoading && packages.length === 0" :description="$t('deviceFirmware.noPackages')" :image-size="64" />
        <el-radio-group v-else v-model="packageId" class="package-list">
          <el-radio
            v-for="p in packages"
            :key="p.id"
            :data-test="`package-${p.id}`"
            :value="p.id"
            :disabled="sameVersion(p)"
            class="package"
          >
            <strong>{{ p.version }}</strong>
            <span class="cd-muted meta">{{ formatBytes(p.size) }} · {{ formatDateTime(p.createdAt) }}</span>
            <span v-if="sameVersion(p)" class="cd-muted">{{ $t('deviceFirmware.sameVersion') }}</span>
          </el-radio>
        </el-radio-group>
      </div>
      <el-form label-width="96px" class="timeout" @submit.prevent>
        <el-form-item :label="$t('deviceFirmware.validity')">
          <el-input-number v-model="timeoutMinutes" :min="UPGRADE_TIMEOUT_MIN" :max="UPGRADE_TIMEOUT_MAX" controls-position="right" />
          <span class="cd-muted hint">{{ $t('deviceFirmware.validityHint') }}</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">{{ $t('common.cancel') }}</el-button>
        <el-button data-test="upgrade-submit" type="primary" :loading="busy" :disabled="packageId === null" @click="issue">{{ $t('deviceFirmware.start') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.summary {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--cd-space-3);
}
.facts {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-1);
  min-width: 280px;
}
.active {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-2);
}
.progress {
  width: 240px;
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
.packages {
  min-height: 60px;
}
.package-list {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--cd-space-1);
}
.meta {
  margin-left: var(--cd-space-2);
}
.timeout {
  margin-top: var(--cd-space-3);
}
.hint {
  margin-left: var(--cd-space-2);
}
</style>
