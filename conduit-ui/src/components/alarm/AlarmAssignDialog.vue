<script setup lang="ts">
/**
 * 指派告警对话框（V0.6-B spec 3.2、3.7）：对 ids 指定的告警（1～100 条）选择被指派人或「取消指派」，备注可选（≤ 256 码点），提交 assignAlarms。
 * 候选人：单条告警用该告警的候选人（对其设备有 alarm.read 的用户），多条用租户级候选人；输入关键字远程搜索，约 300 毫秒去抖，
 * 迟到的旧响应丢弃；按关键字搜索过后再次展开下拉（输入框已被清空）时重新取不带关键字的候选人。被指派人对某条告警无权限的由服务端逐条跳过（ASSIGNEE_NO_ACCESS）。
 * 成功后提示「成功 N 条[，无变化 U 条]，跳过 M 条」与原因中文，立即刷新「我的待处理」徽标，发出 done 并关闭；失败提示后端 detail（如 ASSIGNEE_NOT_FOUND）、对话框保留。
 */
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { alarmCandidates, assignAlarms, tenantAlarmAssignees, type HandleResult, type UserRef } from '@/api/alarms'
import { alarmErrorMessage, allSkipped, codePointLength, handleSummary, userLabel } from '@/utils/alarm'
import { createRequestSeq } from '@/utils/requestSeq'
import { refreshMyAlarmCount } from '@/composables/useMyAlarmCount'

/** 「取消指派」选项的取值（不会与用户名冲突：用户名只允许字母开头） */
const NONE = '__none__'
const NOTE_MAX = 256
const DEBOUNCE_MS = 300

const props = defineProps<{ modelValue: boolean; ids: number[] }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; done: [result: HandleResult] }>()

const choice = ref('')
const note = ref('')
const candidates = ref<UserRef[]>([])
const searching = ref(false)
const submitting = ref(false)
const seq = createRequestSeq()
/** 当前候选列表对应的关键字（空为不带关键字） */
let shownKeyword: string | undefined
let timer: ReturnType<typeof setTimeout> | null = null

const noteLength = computed(() => codePointLength(note.value.trim()))
const valid = computed(() => choice.value !== '' && noteLength.value <= NOTE_MAX)

/** 取候选人：单条用告警候选人，多条用租户级候选人；只采用最后一次请求的结果 */
async function fetchCandidates(keyword?: string) {
  const token = seq.next()
  shownKeyword = keyword
  searching.value = true
  try {
    const list = props.ids.length === 1 ? await alarmCandidates(props.ids[0], keyword) : await tenantAlarmAssignees(keyword)
    if (seq.isLatest(token)) candidates.value = list
  } catch (e) {
    if (seq.isLatest(token)) ElMessage.error(alarmErrorMessage(e))
  } finally {
    if (seq.isLatest(token)) searching.value = false
  }
}

/** el-select 的远程搜索：去抖后按关键字查询（空关键字取前 50 个） */
function remoteSearch(query: string) {
  if (timer) clearTimeout(timer)
  timer = setTimeout(() => {
    timer = null
    void fetchCandidates(query.trim() || undefined)
  }, DEBOUNCE_MS)
}

/** 下拉展开：上次是按关键字搜索的结果时，重新取全部候选人 */
function onVisible(open: boolean) {
  if (open && shownKeyword) void fetchCandidates()
}

// 每次打开清空上一次的输入并立即取一次候选人
watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    choice.value = ''
    note.value = ''
    candidates.value = []
    void fetchCandidates()
  },
  { immediate: true },
)
onBeforeUnmount(() => {
  if (timer) clearTimeout(timer)
})

/** 提交指派或取消指派 */
async function submit() {
  if (submitting.value || !valid.value || props.ids.length === 0) return
  submitting.value = true
  try {
    const assignee = choice.value === NONE ? null : choice.value
    const r = await assignAlarms(props.ids, assignee, note.value.trim())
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
    class="assign-dialog"
    :title="$t('alarm.assign.title')"
    width="min(480px, 92vw)"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <p class="hint">
      {{ $t('alarm.assign.hint', { n: ids.length }) }}<template v-if="ids.length > 1">{{ $t('alarm.assign.hintMany') }}</template>
      {{ $t('alarm.assign.hintMail') }}
    </p>
    <el-form label-position="top">
      <el-form-item :label="$t('alarm.assign.assignee')">
        <el-select
          v-model="choice"
          filterable
          remote
          :remote-method="remoteSearch"
          :loading="searching"
          :placeholder="$t('alarm.assign.searchPlaceholder')"
          class="full"
          data-test="assignee-select"
          @visible-change="onVisible"
        >
          <el-option :value="NONE" :label="$t('alarm.assign.unassign')" />
          <el-option v-for="u in candidates" :key="u.username" :value="u.username" :label="userLabel(u)" />
        </el-select>
      </el-form-item>
      <el-form-item :label="$t('alarm.assign.note')">
        <el-input v-model="note" type="textarea" :rows="3" :placeholder="$t('alarm.assign.notePlaceholder')" />
        <div :class="['counter', { over: noteLength > NOTE_MAX }]">{{ noteLength }} / {{ NOTE_MAX }}</div>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" data-test="assign-submit" :disabled="!valid" :loading="submitting" @click="submit">{{ $t('common.confirm') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  margin: 0 0 var(--cd-space-3);
  color: var(--cd-text-muted);
  font-size: 13px;
}
.full {
  width: 100%;
}
.counter {
  width: 100%;
  margin-top: var(--cd-space-1);
  text-align: right;
  color: var(--cd-text-muted);
  font-size: 12px;
}
.counter.over {
  color: var(--el-color-danger);
}
</style>
