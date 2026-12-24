<script setup lang="ts">
/**
 * 关闭 / 重新打开告警对话框（V0.6-B spec 3.4、3.7，两种操作共用）：对 ids 指定的告警（1～100 条）填写必填备注
 * （去首尾空白后 1～256 码点）后提交 closeAlarms 或 reopenAlarms。
 * 关闭说明写明语义：不发通知、规则处理器状态不变，「条件仍满足时，需先恢复正常才会再次告警」；重新打开说明回到待确认、指派保留。
 * 成功后提示「成功 N 条，跳过 M 条」与原因中文，立即刷新「我的待处理」徽标，发出 done（父组件刷新）并关闭；失败提示中文错误、对话框保留以便重试。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { closeAlarms, reopenAlarms, type HandleResult } from '@/api/alarms'
import { alarmErrorMessage, allSkipped, codePointLength, handleSummary } from '@/utils/alarm'
import { refreshMyAlarmCount } from '@/composables/useMyAlarmCount'
import { t } from '@/i18n'

const NOTE_MAX = 256

const props = defineProps<{ modelValue: boolean; ids: number[]; mode: 'close' | 'reopen' }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; done: [result: HandleResult] }>()

const note = ref('')
const submitting = ref(false)

// 每次打开清空上一次的备注
watch(
  () => props.modelValue,
  (open) => {
    if (open) note.value = ''
  },
)

const title = computed(() => t(props.mode === 'close' ? 'alarm.handle.closeTitle' : 'alarm.handle.reopenTitle'))
const noteLength = computed(() => codePointLength(note.value.trim()))
/** 备注必填且不超过 256 码点 */
const valid = computed(() => noteLength.value >= 1 && noteLength.value <= NOTE_MAX)

/** 提交关闭或重新打开 */
async function submit() {
  if (submitting.value || !valid.value || props.ids.length === 0) return
  submitting.value = true
  try {
    const text = note.value.trim()
    const r = props.mode === 'close' ? await closeAlarms(props.ids, text) : await reopenAlarms(props.ids, text)
    if (allSkipped(r)) ElMessage.warning(handleSummary(r))
    else ElMessage.success(handleSummary(r))
    refreshMyAlarmCount()
    emit('done', r)
    emit('update:modelValue', false)
  } catch (e) {
    ElMessage.error(alarmErrorMessage(e))
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    class="handle-dialog"
    :title="title"
    width="min(480px, 92vw)"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template v-if="mode === 'close'">
      <p class="hint">{{ $t('alarm.handle.closeHint', { n: ids.length }) }}</p>
      <el-alert type="warning" :closable="false" show-icon class="semantics" :title="$t('alarm.handle.closeWarning')" />
    </template>
    <p v-else class="hint">{{ $t('alarm.handle.reopenHint', { n: ids.length }) }}</p>
    <el-input
      v-model="note"
      type="textarea"
      :rows="3"
      :placeholder="$t(mode === 'close' ? 'alarm.handle.closePlaceholder' : 'alarm.handle.reopenPlaceholder')"
    />
    <div :class="['counter', { over: noteLength > NOTE_MAX }]">{{ noteLength }} / {{ NOTE_MAX }}</div>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" data-test="handle-submit" :disabled="!valid" :loading="submitting" @click="submit">
        {{ $t(mode === 'close' ? 'alarm.handle.close' : 'alarm.handle.reopen') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  margin: 0 0 var(--cd-space-3);
  color: var(--cd-text-muted);
  font-size: 13px;
}
.counter {
  margin-top: var(--cd-space-1);
  text-align: right;
  color: var(--cd-text-muted);
  font-size: 12px;
}
.counter.over {
  color: var(--el-color-danger);
}
.semantics {
  margin-bottom: var(--cd-space-3);
}
</style>
