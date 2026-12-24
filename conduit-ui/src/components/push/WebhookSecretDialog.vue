<script setup lang="ts">
/** 签名密钥展示（V0.7-B）：新建与重新生成后只显示这一次，提供复制；密钥只在父组件的局部状态里，关闭即清除。 */
import { ElMessage } from 'element-plus'
import { t } from '@/i18n'
import { copyText } from '@/utils/clipboard'

const props = defineProps<{ secret: string; rotated: boolean }>()
const emit = defineEmits<{ close: [] }>()

async function copy(): Promise<void> {
  if (await copyText(props.secret)) ElMessage.success(t('common.copied'))
  else ElMessage.warning(t('common.copyFailed'))
}
</script>

<template>
  <el-dialog :model-value="secret !== ''" :title="$t('push.secret.title')" width="560px" :close-on-click-modal="false" append-to-body @close="emit('close')">
    <el-alert type="warning" :closable="false" show-icon :title="$t('push.secret.once')" />
    <p class="secret"><code data-test="push-secret">{{ secret }}</code></p>
    <p class="cd-muted">{{ rotated ? $t('push.secret.rotated') : $t('push.secret.usage') }}</p>
    <template #footer>
      <el-button @click="copy">{{ $t('push.secret.copy') }}</el-button>
      <el-button type="primary" data-test="secret-close" @click="emit('close')">{{ $t('push.secret.saved') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.secret {
  padding: var(--cd-space-2) var(--cd-space-3);
  border-radius: var(--cd-radius-sm);
  background: var(--el-fill-color-light);
  word-break: break-all;
}
</style>
