<script setup lang="ts">
/**
 * 告警评论框（V0.6-B spec 3.3、3.7，详情页时间线下方）：正文去首尾空白后 1～1000 码点（与服务端同一计法），
 * 超出时显示红色计数并禁止提交；「发表评论」按钮或 Ctrl+Enter（macOS 为 ⌘+Enter）提交，普通回车换行。
 * 成功后清空并发出 commented（父组件刷新时间线）；失败提示后端 detail（如 TOO_MANY_COMMENTS），正文保留。
 * 只由父组件在可处理（canAck）时渲染，本组件不做权限判断。
 */
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { commentAlarm, type AlarmEventView } from '@/api/alarms'
import { alarmErrorMessage, codePointLength } from '@/utils/alarm'

const TEXT_MAX = 1000

const props = defineProps<{ alarmId: number }>()
const emit = defineEmits<{ commented: [event: AlarmEventView] }>()

const text = ref('')
const submitting = ref(false)

const length = computed(() => codePointLength(text.value.trim()))
const valid = computed(() => length.value >= 1 && length.value <= TEXT_MAX)

/** 提交评论 */
async function submit() {
  if (submitting.value || !valid.value) return
  submitting.value = true
  try {
    const event = await commentAlarm(props.alarmId, text.value.trim())
    text.value = ''
    emit('commented', event)
  } catch (e) {
    ElMessage.error(alarmErrorMessage(e))
  } finally {
    submitting.value = false
  }
}

/** Ctrl+Enter / ⌘+Enter 提交；其他按键不处理 */
function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
    e.preventDefault()
    void submit()
  }
}
</script>

<template>
  <div class="comment-box" data-test="comment-box">
    <el-input
      v-model="text"
      type="textarea"
      :autosize="{ minRows: 2, maxRows: 8 }"
      :placeholder="$t('alarm.comment.placeholder')"
      @keydown="onKeydown"
    />
    <div class="footer">
      <span :class="['counter', { over: length > TEXT_MAX }]">{{ length }} / {{ TEXT_MAX }}</span>
      <el-button type="primary" data-test="comment-submit" :disabled="!valid" :loading="submitting" @click="submit">{{ $t('alarm.comment.submit') }}</el-button>
    </div>
  </div>
</template>

<style scoped>
.footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--cd-space-3);
  margin-top: var(--cd-space-2);
}
.counter {
  color: var(--cd-text-muted);
  font-size: 12px;
}
.counter.over {
  color: var(--el-color-danger);
}
</style>
