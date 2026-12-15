<script setup lang="ts">
/**
 * 网关设备详情「子设备」标签（V0.4-D spec 9，?tab=subdevices）：useTable 服务端分页（每页 10 条）列出绑定在本网关下的子设备，
 * 列为名称与 Key（链接到子设备详情）、产品、在线状态、最后上报。
 * 写操作只在 canManage（device.manage）时渲染，只读身份隐藏而不是禁用：「绑定子设备」打开 BindSubDevicesDialog，
 * 行内「解绑」先确认（说明该设备会从本网关离线、需重新绑定后才能再经网关上报），再调用解绑接口并重新加载。
 * 产品名取产品列表（最多 100 个），失败时静默退回产品 Key。
 */
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { gatewayApi } from '@/api/gateway'
import { productApi } from '@/api/products'
import { problemCode, problemMessage } from '@/api/errors'
import type { DeviceView } from '@/api/types'
import { gatewayErrorText } from '@/utils/gateway'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import OnlineDot from '../OnlineDot.vue'
import RelativeTime from '../RelativeTime.vue'
import BindSubDevicesDialog from './BindSubDevicesDialog.vue'

const props = defineProps<{ device: DeviceView; canManage: boolean }>()

const productNames = ref(new Map<string, string>())
const bindVisible = ref(false)
const busy = ref(false)

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<DeviceView>((p, s) =>
  gatewayApi.list(props.device.deviceKey, p, s),
)

/** 加载产品名称，仅用于显示 */
async function loadProductNames() {
  try {
    productNames.value = new Map((await productApi.list(1, 100)).items.map((p) => [p.productKey, p.name]))
  } catch {
    // 退回产品 Key
  }
}

/** 解绑一台子设备：确认后调用接口并重新加载；失败提示（带错误码中文） */
async function unbind(row: DeviceView) {
  if (busy.value) return
  try {
    await ElMessageBox.confirm(
      `确定从网关「${props.device.name}」解绑子设备「${row.name}」？解绑后该设备会从本网关离线，网关再上报它的数据将被丢弃，重新绑定后才能恢复。`,
      '解绑子设备',
      { type: 'warning', confirmButtonText: '解绑' },
    )
  } catch {
    return
  }
  busy.value = true
  try {
    await gatewayApi.unbind(props.device.deviceKey, [row.deviceKey])
    ElMessage.success('已解绑')
    await load()
  } catch (e) {
    ElMessage.error(gatewayErrorText(problemCode(e)) ?? problemMessage(e))
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  void load()
  void loadProductNames()
})
</script>

<template>
  <div class="sub-devices">
    <div class="toolbar">
      <span class="cd-muted">本网关下的子设备：经网关上报，不直接连接平台。</span>
      <el-button v-if="canManage" type="primary" :icon="Plus" @click="bindVisible = true">绑定子设备</el-button>
    </div>

    <el-skeleton v-if="!loaded" :rows="3" animated />
    <template v-else>
      <el-table v-loading="loading" data-test="sub-device-table" :data="items" size="small">
        <el-table-column label="名称" min-width="200">
          <template #default="{ row }">
            <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey } }">{{ row.name }}</router-link>
            <div class="cd-muted">{{ row.deviceKey }}</div>
          </template>
        </el-table-column>
        <el-table-column label="产品" min-width="160">
          <template #default="{ row }">{{ productNames.get(row.productKey) ?? row.productKey }}</template>
        </el-table-column>
        <el-table-column label="在线" width="100">
          <template #default="{ row }"><OnlineDot :online="row.online" /></template>
        </el-table-column>
        <el-table-column label="最后上报" width="130">
          <template #default="{ row }"><RelativeTime :value="row.lastReportAt" /></template>
        </el-table-column>
        <el-table-column v-if="canManage" label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="danger" :disabled="busy" @click="unbind(row)">解绑</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" description="加载失败，点击重试" :image-size="64">
            <el-button type="primary" @click="load">重试</el-button>
          </el-empty>
          <el-empty v-else description="还没有子设备，绑定后它们将经本网关上报" :image-size="64">
            <el-button v-if="canManage" type="primary" @click="bindVisible = true">绑定子设备</el-button>
          </el-empty>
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

    <BindSubDevicesDialog v-if="canManage" v-model="bindVisible" :gateway-key="device.deviceKey" :current-count="total" @bound="load" />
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
</style>
