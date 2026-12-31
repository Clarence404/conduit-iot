<script setup lang="ts">
/** 产品详情「采集点表」标签（?tab=points）：按产品的接入协议显示 Modbus 或 OPC UA 的点表。 */
import type { AccessProtocol, PropertyView } from '@/api/types'
import OpcUaPointPanel from './OpcUaPointPanel.vue'
import PointTablePanel from './PointTablePanel.vue'

defineProps<{ protocol: AccessProtocol; productKey: string; properties: PropertyView[]; canWrite: boolean }>()
</script>

<template>
  <OpcUaPointPanel v-if="protocol === 'OPCUA'" :product-key="productKey" :properties="properties" :can-write="canWrite" />
  <PointTablePanel v-else :product-key="productKey" :properties="properties" :can-write="canWrite" />
</template>
