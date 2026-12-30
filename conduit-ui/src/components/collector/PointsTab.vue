<script setup lang="ts">
/**
 * 产品详情「采集点表」标签（V1.1-C，?tab=points）：选采集方式，再编辑那一种的点表。
 * 一个产品只用一种：打开时停在已有点表的那种；切到另一种时说明要先清空，不让白填。
 */
import { onMounted, ref } from 'vue'
import { collectorApi, opcuaApi } from '@/api/collector'
import type { PropertyView } from '@/api/types'
import OpcUaPointPanel from './OpcUaPointPanel.vue'
import PointTablePanel from './PointTablePanel.vue'

const props = defineProps<{ productKey: string; properties: PropertyView[]; canWrite: boolean }>()

const method = ref<'MODBUS' | 'OPCUA'>('MODBUS')
const counts = ref({ MODBUS: 0, OPCUA: 0 })
const ready = ref(false)

onMounted(async () => {
  // 读不到时照常显示，由各自的面板提示并重试
  const [modbus, opcua] = await Promise.allSettled([collectorApi.points(props.productKey), opcuaApi.points(props.productKey)])
  if (modbus.status === 'fulfilled') counts.value.MODBUS = modbus.value.length
  if (opcua.status === 'fulfilled') counts.value.OPCUA = opcua.value.length
  if (counts.value.OPCUA) method.value = 'OPCUA'
  ready.value = true
})
</script>

<template>
  <div>
    <el-skeleton v-if="!ready" :rows="3" animated />
    <template v-else>
      <div class="method">
        <span>{{ $t('collector.opcua.points.method') }}</span>
        <el-radio-group v-model="method" size="small" data-test="points-method">
          <el-radio-button value="MODBUS">Modbus</el-radio-button>
          <el-radio-button value="OPCUA">OPC UA</el-radio-button>
        </el-radio-group>
      </div>
      <el-alert
        v-if="counts[method === 'MODBUS' ? 'OPCUA' : 'MODBUS']"
        type="info"
        :title="$t('collector.opcua.points.blocked', { method: method === 'MODBUS' ? 'OPC UA' : 'Modbus' })"
        :closable="false"
        show-icon
        data-test="points-blocked"
      />
      <!-- 切换时保留没保存的修改 -->
      <KeepAlive v-else>
        <PointTablePanel v-if="method === 'MODBUS'" :product-key="productKey" :properties="properties" :can-write="canWrite" @saved="counts.MODBUS = $event" />
        <OpcUaPointPanel v-else :product-key="productKey" :properties="properties" :can-write="canWrite" @saved="counts.OPCUA = $event" />
      </KeepAlive>
    </template>
  </div>
</template>

<style scoped>
.method {
  display: flex;
  align-items: center;
  gap: var(--cd-space-3);
  margin-bottom: var(--cd-space-3);
}
</style>
