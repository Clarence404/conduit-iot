<script setup lang="ts">
/** 一台子设备的 OPC UA 设置（V1.1-C）：用哪个连接、节点里的占位符换成什么、多久读一次。只有表单，保存由外层弹窗负责。 */
import type { ServerView } from '@/api/collector'
import { PLACEHOLDER } from '@/utils/opcua'

defineProps<{ servers: ServerView[] }>()
const form = defineModel<{ serverId: number | null; nodeKey: string; intervalSeconds: number }>({ required: true })
</script>

<template>
  <el-form-item :label="$t('collector.opcua.device.server')" required>
    <el-select v-model="form.serverId" :placeholder="servers.length ? '' : $t('collector.opcua.device.noServers')" data-test="opcua-server">
      <el-option v-for="s in servers" :key="s.id" :value="s.id" :label="s.name" />
    </el-select>
  </el-form-item>
  <el-form-item :label="$t('collector.opcua.device.nodeKey')">
    <el-input v-model="form.nodeKey" maxlength="256" placeholder="Pump01" data-test="opcua-node-key" />
    <div class="cd-muted hint">{{ $t('collector.opcua.device.nodeKeyHint', { placeholder: PLACEHOLDER }) }}</div>
  </el-form-item>
  <el-form-item :label="$t('collector.address.interval')">
    <el-input-number v-model="form.intervalSeconds" :min="1" :max="86400" :precision="0" />
    <span class="cd-muted seconds">{{ $t('collector.address.seconds') }}</span>
  </el-form-item>
</template>

<style scoped>
.hint {
  flex-basis: 100%;
  line-height: 1.4;
  margin-top: var(--cd-space-1);
}
.seconds {
  margin-left: var(--cd-space-2);
}
</style>
