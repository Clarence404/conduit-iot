<script setup lang="ts">
/**
 * 确认告警对话框：对 ids 指定的告警（1～100 条）填写可选备注（≤ 256 字符）后提交 ackAlarms。
 * 成功后提示新确认 / 已确认 / 跳过的条数，发出 acked（父组件刷新）并关闭；失败提示接口错误、对话框保留以便重试。
 */
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ackAlarms, type AckResult } from '@/api/alarms'
import { problemMessage } from '@/api/errors'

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
  const parts = [`已确认 ${r.acked.length} 条`]
  if (r.alreadyAcked.length) parts.push(`${r.alreadyAcked.length} 条此前已确认`)
  if (r.skipped.length) parts.push(`${r.skipped.length} 条已跳过（无权限或不存在）`)
  return parts.join('，')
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
    title="确认告警"
    width="min(460px, 92vw)"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <p class="hint">将确认 {{ ids.length }} 条告警。已恢复的告警确认后关闭；仍活跃的告警确认后继续显示，恢复时自动关闭。</p>
    <el-input v-model="note" type="textarea" :rows="3" maxlength="256" show-word-limit placeholder="备注（可选）" />
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" data-test="ack-submit" :loading="submitting" @click="submit">确认</el-button>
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
