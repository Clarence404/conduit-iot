<script setup lang="ts">
/** 选接入协议（V1.1-D）：分「设备自己连平台」与「经现场采集程序」两组卡片；网关固定用 MQTT，只显示文字。 */
import type { AccessProtocol } from '@/api/types'
import { COLLECTED_PROTOCOLS, DIRECT_PROTOCOLS, protocolLabel } from '@/utils/protocol'

defineProps<{ modelValue: AccessProtocol; gateway?: boolean; disabled?: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: AccessProtocol] }>()

const GROUPS = [
  { key: 'direct', items: DIRECT_PROTOCOLS },
  { key: 'collected', items: COLLECTED_PROTOCOLS },
] as const
</script>

<template>
  <div v-if="gateway" data-test="protocol-gateway">
    {{ protocolLabel('MQTT') }}<span class="cd-muted note">{{ $t('product.protocol.gateway') }}</span>
  </div>
  <div v-else class="picker" role="radiogroup" :aria-label="$t('product.protocol.label')">
    <template v-for="g in GROUPS" :key="g.key">
      <div class="group cd-muted">{{ $t(`product.protocol.${g.key}`) }}</div>
      <button
        v-for="p in g.items"
        :key="p"
        type="button"
        role="radio"
        class="card"
        :class="{ on: p === modelValue }"
        :aria-checked="p === modelValue"
        :disabled="disabled"
        :data-test="`protocol-${p}`"
        @click="emit('update:modelValue', p)"
      >
        <b>{{ protocolLabel(p) }}</b>
        <small>{{ $t(`product.protocol.desc.${p}`) }}</small>
      </button>
    </template>
  </div>
</template>

<style scoped>
.picker {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(170px, 1fr));
  gap: var(--cd-space-2);
  width: 100%;
}
.group {
  grid-column: 1 / -1;
  font-size: 12px;
  line-height: 1.6;
}
.card {
  padding: var(--cd-space-2) var(--cd-space-3);
  text-align: left;
  font: inherit;
  line-height: 1.45;
  color: var(--el-text-color-primary);
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color);
  border-radius: var(--cd-radius-sm);
  cursor: pointer;
}
.card small {
  display: block;
  color: var(--el-text-color-secondary);
}
.card.on {
  background: var(--el-color-primary-light-9);
  border-color: var(--el-color-primary);
}
.card.on b {
  color: var(--el-color-primary);
}
.card:disabled {
  cursor: not-allowed;
}
.note {
  margin-left: var(--cd-space-2);
}
</style>
