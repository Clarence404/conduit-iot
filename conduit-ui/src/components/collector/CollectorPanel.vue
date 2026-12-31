<script setup lang="ts">
/**
 * 网关详情「采集」标签（V1.1-B，?tab=collector）：现场采集程序是否在线、配置有没有同步、有没有积压，
 * 以及每台子设备的地址与最近一次读取的结果。可见时每 10 秒刷新。
 * 改地址、批量设置、试读只给有设备管理权限的身份；没有绑定子设备时引导到「子设备」标签。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { collectorApi, type AddressSpec, type CollectedDevice, type CollectorView, type OpcUaAddressSpec } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import type { DeviceView } from '@/api/types'
import { createVisiblePoller } from '@/composables/usePolling'
import { t } from '@/i18n'
import { downloadText } from '@/utils/download'
import { addressesCsv, errorHint, errorText, parseAddressesCsv } from '@/utils/modbus'
import { opcuaError, opcuaHint } from '@/utils/opcua'
import RelativeTime from '../RelativeTime.vue'
import AddressDialog from './AddressDialog.vue'
import InstallGuideDialog from './InstallGuideDialog.vue'
import OpcUaReadDialog from './OpcUaReadDialog.vue'
import OpcUaServers from './OpcUaServers.vue'
import TestReadDialog from './TestReadDialog.vue'

const props = defineProps<{ device: DeviceView; canManage: boolean }>()

const view = ref<CollectorView | null>(null)
const failed = ref(false)
const installVisible = ref(false)
const addressVisible = ref(false)
const testVisible = ref(false)
const testAddress = ref<AddressSpec>()
const opcuaTestVisible = ref(false)
const opcuaTestAddress = ref<OpcUaAddressSpec>()
const selected = ref<CollectedDevice | null>(null)
const fileInput = ref<HTMLInputElement>()

async function load() {
  try {
    view.value = await collectorApi.view(props.device.deviceKey)
    failed.value = false
  } catch (e) {
    if (!view.value) {
      failed.value = true
      ElMessage.error(problemMessage(e))
    }
  }
}

const poller = createVisiblePoller(load, 10_000)
onMounted(() => poller.start())
onBeforeUnmount(() => poller.dispose())

/** 采集程序的状态：从没来过、在线、离线 */
const state = computed(() => (!view.value?.reportedAt ? 'never' : props.device.online ? 'online' : 'offline'))
const synced = computed(() => view.value?.version === view.value?.reportedVersion)

