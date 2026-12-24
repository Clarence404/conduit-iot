<script setup lang="ts">
/**
 * 确认告警对话框：对 ids 指定的告警（1～100 条）填写可选备注（≤ 256 字符）后提交 ackAlarms。
 * 成功后提示新确认 / 已确认 / 跳过的条数，发出 acked（父组件刷新）并关闭；失败提示接口错误、对话框保留以便重试。
 */
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ackAlarms, type AckResult } from '@/api/alarms'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'

const props = defineProps<{ modelValue: boolean; ids: number[] }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; acked: [result: AckResult] }>()

const note = ref('')
const submitting = ref(false)

// 每次打开清空上一次的备注
watch(
  () => props.modelValue,
  (open) => {
    if (open) note.value = ''
  },
)

/** 汇总确认结果的提示文案：有跳过时说明可能无权限或告警已不存在 */
function summary(r: AckResult): string {
  const parts = [t('alarm.ack.acked', { n: r.acked.length })]
  if (r.alreadyAcked.length) parts.push(t('alarm.ack.alreadyAcked', { n: r.alreadyAcked.length }))
  if (r.skipped.length) parts.push(t('alarm.ack.skipped', { n: r.skipped.length }))
  return parts.join(t('alarm.summary.separator'))
}

/** 提交确认 */
async function submit() {
  if (submitting.value || props.ids.length === 0) return
  submitting.value = true
  try {
    const r = await ackAlarms(props.ids, note.value.trim())
    if (r.skipped.length && !r.acked.length && !r.alreadyAcked.length) ElMessage.warning(summary(r))
    else ElMessage.success(summary(r))
    emit('acked', r)
    emit('update:modelValue', false)
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    class="ack-dialog"
    :title="$t('alarm.ack.title')"
    width="min(460px, 92vw)"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <p class="hint">{{ $t('alarm.ack.hint', { n: ids.length }) }}</p>
    <el-input v-model="note" type="textarea" :rows="3" maxlength="256" show-word-limit :placeholder="$t('alarm.ack.notePlaceholder')" />
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" data-test="ack-submit" :loading="submitting" @click="submit">{{ $t('alarm.ack.submit') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  margin: 0 0 var(--cd-space-3);
  color: var(--cd-text-muted);
  font-size: 13px;
}
</style>
