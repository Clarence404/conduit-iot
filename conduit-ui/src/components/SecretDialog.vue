<script setup lang="ts">
/**
 * 设备密钥展示对话框，用于创建设备和重置密钥之后。
 * 密钥只显示这一次，关闭后服务端不再提供，所以提供复制按钮。显隐通过 modelValue / update:modelValue 由父组件控制。
 */

import { ElMessage } from 'element-plus'
import { copyText } from '@/utils/clipboard'
import { t } from '@/i18n'

const props = defineProps<{ modelValue: boolean; deviceKey: string; secret: string }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

/** 复制密钥到剪贴板，并提示结果；复制失败时提醒用户手动选择复制。 */
async function copy() {
  if (await copyText(props.secret)) {
    ElMessage.success(t('common.copied'))
  } else {
    ElMessage.warning(t('common.copyFailed'))
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t('device.secret.title')"
    width="520px"
    :close-on-click-modal="false"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <el-alert type="warning" :closable="false" show-icon :title="$t('device.secret.warning')" />
    <el-descriptions :column="1" border class="info">
      <el-descriptions-item :label="$t('device.secret.deviceKey')">{{ deviceKey }}</el-descriptions-item>
      <el-descriptions-item :label="$t('device.secret.secret')">
        <code>{{ secret }}</code>
      </el-descriptions-item>
    </el-descriptions>
    <template #footer>
      <el-button @click="copy">{{ $t('device.secret.copy') }}</el-button>
      <el-button type="primary" @click="emit('update:modelValue', false)">{{ $t('device.secret.saved') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.info {
  margin-top: 16px;
}
</style>