/** 积压的大小；1 MB 以内用 KB */
function sizeText(bytes: number): string {
  return bytes < 1024 * 1024 ? `${Math.ceil(bytes / 1024)} KB` : `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

/** 一台设备的读取情况，没有在采集时说明原因 */
function result(d: CollectedDevice): { type: 'success' | 'warning' | 'danger' | 'info'; text: string; hint?: string } {
  if (d.status !== 'ENABLED') return { type: 'info', text: t('collector.state.disabled') }
  if (!d.pointCount) return { type: 'warning', text: t('collector.state.noPoints') }
  if (!d.lastAt) return { type: 'info', text: t('collector.state.waiting') }
  if (d.error) {
    return d.opcua ? { type: 'danger', text: opcuaError(d.error), hint: opcuaHint(d.error) } : { type: 'danger', text: errorText(d.error), hint: errorHint(d.error) }
  }
  if (d.badPoints.length) {
    return { type: 'warning', text: t('collector.state.badPoints', { count: d.badPoints.length }, d.badPoints.length), hint: badPoints(d) }
  }
  return { type: 'success', text: t('collector.state.ok') }
}

/** 读不了的测点；知道原因时带上 */
function badPoints(d: CollectedDevice): string {
  return d.badPoints.map((p) => (d.pointErrors[p] ? `${p}: ${d.opcua ? opcuaError(d.pointErrors[p]) : errorText(d.pointErrors[p])}` : p)).join(', ')
}

const serverName = (id: number) => view.value?.opcuaServers.find((s) => s.id === id)?.name ?? id

function edit(d: CollectedDevice) {
  selected.value = d
  addressVisible.value = true
}

function test(d: CollectedDevice, address?: AddressSpec) {
  selected.value = d
  testAddress.value = address
  testVisible.value = true
}

function testOpcua(d: CollectedDevice, address?: OpcUaAddressSpec) {
  selected.value = d
  opcuaTestAddress.value = address
  opcuaTestVisible.value = true
}

function exportFile() {
  downloadText(`modbus-${props.device.deviceKey}.csv`, addressesCsv((view.value?.devices ?? []).filter((d) => d.method !== 'OPCUA')))
}

/** 批量设置：导入后马上保存，有一行不对就一台都不改 */
async function importFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  try {
    const items = parseAddressesCsv(await file.text())
    view.value = await collectorApi.saveAddresses(props.device.deviceKey, items)
    ElMessage.success(t('collector.address.imported', { count: items.length }, items.length))
  } catch (e) {
    ElMessage.error(e instanceof Error && !('response' in e) ? e.message : problemMessage(e))
  }
}

function onBatch(command: string) {
  if (command === 'export') exportFile()
  else fileInput.value?.click()
}
</script>

<template>
  <div>
    <el-skeleton v-if="!view && !failed" :rows="3" animated />
    <el-empty v-else-if="!view" :description="$t('common.loadFailed')" :image-size="64">
      <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
    </el-empty>
    <template v-else>
      <div class="toolbar">
        <span class="status" data-test="collector-status">
          <el-tag :type="state === 'online' ? 'success' : state === 'offline' ? 'danger' : 'info'" disable-transitions>{{ $t(`collector.program.${state}`) }}</el-tag>
          <span v-if="state === 'never'" class="cd-muted">{{ $t('collector.program.neverHint') }}</span>
          <template v-else>
            <span :class="synced ? 'cd-muted' : 'pending'">{{ synced ? $t('collector.program.synced') : $t('collector.program.notSynced') }}</span>
            <span class="cd-muted">{{ $t('collector.program.reported') }} <RelativeTime :value="view.reportedAt" /></span>
            <span class="cd-muted">{{ view.pendingBytes && view.pendingBytes > 64 * 1024 ? $t('collector.program.backlog', { size: sizeText(view.pendingBytes) }) : $t('collector.program.noBacklog') }}</span>
          </template>
        </span>
        <span class="buttons">
          <template v-if="canManage">
            <input ref="fileInput" type="file" accept=".csv,text/csv" hidden data-test="addresses-file" @change="importFile" />
            <el-dropdown trigger="click" @command="onBatch">
              <el-button>{{ $t('collector.address.batch') }}</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="export">{{ $t('collector.address.exportCsv') }}</el-dropdown-item>
                  <el-dropdown-item command="import">{{ $t('collector.address.importCsv') }}</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
          <el-button @click="installVisible = true">{{ $t('collector.install.action') }}</el-button>
        </span>
      </div>
      <el-alert v-if="view.tooLarge" type="error" :title="$t('collector.program.tooLarge')" :closable="false" show-icon class="alert" />
      <el-alert v-if="view.droppedBytes" type="warning" :title="$t('collector.program.dropped', { size: sizeText(view.droppedBytes) })" :closable="false" show-icon class="alert" />

      <OpcUaServers v-if="canManage || view.opcuaServers.length" :gateway-key="device.deviceKey" :view="view" :can-manage="canManage" @saved="view = $event" @changed="load" />

      <el-table :data="view.devices" size="small" data-test="collector-table">
        <el-table-column :label="$t('collector.device')" min-width="190">
          <template #default="{ row }">
            <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey } }">{{ row.name }}</router-link>
            <div class="cd-muted">{{ row.productName }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.source')" min-width="230">
          <template #default="{ row }">
            <template v-if="row.address">
              {{ row.address.host }}:{{ row.address.port }}
              <span class="cd-muted">· {{ $t('collector.unit', { unit: row.address.unitId }) }}</span>
              <span v-if="row.address.framing === 'RTU_OVER_TCP'" class="cd-muted"> · {{ $t('collector.address.serial') }}</span>
            </template>
            <template v-else-if="row.opcua">
              {{ serverName(row.opcua.serverId) }}<span v-if="row.opcua.nodeKey" class="cd-muted"> · {{ row.opcua.nodeKey }}</span>
            </template>
            <span v-else class="cd-muted">{{ $t('collector.address.none') }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="$t('collector.address.intervalShort')" width="90">
          <template #default="{ row }">{{ row.address || row.opcua ? $t('collector.address.every', { seconds: (row.address ?? row.opcua).intervalSeconds }) : '' }}</template>
        </el-table-column>
        <el-table-column :label="$t('collector.lastRead')" min-width="240">
          <template #default="{ row }">
            <template v-if="row.address || row.opcua">
              <el-tooltip :content="result(row).hint ?? ''" :disabled="!result(row).hint">
                <el-tag :type="result(row).type" size="small" disable-transitions>{{ result(row).text }}</el-tag>
              </el-tooltip>
              <span v-if="row.lastAt" class="cd-muted when">
                <template v-if="row.error">{{ `${$t('collector.lastOk')} ` }}</template><RelativeTime :value="row.error ? row.lastOkAt : row.lastAt" />
              </span>
            </template>
          </template>
        </el-table-column>
        <el-table-column v-if="canManage" :label="$t('common.actions')" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="edit(row)">{{ row.address || row.opcua ? $t('common.edit') : $t('collector.address.set') }}</el-button>
            <el-button v-if="row.address && row.pointCount" link type="primary" @click="test(row)">{{ $t('collector.testRead.action') }}</el-button>
            <el-button v-else-if="row.opcua && row.pointCount" link type="primary" @click="testOpcua(row)">{{ $t('collector.testRead.action') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty :description="$t('collector.noDevices')" :image-size="64">
            <router-link :to="{ query: { tab: 'subdevices' } }"><el-button type="primary">{{ $t('collector.goBind') }}</el-button></router-link>
          </el-empty>
        </template>
      </el-table>
    </template>

    <AddressDialog v-model="addressVisible" :gateway-key="device.deviceKey" :device="selected" :servers="view?.opcuaServers" @saved="view = $event" @test="test(selected!, $event)" @test-opcua="testOpcua(selected!, $event)" />
    <OpcUaReadDialog v-model="opcuaTestVisible" :gateway-key="device.deviceKey" :device="selected" :address="opcuaTestAddress" />
    <TestReadDialog v-model="testVisible" :gateway-key="device.deviceKey" :device="selected" :address="testAddress" />
    <InstallGuideDialog v-model="installVisible" :device="device" />
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
  margin-bottom: var(--cd-space-3);
}
.status,
.buttons {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-3);
}
.pending {
  color: var(--el-color-warning);
}
.alert {
  margin-bottom: var(--cd-space-3);
}
.when {
  margin-left: var(--cd-space-2);
}
</style>
